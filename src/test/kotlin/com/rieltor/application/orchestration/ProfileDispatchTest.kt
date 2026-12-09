package com.rieltor.application.orchestration

import com.rieltor.application.worker.RepostWorker
import com.rieltor.domain.model.*
import com.rieltor.domain.repository.PhotoPublisher
import com.rieltor.infrastructure.config.IRYNA
import com.rieltor.infrastructure.config.KATERYNA
import com.rieltor.infrastructure.database.local.RoomDatabaseStore
import com.rieltor.infrastructure.database.model.AdEntity
import com.rieltor.infrastructure.database.repository.CatalogRepository
import com.rieltor.infrastructure.media.LocalPublicMediaStorage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId
import kotlin.test.*

class ProfileDispatchTest {
    private class Fixture : AutoCloseable {
        val dir = Files.createTempDirectory("shared-reposts")
        val db = RoomDatabaseStore(dir.resolve("catalog.db"))
        val repo = CatalogRepository(db)
        val media = LocalPublicMediaStorage(dir.resolve("media"), "https://media.example")
        val file = "00000000-0000-0000-0000-000000000001.jpg"
        var now = Instant.parse("2026-12-01T05:00:00Z").toEpochMilli()
        val calls = mutableListOf<Pair<String, RepostDestination>>()
        var beforeDelivery: suspend () -> Unit = {}
        var receipt = "DRAFT"
        val publishers = listOf(IRYNA, KATERYNA).flatMap { profile ->
            RepostDestination.entries.map { target ->
                object : PhotoPublisher {
                    override val profileId = profile
                    override val accountId = "$profile-$target"
                    override val destination = target
                    override val maxPhotoCount = 10
                    override suspend fun publish(photoUrls: List<String>, caption: String?): PublishReceipt {
                        val contact = db.settings.profile(profile)
                        assertContains(caption.orEmpty(), "${contact.repostContactPhone} ${contact.name}")
                        calls += profile to target
                        beforeDelivery()
                        return PublishReceipt("receipt", accountId, if (target == RepostDestination.TIKTOK) receipt else "PUBLIC")
                    }
                }
            }
        }
        val worker = RepostWorker(repo, db.settings, publishers, media) { now }
        init {
            Files.write(dir.resolve("media").resolve(file), byteArrayOf(1))
            db.settings.updateProfile { it.copy(threadsEnabled = true) }
        }
        fun connect() = db.settings.updateProfile(KATERYNA) {
            it.copy(threadsEnabled = true, tiktokEnabled = true, connectedAt = now)
        }
        fun add(n: Int, date: Long = now) = repo.save(AdEntity(adId = "ad$n", chatId = REPOST_SOURCE_CHAT_ID,
            messageId = n.toLong(), messageThreadId = 1, sourceRevision = "1", title = "Продам будинок $n",
            price = 10000, currency = "USD", timestamp = date, status = ListingStatus.Active,
            photos = Json.encodeToString(listOf(CatalogPhoto(file, "1", "1", 1, 1, "hash")))))
        override fun close() { worker.close(); db.close() }
    }

    @Test fun `manual Threads post selects Kateryna and the specified listing before her first automatic turn`() = runBlocking {
        Fixture().use { f ->
            f.connect()
            val old = f.repo.listing(f.add(1, f.now - 1000))!!
            val id = f.repo.save(old.copy(id = 0, adId = "other-chat", chatId = 123))
            f.add(2)
            val target = KATERYNA to RepostDestination.THREADS
            repeat(2) {
                assertEquals(RepostStatus.Published, f.worker.repost(id, KATERYNA, RepostDestination.THREADS))
            }
            assertEquals(listOf(target, target), f.calls)
        }
    }

    @Test fun `manual TikTok publishes to Kateryna after Threads delivery to Iryna`() = runBlocking {
        Fixture().use { f ->
            val id = f.add(1)
            f.db.settings.updateProfile(IRYNA) { it.copy(tiktokEnabled = false) }
            f.worker.runOnce()
            val threads = assertNotNull(f.repo.assignment(id))
            assertEquals("PUBLISHED", threads.status)
            f.connect()
            f.db.settings.updateProfile(KATERYNA) {
                it.copy(tiktokEnabled = false, blockedUntil = Long.MAX_VALUE, connectedAt = f.now + 1)
            }
            assertEquals(RepostStatus.DeliveredDraft, f.worker.repostTikTok(id, KATERYNA))
            assertEquals(listOf(IRYNA to RepostDestination.THREADS, KATERYNA to RepostDestination.TIKTOK), f.calls)
            assertEquals(threads, f.repo.assignment(id))
            assertTrue(f.db.settings.profile(KATERYNA).slotReservations.isEmpty())
            val publications = f.db.blocking { it.statisticsDao().publications(null, 10, 0) }
            assertEquals(setOf(IRYNA to "THREADS", KATERYNA to "TIKTOK"), publications.map { requireNotNull(it.profile) to it.kind }.toSet())
            assertTrue(publications.all { it.listingId == id })
        }
    }

