package com.rieltor.infrastructure.database.repository

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import com.rieltor.domain.model.*
import com.rieltor.infrastructure.config.IRYNA
import com.rieltor.infrastructure.config.KATERYNA
import com.rieltor.infrastructure.database.local.CatalogDao
import com.rieltor.infrastructure.database.local.RoomDatabaseStore
import com.rieltor.infrastructure.database.model.*
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory

class CatalogRepository(private val database: RoomDatabaseStore) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val json = Json { encodeDefaults = true }

    @Synchronized
    private fun <T> transaction(block: suspend (CatalogDao) -> T): T = database.blocking { room ->
        room.useWriterConnection { it.immediateTransaction { block(room.catalogDao()) } }
    }

    private suspend fun record(
        kind: String,
        row: IncomingEntity,
        now: Long,
        listingId: Long? = null,
        adId: String? = null
    ) {
        database.room.statisticsDao().record(
            com.rieltor.infrastructure.database.model.StatisticsEvent(
                kind,
                row.chatId.toString() + ":" + row.messageId,
                row.chatId,
                row.messageId,
                listingId,
                adId,
                now,
                row.messageThreadId
            )
        )
    }

    fun receive(message: SourceMessage, now: Long, stabilityMs: Long) = transaction { dao ->
        val old = dao.source(message.chatId, message.messageId)
        if (old?.contentHash == message.fingerprint() || old?.status == IncomingStatus.Deleted) {
            return@transaction
        }
        if (old != null && message.sourceEditedAt < old.sourceEditedAt) {
            return@transaction
        }
        val row = IncomingEntity(
            id = old?.id ?: 0,
            chatId = message.chatId,
            messageId = message.messageId,
            messageThreadId = message.messageThreadId,
            rawText = message.text,
            userId = message.userId ?: old?.userId ?: userIdFromRaw(message.raw),
            sourceCreatedAt = message.sourceCreatedAt,
            sourceEditedAt = message.sourceEditedAt,
            contentHash = message.fingerprint(),
            revision = (old?.revision ?: 0) + 1,
            verifyAfter = now + stabilityMs,
            // A caption edit arrives without media; the already known album must survive it.
            sourcePhotos = if (message.photos.isEmpty()) old?.sourcePhotos ?: "[]"
            else json.encodeToString(message.photos),
        )
        dao.saveSource(row)
        record("RECEIVED", row, now)
        dao.listingForSource(message.chatId, message.messageId)
            ?.let { dao.saveAd(it.copy(status = ListingStatus.Hidden)) }
    }

    fun delete(chatId: Long, messageId: Long, now: Long) = transaction { dao ->
        val row = dao.source(chatId, messageId) ?: return@transaction
        dao.saveSource(row.copy(status = IncomingStatus.Deleted))
        dao.listingForSource(row.chatId, row.messageId)
            ?.let { dao.saveAd(it.copy(status = ListingStatus.Hidden)) }
    }

    fun source(chatId: Long, messageId: Long) = transaction { it.source(chatId, messageId) }
    fun incoming(): List<IncomingEntity> = transaction { it.sources() }

    fun publicListing(id: Long) = database.blocking { it.catalogDao().publicListing(id) }
    fun listing(id: Long) = database.blocking { it.catalogDao().listing(id) }
    fun listings() = database.blocking { it.catalogDao().listings() }
    fun cachedPhotos(prepared: AdEntity): List<CatalogPhoto> = transaction { dao ->
        dao.photosForAd(prepared.adId)?.let { json.decodeFromString<List<CatalogPhoto>>(it) }
            ?.distinctBy { it.fileName }.orEmpty()
    }

    fun discard(row: IncomingEntity): Boolean = transaction { dao ->
        val current = dao.source(row.chatId, row.messageId ?: return@transaction false) ?: return@transaction false
        if (revision(current) != revision(row)) return@transaction false
        record("PROCESSED", current, System.currentTimeMillis())
        dao.listingForSource(row.chatId, row.messageId)?.let { dao.deleteListing(it.id) }
        dao.deleteSource(row.chatId, row.messageId)
        true
    }

    data class MediaRetention(val referenced: Set<String>, val removed: Set<String>)

    fun <T> withMediaCleanup(cutoff: Long, sweep: (MediaRetention) -> T): T = synchronized(this) {
        // Serialize the snapshot + file sweep with claims, manifests and promotions.
        sweep(cleanExpired(cutoff))
    }

    /** Source dates only: verification, retries and social publication never extend retention. */
    fun cleanExpired(cutoff: Long): MediaRetention = transaction { dao ->
        val sources = dao.allSources()
        val listings = dao.listings()
        fun files(sources: List<IncomingEntity>, listings: List<AdEntity>) =
            (sources.flatMap { json.decodeFromString<List<CatalogPhoto>>(it.mediaManifest) } +
                    listings.flatMap { json.decodeFromString<List<CatalogPhoto>>(it.photos) }).map { it.fileName }
                .toSet()

        val before = files(sources, listings)
        val expired = listings.filter { listing ->
            maxOf(
                listing.timestamp,
                sources.filter { (it.chatId == listing.chatId && it.messageId == listing.messageId) }
                    .maxOfOrNull { maxOf(it.sourceCreatedAt, it.sourceEditedAt) } ?: 0) < cutoff
        }
        expired.forEach { dao.deleteListing(it.id) }
        sources.forEach { row ->
            if (maxOf(row.sourceCreatedAt, row.sourceEditedAt) < cutoff ||
                row.status in setOf(IncomingStatus.Deleted, IncomingStatus.NeedsReview)
            ) {
                dao.deleteSource(row.chatId, row.messageId)
                dao.listingForSource(row.chatId, row.messageId)?.takeIf { it.status != ListingStatus.Active }
                    ?.let { dao.deleteListing(it.id) }
            }
        }
        val remaining = files(dao.allSources(), dao.listings())
        MediaRetention(remaining, before - remaining)
    }

    private fun validate(row: AdEntity): AdEntity {
        require(row.status != ListingStatus.Active || (row.currency == "USD" && (row.price ?: 0) > 0)) {
            "Active listings require a positive total price in USD"
        }
        return row
    }

    fun isAllowRepost(id: Long, sourceChat: Long = REPOST_SOURCE_CHAT_ID): Boolean =
        transaction { it.isAutomaticRepostAllowed(id, sourceChat) }

    fun save(row: AdEntity): Long =
        transaction { it.saveListing(validate(row)).takeIf { id -> id > 0 } ?: row.id }

    fun query(query: androidx.room.RoomRawQuery) = database.blocking { it.catalogDao().query(query) }

    fun revision(row: IncomingEntity) = sha256("${row.id}:${row.revision}:${row.contentHash}")

    fun stage(
        row: IncomingEntity,
        status: IncomingStatus,
        now: Long,
        next: Long = 0,
        failed: Boolean = false
    ): Boolean =
        transaction { dao ->
            val current = dao.source(row.chatId, row.messageId ?: return@transaction false) ?: return@transaction false
            if (revision(current) != revision(row) || current.status == IncomingStatus.Deleted) return@transaction false
            if (status == IncomingStatus.NeedsReview) record("PROCESSED", current, now)
            dao.saveSource(
                current.copy(
                    status = status,
                    verifiedAt = if (status in setOf(
                            IncomingStatus.ReadyForMedia,
                            IncomingStatus.Promoted
                        )
                    ) now else current.verifiedAt,
                    nextAttemptAt = next,
                    attemptCount = if (failed) current.attemptCount + 1 else current.attemptCount
                )
            )
            true
        }

    /** Moves an eligible row to Downloading; a second claim of the same row fails on the status check. */
    fun claim(row: IncomingEntity, now: Long): Boolean = transaction { dao ->
        val current = dao.source(row.chatId, row.messageId ?: return@transaction false) ?: return@transaction false
        if (revision(current) != revision(row) ||
            current.status !in setOf(
                IncomingStatus.ReadyForMedia,
                IncomingStatus.MediaRetry,
                IncomingStatus.MediaReady
            ) ||
            current.nextAttemptAt > now
        ) return@transaction false
        dao.saveSource(current.copy(status = IncomingStatus.Downloading))
        true
    }

    fun manifest(row: IncomingEntity, photos: List<CatalogPhoto>): Boolean =
        transaction { dao ->
            val current = dao.source(row.chatId, row.messageId ?: return@transaction false) ?: return@transaction false
            if (revision(current) != revision(row) || current.status != IncomingStatus.Downloading) return@transaction false
            dao.saveSource(current.copy(mediaManifest = json.encodeToString(photos)))
            true
        }

    fun promote(row: IncomingEntity, prepared: AdEntity, now: Long): Boolean =
        transaction { dao ->
            val current = dao.source(row.chatId, row.messageId ?: return@transaction false) ?: return@transaction false
            if (revision(current) != revision(row) || current.status != IncomingStatus.Downloading) {
                return@transaction false
            }
            record("PROCESSED", current, now)
            // Same source is an edit; different posts are duplicates only when their adId matches.
            val matches = dao.promotionMatches(prepared.chatId, prepared.messageId, prepared.adId)
            val old = matches.maxByOrNull { it.timestamp }
            val promotedSource = current.copy(
                status = IncomingStatus.Promoted,
                repostAdId = prepared.adId.takeIf { current.chatId == REPOST_SOURCE_CHAT_ID },
            )
            // An old queued/replayed message must not overwrite a newer price or extend its lifetime.
            if (old != null && old.timestamp > prepared.timestamp) {
                if (old.chatId != prepared.chatId || old.messageId != prepared.messageId) {
                    if (promotedSource.repostAdId == old.adId && old.chatId != REPOST_SOURCE_CHAT_ID) {
                        dao.saveSource(promotedSource.copy(mediaManifest = "[]"))
                        dao.link(prepared)
                    } else {
                        dao.deleteSource(prepared.chatId, prepared.messageId)
                    }
                }
                return@transaction false
            }
            val sameAd = matches.firstOrNull { it.adId == prepared.adId }
            val previousSource = sameAd?.messageId?.let { dao.source(sameAd.chatId, it) }
            val previousCreatedAt = previousSource?.sourceCreatedAt ?: sameAd?.timestamp
            val stabilityMs = database.settings.snapshot().stabilityWindowMinutes * 60_000
            val isRepeat = sameAd != null &&
                    (sameAd.chatId != current.chatId || sameAd.messageId != current.messageId) &&
                    !dao.wasAccepted("${current.chatId}:${current.messageId}") &&
                    current.sourceCreatedAt - requireNotNull(previousCreatedAt) > stabilityMs
            val repeats = (sameAd?.repeats ?: 0) + if (isRepeat) 1 else 0
            matches.filter { it.id != old?.id }.forEach { dao.deleteListing(it.id) }
            matches.filter { (it.chatId != prepared.chatId || it.messageId != prepared.messageId) }
                // Preserve the NOVATOR source when the same object is displayed from another chat.
                .filterNot { it.chatId == REPOST_SOURCE_CHAT_ID && prepared.chatId != it.chatId && prepared.adId == it.adId }
                .forEach { dao.deleteSource(it.chatId, it.messageId) }
            val listingRow = prepared.copy(id = old?.id ?: prepared.id, repeats = repeats)
            val acceptedId = dao.saveListing(validate(listingRow))
            record("ACCEPTED", current, now, acceptedId, listingRow.adId)
            dao.saveSource(promotedSource)
            true
        }

    fun recover(now: Long) = transaction { dao ->
        dao.sources().filter { it.status == IncomingStatus.Downloading }.forEach {
            dao.saveSource(
                it.copy(
                    status = IncomingStatus.MediaRetry,
                    nextAttemptAt = now
                )
            )
        }
    }

    data class Slot(val profile: String, val destination: RepostDestination, val account: String)
    data class Claim(val row: AdEntity, val slot: Slot, val job: RepostAssignment, val sourceChat: Long)

    fun assignment(id: Long) = transaction { dao ->
        dao.listing(id)?.let { dao.assignment(dao.link(it)) }
    }

    fun recordManualRepost(row: AdEntity, slot: Slot, attempt: String, now: Long) = transaction { dao ->
        dao.recordStatistic(StatisticsEvent(slot.destination.name, "manual:$attempt", row.chatId, row.messageId,
            row.id, row.adId, now, row.messageThreadId, slot.profile))
    }

    /** Reserve all ready slots in one writer transaction. The first pick rotates between passes. */
    fun reserveSlots(slots: List<Slot>, id: Long? = null, sourceChat: Long = REPOST_SOURCE_CHAT_ID) = transaction { dao ->
        val remaining = slots.toMutableList()
        var profile = dao.preferred("profile") ?: IRYNA
        val claims = mutableListOf<Claim>()
        while (remaining.isNotEmpty()) {
            val preferredDestination = dao.preferred(profile) ?: "TIKTOK"
            val slot = remaining.firstOrNull { it.profile == profile && it.destination.name == preferredDestination }
                ?: remaining.firstOrNull { it.profile == profile }
            if (slot == null) {
                profile = remaining.first().profile
                continue
            }
            remaining.remove(slot)
            val row = dao.candidate(sourceChat, profile, slot.destination.name, slot.account,
                id, database.dispatchSession) ?: continue
            val identity = dao.link(row)
            val previous = dao.assignment(identity)
            val job = (previous ?: RepostAssignment(identity, java.util.UUID.randomUUID().toString(),
                profile, slot.destination.name, slot.account, "PREPARED")).copy(status = "PREPARED", owner = database.dispatchSession)
            dao.assign(job)
            val nextProfile = if (profile == IRYNA) KATERYNA else IRYNA
            if (claims.isEmpty()) dao.turn(RepostTurn("profile", nextProfile, dao.preferred("profile") ?: IRYNA, job.attempt))
            if (claims.none { it.slot.profile == profile }) {
                val other = if (slot.destination == RepostDestination.TIKTOK) "THREADS" else "TIKTOK"
                dao.turn(RepostTurn(profile, other, preferredDestination, job.attempt))
            }
            claims += Claim(row, slot, job, sourceChat)
            if (id != null) break
            profile = nextProfile
        }
        claims.toList()
    }

    fun markSending(claim: Claim, alreadySending: Boolean = false) = transaction { dao ->
        val job = dao.attempt(claim.job.attempt)
        check(job != null && job.owner == database.dispatchSession &&
            job.status == (if (alreadySending) "SENDING" else "PREPARED")) { "Repost reservation changed" }
        val row = dao.listing(claim.row.id)
        check(row != null && row.chatId == claim.row.chatId && row.status == ListingStatus.Active &&
            row.sourceRevision == claim.row.sourceRevision && row.adId == claim.row.adId &&
            row.messageId == claim.row.messageId && dao.isAutomaticRepostAllowed(row.id, claim.sourceChat)) {
            "Advertisement changed or forbids reposting"
        }
        dao.assign(job.copy(status = "SENDING"))
        mirrorStatus(dao, row.id, claim.slot.destination, "SENDING")
    }

    fun finish(claim: Claim, result: RepostStatus, now: Long) = transaction { dao ->
        val row = claim.row
        val identity = dao.identity("ad:${row.adId}") ?: return@transaction
        val current = dao.assignment(identity) ?: return@transaction
        val owns = current.attempt == claim.job.attempt && current.owner == database.dispatchSession &&
            current.status in setOf("PREPARED", "SENDING")
        val delivered = result == RepostStatus.Published || result == RepostStatus.DeliveredDraft
        if (!owns && !delivered) return@transaction
        if (delivered) {
            // An edit may have joined two identities while the platform was processing this request.
            dao.recordStatistic(StatisticsEvent(claim.slot.destination.name, row.adId, row.chatId, row.messageId, row.id,
                row.adId, now, row.messageThreadId, claim.slot.profile))
            if (!owns && current.status in setOf("PUBLISHED", "DELIVERED_DRAFT")) return@transaction
        }
        if (result == RepostStatus.Failed) dao.restoreTurn(claim.job.attempt) else dao.confirmTurn(claim.job.attempt)
        dao.assign(claim.job.copy(identity = identity, status = result.code, owner = null))
        dao.listing(row.id)?.takeIf { dao.identity("ad:${it.adId}") == identity }
            ?.let { mirrorStatus(dao, it.id, claim.slot.destination, result.code) }
    }

    private suspend fun mirrorStatus(dao: CatalogDao, id: Long, destination: RepostDestination, status: String) {
        if (destination == RepostDestination.TIKTOK) dao.updateTikTok(id, status) else dao.updateThreads(id, status)
    }
}
