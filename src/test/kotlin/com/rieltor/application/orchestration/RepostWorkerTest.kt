package com.rieltor.application.orchestration

import com.rieltor.application.worker.RepostWorker
import com.rieltor.domain.model.*
import com.rieltor.domain.repository.PhotoPublisher
import com.rieltor.domain.repository.PublisherBackpressureException
import com.rieltor.infrastructure.database.claimForTest
import com.rieltor.infrastructure.database.local.RoomDatabaseStore
import com.rieltor.infrastructure.database.model.AdEntity
import com.rieltor.infrastructure.database.nextCandidate
import com.rieltor.infrastructure.database.repository.CatalogRepository
import com.rieltor.infrastructure.media.LocalPublicMediaStorage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.nio.file.Files
import kotlin.test.*

class RepostWorkerTest {
    @Test
    fun `automatic queues publish listings in order of increasing repeats`() = runBlocking {
        val directory = Files.createTempDirectory("repost-repeat-priority")
        RoomDatabaseStore(directory.resolve("test.db")).use { db ->
            db.settings.updateProfile { it.copy(tiktokEnabled = true, threadsEnabled = true, minIntervalMs = 0) }
            val repo = CatalogRepository(db)
            val media = LocalPublicMediaStorage(directory.resolve("media"), "https://media.example")
            val fileName = "00000000-0000-0000-0000-000000000001.jpg"
            Files.write(directory.resolve("media").resolve(fileName), byteArrayOf(1))
            val original = AdEntity(
                adId = "original", chatId = REPOST_SOURCE_CHAT_ID, messageId = 1, messageThreadId = 1,
                sourceRevision = "1", title = "Original", price = 10000, currency = "USD",
                timestamp = 1, status = ListingStatus.Active,
                photos = Json.encodeToString(listOf(CatalogPhoto(fileName, "file", "1", 1, 1, "hash"))),
            )
            val originalId = repo.save(original)
            val repeatedIds = (1..2).map { repeats ->
                repo.save(original.copy(adId = "repeat-$repeats", messageId = repeats + 1L,
                    timestamp = repeats + 1L, title = "Repeated", repeats = repeats))
            }
            val calls = mutableListOf<RepostDestination>()
            val publishers = RepostDestination.entries.map { target ->
                object : PhotoPublisher {
                    override val destination = target
                    override val maxPhotoCount = 20
                    override suspend fun publish(photoUrls: List<String>, caption: String?): PublishReceipt {
                        calls += target
                        return PublishReceipt("published-$target", "creator", "PUBLIC")
                    }
                }
            }
            RepostWorker(repo, db.settings, publishers, media) { 5000L }.use { worker ->
                worker.runOnce()
                worker.runOnce()
            }
            assertEquals(listOf(RepostDestination.TIKTOK, RepostDestination.THREADS, RepostDestination.THREADS), calls)
            assertEquals(listOf(originalId), db.settings.profile().slotReservations.map { it.listingId })
            assertEquals(repeatedIds, db.settings.profile().threadsSlotReservations.map { it.listingId })
            for (id in repeatedIds) {
                assertEquals("PENDING", repo.listing(id)?.repostTikTok)
                assertEquals("PUBLISHED", repo.listing(id)?.repostThreads)
            }
            assertNull(db.nextCandidate(true, false))
            assertNull(db.nextCandidate(false, true))
        }
    }

