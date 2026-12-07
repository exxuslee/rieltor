package com.rieltor.application.worker

import com.rieltor.application.port.Worker
import com.rieltor.application.service.RepostCaptionFormatter
import com.rieltor.domain.model.*
import com.rieltor.domain.repository.PhotoPublisher
import com.rieltor.domain.repository.RepostRejected
import com.rieltor.infrastructure.config.JsonSettingsStore
import com.rieltor.infrastructure.database.mapper.CatalogListingMapper
import com.rieltor.infrastructure.database.model.AdEntity
import com.rieltor.infrastructure.database.repository.CatalogRepository
import com.rieltor.infrastructure.media.LocalPublicMediaStorage
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class RepostWorker(
    private val repository: CatalogRepository,
    private val settings: JsonSettingsStore,
    private val publishers: List<PhotoPublisher>,
    private val media: LocalPublicMediaStorage,
    private val now: () -> Long = System::currentTimeMillis,
) : Worker {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val logger = LoggerFactory.getLogger(javaClass)
    private val dispatch = Mutex()
    private val started = AtomicBoolean()
    private val captionFormatter = RepostCaptionFormatter()
    private val listingMapper = CatalogListingMapper()
    private val accounts = publishers.associateBy { it.profileId to it.destination }

    override fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            val due = accounts.keys.associateWith { 0L }.toMutableMap()
            val completions = kotlinx.coroutines.channels.Channel<Pair<String, RepostDestination>>(accounts.size)
            while (isActive && due.isNotEmpty()) {
                val ready = due.filterValues { it <= now() }.keys
                if (ready.isNotEmpty()) {
                    val claims = try { reserve(ready) } catch (e: Exception) {
                        if (e is CancellationException) throw e
                        logger.error("Repost queue selection failed", e)
                        emptyList()
                    }
                    ready.forEach { due[it] = nextWake(now()) }
                    for (claim in claims) {
                        val key = claim.slot.profile to claim.slot.destination
                        due[key] = Long.MAX_VALUE
                        launch {
                            try { publish(claim) } catch (e: Exception) {
                                if (e is CancellationException) throw e
                                logger.error("Repost failed for {}", key, e)
                            } finally { completions.trySend(key) }
                        }
                    }
                }
                val wait = (due.values.min() - now()).coerceAtLeast(1)
                withTimeoutOrNull(wait) { completions.receive() }?.let { due[it] = nextWake(now()) }
            }
        }
    }

    suspend fun runOnce() {
        for (claim in reserve(accounts.keys)) publish(claim)
    }

    private suspend fun reserve(keys: Set<Pair<String, RepostDestination>>) = dispatch.withLock {
        val time = now()
        val slots = keys.mapNotNull { key ->
            val publisher = accounts.getValue(key)
            val profile = settings.profile(key.first)
            if (!profile.enabled(key.second) || settings.waitMillis(time, key.second, key.first) > 0) return@mapNotNull null
            val since = if (key.first == "iryna") 0 else profile.connectedAt ?: return@mapNotNull null
            publisher.accountId?.let { CatalogRepository.Slot(key.first, key.second, it, since) }
        }
        repository.reserveSlots(slots).filter { claim ->
            val slot = claim.slot
            if (settings.reserve(claim.job.attempt, claim.row.id, time, slot.destination, slot.profile, renew = true) == 0L) true
            else { repository.finish(claim, RepostStatus.Failed, time); false }
        }
    }

    suspend fun repostTikTok(id: Long, profile: String = "iryna"): RepostStatus =
        repost(id, profile, RepostDestination.TIKTOK)

    suspend fun repost(id: Long, profile: String, destination: RepostDestination): RepostStatus {
        require(id > 0)
        val row = checkNotNull(repository.listing(id)) { "Listing $id was not found" }
        val publisher = checkNotNull(accounts[profile to destination]) { "No publisher for $profile/$destination" }
        val account = checkNotNull(publisher.accountId) { "No connected account for $profile/$destination" }
        val result = publish(row, CatalogRepository.Slot(profile, destination, account))
        check(result == RepostStatus.Published || result == RepostStatus.DeliveredDraft) { "$profile/$destination: ${result.code}" }
        return result
    }

    private suspend fun publish(claim: CatalogRepository.Claim) = publish(claim.row, claim.slot, claim)

    private suspend fun publish(
        row: AdEntity,
        slot: CatalogRepository.Slot,
        claim: CatalogRepository.Claim? = null,
    ): RepostStatus {
        val publisher = accounts.getValue(slot.profile to slot.destination)
        val attempt = claim?.job?.attempt ?: UUID.randomUUID().toString()
        var sending = false
        val result = try {
            val urls = photoUrls(row, publisher.maxPhotoCount)
            val profile = settings.profile(slot.profile)
            val listing = listingMapper.toMessage(row, profile.repostContactPhone).copy(contactName = profile.name)
            if (claim != null) {
                publisher.awaitPublishSlot()
                check(repository.isAllowRepost(row.id))
            }
            val selection = settings.reserveCaption(attempt, slot.destination, slot.profile)
            val caption = captionFormatter.format(listing, selection.style, CatalogCodes.locationName(row.location),
                selection.conversationalVariant ?: ConversationalCaptionVariant.DIRECT,
                selection.balancedVariant ?: BalancedCaptionVariant.STRUCTURED,
                maxLength = if (slot.destination == RepostDestination.THREADS) 500 else 4000)
            val beforeSend: () -> Unit = {
                check(publisher.accountId == slot.account) { "Binding changed" }
                if (claim != null) {
                    check(settings.profile(slot.profile).enabled(slot.destination)) { "Publisher disabled" }
                    repository.markSending(claim, sending)
                }
                sending = true
            }
            val receipt = if (claim == null) publisher.publishManual(slot.account, urls, caption, beforeSend)
                else publisher.publishAssigned(slot.account, urls, caption, beforeSend)
            if (receipt.privacyLevel == "DRAFT") RepostStatus.DeliveredDraft else RepostStatus.Published
        } catch (e: CancellationException) {
            val status = if (sending) RepostStatus.Unknown else RepostStatus.Failed
            if (claim != null) repository.finish(claim, status, now())
            else logger.warn("Manual repost cancelled. attempt={}, listing={}, profile={}, destination={}, status={}",
                attempt, row.id, slot.profile, slot.destination, status.code)
            throw e
        } catch (e: Exception) {
            logger.warn("Repost failed. attempt={}, profile={}, destination={}, error={}", attempt,
                slot.profile, slot.destination, e.javaClass.simpleName)
            if (sending && e !is RepostRejected) RepostStatus.Unknown else RepostStatus.Failed
        }
        if (claim != null) repository.finish(claim, result, now())
        else if (result == RepostStatus.Published || result == RepostStatus.DeliveredDraft) {
            repository.recordManualRepost(row, slot, attempt, now())
        }
        logger.info("Repost attempt={} listing={} profile={} destination={} account={} status={} manual={}",
            attempt, row.id, slot.profile, slot.destination, slot.account, result.code, claim == null)
        return result
    }

    private fun photoUrls(row: AdEntity, maxCount: Int): List<String> {
        val photos = Json.decodeFromString<List<CatalogPhoto>>(row.photos)
        check(photos.isNotEmpty() && photos.all { media.resolve(it.fileName) != null }) { "Listing media is unavailable" }
        return photos.take(maxCount).map { media.publicUrl(it.fileName) }
    }

    override fun close() {
        runBlocking { scope.coroutineContext[Job]?.cancelAndJoin() }
    }

    internal companion object {
        private val zone = ZoneId.of("Europe/Kyiv")

        fun nextWake(time: Long): Long {
            val local = java.time.Instant.ofEpochMilli(time).atZone(zone)
            val hour = local.hour
            if (hour in 7..22) return time + Duration.ofHours(2).toMillis()
            val day = if (hour >= 23) local.toLocalDate().plusDays(1) else local.toLocalDate()
            return day.atTime(7, 0).atZone(zone).toInstant().toEpochMilli()
        }
    }
}
