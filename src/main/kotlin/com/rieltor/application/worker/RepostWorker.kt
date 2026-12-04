package com.rieltor.application.worker

import com.rieltor.application.port.Worker
import com.rieltor.application.service.RepostCaptionFormatter
import com.rieltor.domain.model.*
import com.rieltor.domain.repository.PhotoPublisher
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

    private suspend fun reserve(keys: Set<Pair<String, RepostDestination>>, id: Long? = null, sourceChat: Long = REPOST_SOURCE_CHAT_ID) = dispatch.withLock {
        val time = now()
        val slots = keys.mapNotNull { key ->
            val publisher = accounts.getValue(key)
            val profile = settings.profile(key.first)
            if (!profile.enabled(key.second) || settings.waitMillis(time, key.second, key.first) > 0) return@mapNotNull null
            val since = if (key.first == "iryna" || (id != null && key.second == RepostDestination.THREADS)) 0 else profile.connectedAt ?: return@mapNotNull null
            publisher.accountId?.let { CatalogRepository.Slot(key.first, key.second, it, since) }
        }
        repository.reserveSlots(slots, id, sourceChat).filter { claim ->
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
        val requested = profile to destination
        check(requested in accounts) { "No publisher for $profile/$destination" }
        fun saved(): RepostStatus? {
            val job = repository.assignment(id) ?: return null
            check(job.profile == profile && job.destination == destination.name) { "Assigned to ${job.profile}/${job.destination}: ${job.status}" }
            val status = RepostStatus.fromCode(job.status)
            if (status == RepostStatus.Published || status == RepostStatus.DeliveredDraft) return status
            check(status == RepostStatus.Failed || status == RepostStatus.Prepared) { "Assigned to $profile/$destination: ${job.status}" }
            return null
        }
        saved()?.let { return it }
        check(destination == RepostDestination.THREADS || row.chatId == REPOST_SOURCE_CHAT_ID) { "Reposts are allowed only from chatId=$REPOST_SOURCE_CHAT_ID" }
        val claim = reserve(setOf(requested), id, row.chatId).singleOrNull()
            ?: return saved() ?: error("No eligible slot or listing for $profile/$destination")
        val result = publish(claim)
        check(result == RepostStatus.Published || result == RepostStatus.DeliveredDraft) { "$profile/$destination: ${result.code}" }
        return result
    }

    private suspend fun publish(claim: CatalogRepository.Claim): RepostStatus {
        val slot = claim.slot
        val publisher = accounts.getValue(slot.profile to slot.destination)
        var sending = false
        val result = try {
            val urls = photoUrls(claim.row, publisher.maxPhotoCount)
            val profile = settings.profile(slot.profile)
            val listing = listingMapper.toMessage(claim.row, profile.repostContactPhone).copy(contactName = profile.name)
            publisher.awaitPublishSlot()
            check(repository.isAllowRepost(claim.row.id))
            val selection = settings.reserveCaption(claim.job.attempt, slot.destination, slot.profile)
            val caption = captionFormatter.format(listing, selection.style, CatalogCodes.locationName(claim.row.location),
                selection.conversationalVariant ?: ConversationalCaptionVariant.DIRECT,
                selection.balancedVariant ?: BalancedCaptionVariant.STRUCTURED,
                maxLength = if (slot.destination == RepostDestination.THREADS) 500 else 4000)
            val receipt = publisher.publishAssigned(slot.account, urls, caption) {
                check(settings.profile(slot.profile).enabled(slot.destination) && publisher.accountId == slot.account) { "Binding changed" }
                repository.markSending(claim, sending)
                sending = true
            }
            if (receipt.privacyLevel == "DRAFT") RepostStatus.DeliveredDraft else RepostStatus.Published
        } catch (e: CancellationException) {
            repository.finish(claim, if (sending) RepostStatus.Unknown else RepostStatus.Failed, now())
            throw e
        } catch (e: Exception) {
            logger.warn("Repost failed. attempt={}, profile={}, destination={}, error={}", claim.job.attempt,
                slot.profile, slot.destination, e.javaClass.simpleName)
            if (sending && e !is com.rieltor.domain.repository.RepostRejected) RepostStatus.Unknown else RepostStatus.Failed
        }
        repository.finish(claim, result, now())
        logger.info("Repost attempt={} listing={} profile={} destination={} account={} status={}",
            claim.job.attempt, claim.row.id, slot.profile, slot.destination, slot.account, result.code)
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