    @Test
    fun `other chats can repost manually without consuming automatic slots`() = runBlocking<Unit> {
        val directory = Files.createTempDirectory("repost-source")
        RoomDatabaseStore(directory.resolve("test.db")).use { db ->
            db.settings.updateProfile { it.copy(tiktokEnabled = true, threadsEnabled = true, minIntervalMs = 0) }
            val repo = CatalogRepository(db)
            val media = LocalPublicMediaStorage(directory.resolve("media"), "https://media.example")
            val fileName = "00000000-0000-0000-0000-000000000001.jpg"
            Files.write(directory.resolve("media").resolve(fileName), byteArrayOf(1))
            val allowed = AdEntity(
                adId = "allowed", chatId = -1002681732909L, messageId = 1, messageThreadId = 1,
                sourceRevision = "1", title = "Allowed", price = 10000, currency = "USD",
                timestamp = 1, status = ListingStatus.Active,
                photos = Json.encodeToString(listOf(CatalogPhoto(fileName, "file", "1", 1, 1, "hash")))
            )
            val deniedId = repo.save(allowed.copy(adId = "denied", chatId = -1002691100301L, timestamp = 2))
            val calls = mutableListOf<RepostDestination>()
            val publishers = RepostDestination.entries.map { target ->
                object : PhotoPublisher {
                    override val destination = target
                    override val maxPhotoCount = 20
                    override suspend fun publish(photoUrls: List<String>, caption: String?): PublishReceipt {
                        calls += target
                        return PublishReceipt("published-$target", "creator", "PUBLIC")
                    }
                }
            }
            RepostWorker(repo, db.settings, publishers, media) { 5000L }.use { worker ->
                worker.runOnce()
                assertTrue(calls.isEmpty())
                assertTrue(db.settings.profile().slotReservations.isEmpty())
                assertEquals(RepostStatus.Published, worker.repostTikTok(deniedId))
                assertTrue(db.settings.profile().slotReservations.isEmpty())
                for (destination in RepostDestination.entries) {
                    assertFalse(repo.claimForTest(deniedId, destination) != null)
                }
                repo.save(allowed)
                worker.runOnce()
                assertEquals(listOf(RepostDestination.TIKTOK, RepostDestination.TIKTOK), calls)
                worker.runOnce()
                assertEquals(2, calls.size)
                assertNotNull(repo.publicListing(deniedId))
            }
        }
    }

    @Test
    fun `invalid media or caption fails before sending and does not block other listings`() = runBlocking {
        for (invalidPhotos in listOf(true, false)) {
            val directory = Files.createTempDirectory("repost-invalid")
            RoomDatabaseStore(directory.resolve("test.db")).use { db ->
                db.settings.updateProfile { it.copy(minIntervalMs = 0) }
                val repo = CatalogRepository(db)
                val media = LocalPublicMediaStorage(directory.resolve("media"), "https://media.example")
                val fileName = "00000000-0000-0000-0000-000000000001.jpg"
                Files.write(directory.resolve("media").resolve(fileName), byteArrayOf(1))
                val valid = AdEntity(
                    adId = "valid", chatId = -1002681732909L, messageId = 1, messageThreadId = 1,
                    sourceRevision = "1", title = "Valid", price = 10000, currency = "USD",
                    timestamp = 1, status = ListingStatus.Active,
                    photos = Json.encodeToString(listOf(CatalogPhoto(fileName, "file", "1", 1, 1, "hash")))
                )
                val validId = repo.save(valid)
                val invalidId = repo.save(valid.copy(
                    adId = "invalid", messageId = 2, timestamp = 2,
                    photos = if (invalidPhotos) "broken" else valid.photos,
                    primeParams = if (invalidPhotos) valid.primeParams else "broken",
                ))
                var calls = 0
                val publisher = object : PhotoPublisher {
                    override val destination = RepostDestination.TIKTOK
                    override val maxPhotoCount = 20
                    override suspend fun publish(photoUrls: List<String>, caption: String?): PublishReceipt {
                        calls++
                        return PublishReceipt("published", "creator", "SELF_ONLY")
                    }
                }
                RepostWorker(repo, db.settings, listOf(publisher), media) { 5000L }.use { worker ->
                    worker.runOnce()
                    assertEquals(0, calls)
                    assertEquals(RepostStatus.Failed, RepostStatus.fromCode(repo.listing(invalidId)!!.repostTikTok))
                    worker.runOnce()
                    assertEquals(1, calls)
                    assertEquals(RepostStatus.Published, RepostStatus.fromCode(repo.listing(validId)!!.repostTikTok))
                    worker.runOnce()
                    assertEquals(1, calls)
                }
            }
        }
    }

