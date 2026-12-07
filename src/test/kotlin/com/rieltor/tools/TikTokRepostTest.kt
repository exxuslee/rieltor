package com.rieltor.tools

import com.rieltor.infrastructure.database.*
import com.rieltor.application.worker.RepostWorker
import com.rieltor.domain.model.*
import com.rieltor.domain.repository.PhotoPublisher
import com.rieltor.infrastructure.database.local.RoomDatabaseStore
import com.rieltor.infrastructure.database.model.AdEntity
import com.rieltor.infrastructure.database.repository.CatalogRepository
import com.rieltor.infrastructure.media.LocalPublicMediaStorage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import java.nio.file.Files
import kotlin.test.*

class TikTokRepostTest {
    @Test
    fun `id must be a single positive long`() {
        assertEquals(42L, parseManualRepostId(arrayOf("42")))
        for (args in listOf(emptyArray(), arrayOf("abc"), arrayOf("0"), arrayOf("-1"),
            arrayOf("1", "2"), arrayOf("9223372036854775808"))) {
            assertFailsWith<IllegalArgumentException> { parseManualRepostId(args) }
        }
    }

    @Test
    fun `manual repost targets exact id preserves history and reports uncertain sends`() = runBlocking {
        val directory = Files.createTempDirectory("manual-tiktok")
        RoomDatabaseStore(directory.resolve("test.db")).use { db ->
            db.settings.updateProfile { it.copy(tiktokEnabled = false, threadsEnabled = true) }
            val repo = CatalogRepository(db)
            val media = LocalPublicMediaStorage(directory.resolve("media"), "https://media.example")
            val fileName = "00000000-0000-0000-0000-000000000001.jpg"
            Files.write(directory.resolve("media").resolve(fileName), byteArrayOf(1))
            fun add(message: Long, status: ListingStatus = ListingStatus.Active, photos: String =
                Json.encodeToString(listOf(CatalogPhoto(fileName, "file", "1", 1, 1, "hash")))) = repo.save(
                AdEntity(adId = "ad$message", chatId = -1002681732909L, messageId = message, messageThreadId = 1,
                    sourceRevision = "1", title = "Listing $message", price = 10000, currency = "USD",
                    timestamp = message, status = status, photos = photos)
            )
            val id = add(1)
            val newerId = add(2)
            val hiddenId = add(3, ListingStatus.Hidden)
            val noPhotosId = add(4, photos = "[]")
            var calls = 0
            var fail = false
            var draft = false
            val publisher = object : PhotoPublisher {
                override val destination = RepostDestination.TIKTOK
                override val maxPhotoCount = 10
                override suspend fun publish(photoUrls: List<String>, caption: String?): PublishReceipt {
                    calls++
                    assertEquals(listOf("https://media.example/media/$fileName"), photoUrls)
                    assertContains(caption.orEmpty(), "Listing")
                    if (fail) error("Response lost")
                    return PublishReceipt("publish-$calls", "creator", if (draft) "DRAFT" else "SELF_ONLY")
                }
            }
            RepostWorker(repo, db.settings, listOf(publisher), media).use { worker ->
                assertFailsWith<IllegalStateException> { worker.repostTikTok(999999) }
                assertFailsWith<IllegalStateException> { worker.repostTikTok(noPhotosId) }
                db.settings.updateProfile { it.copy(blockedUntil = Long.MAX_VALUE) }
                assertEquals(0, calls)
                worker.runOnce()
                assertEquals(0, calls)
                assertEquals(RepostStatus.Published, worker.repostTikTok(hiddenId))
                assertEquals(RepostStatus.Published, worker.repostTikTok(id))
                assertEquals(RepostStatus.Published, worker.repostTikTok(id))
                draft = true
                assertEquals(RepostStatus.DeliveredDraft, worker.repostTikTok(newerId))
                assertEquals(RepostStatus.DeliveredDraft, worker.repostTikTok(newerId))
                fail = true
                val uncertain = add(5)
                repeat(2) {
                    val error = assertFailsWith<IllegalStateException> { worker.repostTikTok(uncertain) }
                    assertContains(error.message.orEmpty(), "UNKNOWN")
                }
                assertNull(repo.assignment(uncertain))
                val deliveries = db.blocking { it.statisticsDao().publications(null, 10, 0) }
                assertEquals(mapOf(hiddenId to 1, id to 2, newerId to 2), deliveries.groupingBy { requireNotNull(it.listingId) }.eachCount())
                assertEquals(7, calls)
            }
        }
    }

    @Test
    fun `queue claim blocks concurrent attempts and allows retry after known failure`() {
        val directory = Files.createTempDirectory("manual-tiktok-claim")
        RoomDatabaseStore(directory.resolve("test.db")).use { db ->
            val repo = CatalogRepository(db)
            val id = repo.save(AdEntity(adId = "ad", chatId = -1002681732909L, messageId = 1, messageThreadId = 1,
                sourceRevision = "1", title = "Listing", price = 10000, currency = "USD",
                timestamp = 1, status = ListingStatus.Active))
            val destination = RepostDestination.TIKTOK
            val claim = requireNotNull(repo.claimForTest(id, destination))
            assertFalse(repo.claimForTest(id, destination) != null)
            repo.finish(claim, RepostStatus.Failed, 4)
            assertTrue(repo.claimForTest(id, destination) != null)
            assertFalse(repo.claimForTest(id, destination) != null)
        }
    }
}