    @Test fun `each account checks hourly during the day with a rotating first pick`() = runBlocking {
        Fixture().use { f ->
            f.connect()
            repeat(120) { f.add(it + 1) }
            val end = f.now + 48 * 3_600_000L
            val passes = mutableListOf<Long>()
            val threadTimes = mutableListOf<Long>()
            var pass = 0
            while (f.now < end) {
                val time = f.now
                passes += time
                if (threadTimes.count { it > time - 86_400_000L } < 10) threadTimes += time
                val start = f.calls.size
                f.worker.runOnce()
                if (pass++ < 2) {
                    val first = if (pass == 1) IRYNA else KATERYNA
                    val other = if (first == IRYNA) KATERYNA else IRYNA
                    val platform = if (pass == 1) RepostDestination.TIKTOK else RepostDestination.THREADS
                    val second = RepostDestination.entries.single { it != platform }
                    assertEquals(listOf(first to platform, other to platform, first to second, other to second), f.calls.drop(start))
                }
                val local = Instant.ofEpochMilli(time).atZone(ZoneId.of("Europe/Kyiv"))
                val nextWake = when (local.hour) {
                    in 7..22 -> time + 3_600_000L
                    else -> local.plusDays(if (local.hour >= 23) 1 else 0).withHour(7).withMinute(0)
                        .withSecond(0).withNano(0).toInstant().toEpochMilli()
                }
                assertEquals(nextWake, RepostWorker.nextWake(time))
                f.now = nextWake
            }
            for (profile in listOf(IRYNA, KATERYNA)) {
                assertEquals(passes.size, f.calls.count { it == profile to RepostDestination.TIKTOK })
                assertEquals(threadTimes.size, f.calls.count { it == profile to RepostDestination.THREADS })
            }
            val events = f.db.blocking { it.statisticsDao().publications(null, 200, 0) }
            assertEquals(f.calls.size, events.map { it.adId }.distinct().size)
            assertEquals(f.calls.toSet(), events.map { it.profile to RepostDestination.valueOf(it.kind) }.toSet())
        }
    }

    @Test fun `new profile can take an older listing while quotas stay independent`() = runBlocking {
        Fixture().use { f ->
            val oldListing = f.add(1)
            f.add(2); f.add(3)
            f.worker.runOnce()
            f.now += 7_200_000
            f.connect()
            f.worker.runOnce()
            assertEquals(KATERYNA, f.repo.assignment(oldListing)?.profile)
            f.now += 7_200_000
            repeat(4) { f.add(it + 4) }
            f.worker.runOnce()
            assertEquals(IRYNA, f.calls.takeLast(4).first().first)
            val config = f.db.settings
            config.updateProfile(KATERYNA) { it.copy(maxMessagesPer24Hours = 1, threadsMaxMessagesPer24Hours = 1) }
            f.now += 7_200_000
            repeat(4) { f.add(it + 8) }
            f.worker.runOnce()
            assertEquals(listOf(IRYNA, IRYNA), f.calls.takeLast(2).map { it.first })
            config.updateProfile(IRYNA) { it.copy(blockedUntil = Long.MAX_VALUE, threadsMaxMessagesPer24Hours = 1) }
            config.updateProfile(KATERYNA) { it.copy(maxMessagesPer24Hours = 36, threadsMaxMessagesPer24Hours = 10) }
            f.worker.runOnce()
            assertEquals(listOf(KATERYNA, KATERYNA), f.calls.takeLast(2).map { it.first })
        }
    }

    @Test fun `concurrent automatic passes edits reimports and restart retain a single delivery`() = runBlocking {
        Fixture().use { f ->
            val id = f.add(1)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            f.beforeDelivery = { entered.complete(Unit); release.await() }
            val auto = launch { f.worker.runOnce() }
            entered.await()
            f.worker.runOnce()
            release.complete(Unit); auto.join()
            assertEquals("DELIVERED_DRAFT", f.repo.assignment(id)?.status)
            val original = f.repo.listing(id)!!
            f.repo.save(original.copy(adId = "edited", sourceRevision = "2"))
            f.repo.save(original.copy(adId = "edited", messageId = 2, sourceRevision = "3"))
            f.worker.runOnce()
            assertEquals(1, f.calls.size)
            val path = f.dir.resolve("catalog.db")
            // A new store gets the persisted aliases, independent of the worker's in-memory state.
            f.repo.cleanExpired(f.now + 1)
            val reimport = f.repo.save(original.copy(id = 0, messageId = 3))
            assertEquals("DELIVERED_DRAFT", f.repo.assignment(reimport)?.status)
            RoomDatabaseStore(path, f.db.settings, ownsSettings = false).use { restarted ->
                val repo = CatalogRepository(restarted)
                RepostWorker(repo, f.db.settings, f.publishers, f.media) { f.now }.use { worker ->
                    worker.runOnce()
                }
            }
            assertEquals(1, f.calls.size)
        }
    }
    @Test fun `confirmation after an edit merges in-flight listings keeps the merged object closed`() {
        Fixture().use { f ->
            val id1 = f.add(1)
            val id2 = f.add(2)
            val slots = RepostDestination.entries.map { CatalogRepository.Slot(IRYNA, it, it.name) }
            val claims = f.repo.reserveSlots(slots)
            claims.forEach { f.repo.markSending(it) }
            val row = f.repo.listing(id2)!!
            // Catalog promotion removes the duplicate row before saving the newly linked identity.
            f.db.blocking { it.catalogDao().deleteListing(id1) }
            f.repo.save(row.copy(adId = "ad1", sourceRevision = "2"))
            assertEquals("UNKNOWN", f.repo.assignment(id2)?.status)
            f.repo.finish(claims.last(), RepostStatus.Published, f.now)
            f.repo.finish(claims.first(), RepostStatus.Failed, f.now)
            assertEquals("PUBLISHED", f.repo.assignment(id2)?.status)
            assertTrue(f.repo.reserveSlots(slots).isEmpty())
            assertEquals(1, f.db.blocking { it.statisticsDao().publications(null, 10, 0) }.size)
        }
    }

}