    @Test
    fun `known preflight failure retries the original assignment after cooldown`() = runBlocking {
        val directory = Files.createTempDirectory("repost-backpressure")
        RoomDatabaseStore(directory.resolve("test.db")).use { db ->
            db.settings.updateProfile { it.copy(minIntervalMs = 1000) }
            val repo = CatalogRepository(db)
            val media = LocalPublicMediaStorage(directory.resolve("media"), "https://media.example")
            val fileName = "00000000-0000-0000-0000-000000000001.jpg"
            Files.write(directory.resolve("media").resolve(fileName), byteArrayOf(1))
            val id = repo.save(AdEntity(
                adId = "draft", chatId = -1002681732909L, messageId = 1, messageThreadId = 1,
                sourceRevision = "1", title = "Draft", price = 10000, currency = "USD",
                timestamp = 1, status = ListingStatus.Active,
                photos = Json.encodeToString(listOf(CatalogPhoto(fileName, "file", "1", 1, 1, "hash")))
            ))
            var blocked = true
            var calls = 0
            val publisher = object : PhotoPublisher {
                override val destination = RepostDestination.TIKTOK
                override val maxPhotoCount = 20
                override suspend fun awaitPublishSlot() {
                    if (blocked) throw PublisherBackpressureException("Try later")
                }
                override suspend fun publish(photoUrls: List<String>, caption: String?): PublishReceipt {
                    calls++
                    return PublishReceipt("draft-id", "creator", "DRAFT")
                }
            }
            var now = 5000L
            RepostWorker(repo, db.settings, listOf(publisher), media) { now }.use { worker ->
                worker.runOnce()
                assertEquals("FAILED", repo.listing(id)?.repostTikTok)
                assertEquals(0, calls)
                blocked = false
                worker.runOnce()
                assertEquals(0, calls)
                assertEquals("FAILED", repo.listing(id)?.repostTikTok)
                now += 1000
                worker.runOnce()
                assertEquals("DELIVERED_DRAFT", repo.listing(id)?.repostTikTok)
                assertEquals(1, db.blocking { it.statisticsDao().counts(null) }.single { it.kind == "TIKTOK" }.count)
                assertEquals(1, calls)
                now += 1000
                worker.runOnce()
                assertEquals(1, calls)
            }
        }
    }

    @Test
    fun `newest after cooldown publishes and failed destination does not repeat successful one`() = runBlocking {
        val directory = Files.createTempDirectory("repost-newest")
        RoomDatabaseStore(directory.resolve("test.db")).use { db ->
            db.settings.updateProfile { it.copy(threadsEnabled = true, minIntervalMs = 0, blockedUntil = 5000,
                repostContactPhone = "test-contact") }
            val repo = CatalogRepository(db)
            val media = LocalPublicMediaStorage(directory.resolve("media"), "https://media.example")
            val fileName = "00000000-0000-0000-0000-000000000001.jpg"
            Files.write(directory.resolve("media").resolve(fileName), byteArrayOf(1))
            fun add(message: Long) = repo.save(
                AdEntity(
                    adId = "ad$message", chatId = -1002681732909L, messageId = message, messageThreadId = 1,
                    sourceRevision = "1", title = "Listing $message", price = 10000, currency = "USD",
                    timestamp = message, status = ListingStatus.Active,
                    photos = Json.encodeToString(listOf(CatalogPhoto(fileName, "file", "1", 1, 1, "hash")))
                )
            )
            add(1)
            val captions = mutableListOf<String>()
            val tiktok = object : PhotoPublisher {
                override val destination = RepostDestination.TIKTOK;
                override val maxPhotoCount = 20
                override suspend fun publish(photoUrls: List<String>, caption: String?): PublishReceipt {
                    captions += caption.orEmpty(); return PublishReceipt("published", "creator", "SELF_ONLY")
                }
            }
            val threads = object : PhotoPublisher {
                override val destination = RepostDestination.THREADS;
                override val maxPhotoCount = 20
                override suspend fun publish(photoUrls: List<String>, caption: String?): PublishReceipt =
                    error("uncertain external response")
            }
            var now = 1000L
            val service = RepostWorker(repo, db.settings, listOf(tiktok, threads), media) { now }
            service.runOnce(); assertTrue(db.settings.profile().slotReservations.isEmpty())
            assertTrue(captions.isEmpty())
            add(2); now = 5000
            service.runOnce(); assertTrue(captions.single().contains("Listing 2"))
            assertTrue(captions.single().contains("test-contact"))
            assertEquals(RepostStatus.Unknown, RepostStatus.fromCode(repo.listing(1)!!.repostThreads))
            service.runOnce(); assertEquals(1, captions.size)
            service.runOnce(); assertEquals(1, captions.size)
            service.close()
        }
    }
}
