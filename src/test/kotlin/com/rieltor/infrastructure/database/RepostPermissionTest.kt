package com.rieltor.infrastructure.database

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.rieltor.domain.model.ListingStatus
import com.rieltor.domain.model.REPOST_SOURCE_CHAT_ID
import com.rieltor.domain.model.RepostDestination
import com.rieltor.domain.model.SourceMessage
import com.rieltor.infrastructure.database.local.RoomDatabaseStore
import com.rieltor.infrastructure.database.model.AdEntity
import com.rieltor.infrastructure.database.repository.CatalogRepository
import java.nio.file.Files
import kotlin.test.*

class RepostPermissionTest {
    private fun source(text: String, edited: Long = 0) = SourceMessage(
        REPOST_SOURCE_CHAT_ID, 1, 0, text, "", 100, sourceEditedAt = edited,
    )

    private fun listing(text: String = "", messageId: Long = 1) = AdEntity(
        chatId = REPOST_SOURCE_CHAT_ID, messageId = messageId, messageThreadId = 0,
        adId = "ad-$messageId", sourceRevision = "1", rawText = text,
        status = ListingStatus.Active, price = 10000, currency = "USD", timestamp = messageId,
    )

    @Test fun `permission is persisted and recalculated after caption edits`() {
        RoomDatabaseStore(Files.createTempDirectory("repost-permission").resolve("test.db")).use { db ->
            val repo = CatalogRepository(db)
            repo.receive(source("Продам квартиру"), 100, 0)
            assertTrue(assertNotNull(repo.source(REPOST_SOURCE_CHAT_ID, 1)).isAllowRepost)
            repo.receive(source("Продам квартиру, БеЗ РеКлАмИ!", 200), 200, 0)
            assertFalse(assertNotNull(repo.source(REPOST_SOURCE_CHAT_ID, 1)).isAllowRepost)
            val blocked = repo.save(listing())
            val allowed = repo.save(listing(messageId = 2))
            assertEquals(allowed, db.nextCandidate(true, true)?.id)
            assertFalse(repo.claimForTest(blocked, RepostDestination.TIKTOK) != null)
            assertEquals("PENDING", repo.listing(blocked)?.repostTikTok)
            repo.receive(source("Продам квартиру", 400), 400, 0)
            assertTrue(assertNotNull(repo.source(REPOST_SOURCE_CHAT_ID, 1)).isAllowRepost)
            repo.save(assertNotNull(repo.listing(blocked)).copy(status = ListingStatus.Active))
            assertTrue(repo.claimForTest(blocked, RepostDestination.THREADS) != null)
        }
    }

    @Test fun `repost permission uses incoming column rather than catalog text`() {
        RoomDatabaseStore(Files.createTempDirectory("repost-without-source").resolve("test.db")).use { db ->
            val repo = CatalogRepository(db)
            val allowed = repo.save(listing(messageId = 1))
            repo.receive(source("Квартира").copy(messageId = 2), 100, 0)
            val allowedWithOldText = repo.save(listing("Квартира — БЕЗ РЕКЛАМИ", 2))
            val incoming = assertNotNull(repo.source(REPOST_SOURCE_CHAT_ID, 2))
            db.blocking { it.catalogDao().saveSource(incoming.copy(isAllowRepost = false)) }
            assertEquals(allowed, db.nextCandidate(true, false)?.id)
            assertFalse(repo.isAllowRepost(allowedWithOldText))
            assertFalse(repo.claimForTest(allowedWithOldText, RepostDestination.TIKTOK) != null)
            db.blocking { it.catalogDao().saveSource(incoming.copy(isAllowRepost = true)) }
            assertEquals(allowedWithOldText, db.nextCandidate(true, false)?.id)
            assertTrue(repo.isAllowRepost(allowedWithOldText))
            assertTrue(repo.claimForTest(allowedWithOldText, RepostDestination.TIKTOK) != null)
        }
    }

    @Test fun `v34 migration backfills permissions without losing existing messages`() {
        val path = Files.createTempDirectory("repost-permission-migration").resolve("test.db")
        RoomDatabaseStore(path).use { db ->
            val repo = CatalogRepository(db)
            repo.receive(source("Квартира — БЕЗ РЕКЛАМИ"), 100, 0)
            repo.receive(source("Квартира").copy(messageId = 2), 100, 0)
        }
        BundledSQLiteDriver().open(path.toString()).use {
            it.execSQL("ALTER TABLE incomeTab DROP COLUMN isAllowRepost")
            restoreLegacyRepostTables(it)
            it.execSQL("PRAGMA user_version=34")
        }
        repeat(2) {
            RoomDatabaseStore(path).use { db ->
                val repo = CatalogRepository(db)
                assertEquals(2, repo.incoming().size)
                assertFalse(assertNotNull(repo.source(REPOST_SOURCE_CHAT_ID, 1)).isAllowRepost)
                assertTrue(assertNotNull(repo.source(REPOST_SOURCE_CHAT_ID, 2)).isAllowRepost)
            }
        }
    }
}
