package com.rieltor.application.orchestration

import com.rieltor.infrastructure.database.*
import com.rieltor.domain.model.ListingStatus
import com.rieltor.domain.model.RepostDestination
import com.rieltor.domain.model.RepostStatus
import com.rieltor.infrastructure.database.local.RoomDatabaseStore
import com.rieltor.infrastructure.database.model.AdEntity
import com.rieltor.infrastructure.database.repository.CatalogRepository
import java.nio.file.Files
import kotlin.test.*

/** The persisted catalog queue replaces the removed in-memory Telegram coordinator. */
class CatalogRepostQueueTest {
    @Test fun `automatic claim rejects a listing that became repeated after selection`() {
        RoomDatabaseStore(Files.createTempDirectory("repost-repeat-claim").resolve("test.db")).use { db ->
            val repo = CatalogRepository(db)
            val id = repo.save(listing(1))
            val selected = assertNotNull(db.nextCandidate(true, true))
            repo.save(selected.copy(repeats = 1))
            for (destination in RepostDestination.entries) {
                assertFalse(repo.claimForTest(id, destination) != null)
            }
            assertNull(db.nextCandidate(true, true))
            assertEquals("PENDING", repo.listing(id)?.repostTikTok)
            assertEquals("PENDING", repo.listing(id)?.repostThreads)
        }
    }

    @Test fun `queue selects newest active listing and survives reopening`() {
        val path = Files.createTempDirectory("repost-queue").resolve("test.db")
        RoomDatabaseStore(path).use { db ->
            val repo = CatalogRepository(db)
            for (n in 1L..3L) repo.save(listing(n))
            repo.save(listing(4).copy(status = ListingStatus.Hidden))
            assertEquals(3L, db.nextCandidate(true, false)?.messageId)
        }
        RoomDatabaseStore(path).use { db ->
            val repo = CatalogRepository(db)
            val newest = assertNotNull(db.nextCandidate(true, false))
            val claim = requireNotNull(repo.claimForTest(newest.id, RepostDestination.TIKTOK))
            repo.finish(claim, RepostStatus.Published, 1001)
            assertEquals(2L, db.nextCandidate(true, false)?.messageId)
            assertEquals(2L, db.nextCandidate(false, true)?.messageId)
        }
    }

    @Test fun `restart never retries a claimed send`() {
        val path = Files.createTempDirectory("repost-recovery").resolve("test.db")
        RoomDatabaseStore(path).use { db ->
            val repo = CatalogRepository(db)
            val id = repo.save(listing(1))
            kotlin.test.assertTrue(repo.claimForTest(id, RepostDestination.TIKTOK) != null)
        }
        RoomDatabaseStore(path).use { db ->
            val repo = CatalogRepository(db)
            repo.recover(2000)
            val id = repo.listings().single().id
            assertEquals("SENDING", repo.listing(id)?.repostTikTok)
            assertEquals("PENDING", repo.listing(id)?.repostThreads)
            assertNull(db.nextCandidate(true, false))
            assertNull(db.nextCandidate(false, true))
        }
    }

    private fun listing(n: Long) = AdEntity(adId = "ad$n", chatId = -1002681732909L, messageId = n,
        messageThreadId = 1, sourceRevision = "1", timestamp = n, status = ListingStatus.Active,
        title = "Listing $n", price = 80000, currency = "USD")
}
