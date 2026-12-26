package com.rieltor.infrastructure.database

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.rieltor.domain.model.ListingStatus
import com.rieltor.domain.model.REPOST_SOURCE_CHAT_ID
import com.rieltor.domain.model.RepostDestination
import com.rieltor.domain.model.RepostStatus
import com.rieltor.domain.model.SourceMessage
import com.rieltor.infrastructure.database.local.RoomDatabaseStore
import com.rieltor.infrastructure.database.model.AdEntity
import com.rieltor.infrastructure.database.model.IncomingStatus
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

    @Test fun `a newer catalog copy remains eligible on either platform when NOVATOR also has the ad`() {
        for (destination in RepostDestination.entries) for (novatorFirst in listOf(true, false)) {
            RoomDatabaseStore(Files.createTempDirectory("repost-cross-chat").resolve("test.db")).use { db ->
                val repo = CatalogRepository(db)
                val novator = source("Продам квартиру")
                val catalog = novator.copy(chatId = -200, messageId = 2, sourceCreatedAt = 200)
                if (novatorFirst) {
                    assertTrue(promote(repo, novator))
                    assertTrue(promote(repo, catalog))
                } else {
                    assertTrue(promote(repo, catalog))
                    assertNull(repo.claimForTest(repo.listings().single().id, destination))
                    assertFalse(promote(repo, novator))
                }
                val listing = repo.listings().single()
                assertEquals(catalog.chatId, listing.chatId)
                assertEquals(catalog.messageId, listing.messageId)
                assertEquals(IncomingStatus.Promoted, repo.source(novator.chatId, novator.messageId)?.status)

                val claim = assertNotNull(repo.claimForTest(listing.id, destination))
                repo.finish(claim, RepostStatus.Published, 500)
                assertNull(repo.claimForTest(listing.id, RepostDestination.THREADS))
                assertNull(repo.claimForTest(listing.id, RepostDestination.TIKTOK))
            }
        }
    }

    @Test fun `a NOVATOR edit or deletion invalidates a queued copy from the other chat`() {
        RoomDatabaseStore(Files.createTempDirectory("repost-cross-chat-edit").resolve("test.db")).use { db ->
            val repo = CatalogRepository(db)
            val novator = source("Продам квартиру")
            assertTrue(promote(repo, novator))
            assertTrue(promote(repo, novator.copy(chatId = -200, messageId = 2, sourceCreatedAt = 300)))
            val id = repo.listings().single().id
            val slot = CatalogRepository.Slot("iryna", RepostDestination.THREADS, "test")
            val claim = repo.reserveSlots(listOf(slot), id).single()
            val forbidden = source("Продам квартиру, без реклами", edited = 200)
            repo.receive(forbidden, 400, 0)
            assertEquals("Advertisement changed or forbids reposting",
                assertFailsWith<IllegalStateException> { repo.markSending(claim) }.message)
            repo.finish(claim, RepostStatus.Failed, 500)
            assertFalse(promote(repo, forbidden))
            assertFalse(repo.isAllowRepost(id))
            assertNull(repo.claimForTest(id, RepostDestination.THREADS))

            assertFalse(promote(repo, source("Продам квартиру", edited = 250)))
            assertTrue(repo.isAllowRepost(id))
            repo.delete(novator.chatId, novator.messageId, 600)
            assertFalse(repo.isAllowRepost(id))
            assertNotNull(repo.publicListing(id))
        }
    }

    @Test fun `v42 migration preserves NOVATOR provenance for existing promoted ads`() {
        val path = Files.createTempDirectory("repost-source-migration").resolve("test.db")
        val novator = source("Продам квартиру")
        RoomDatabaseStore(path).use { db ->
            assertTrue(promote(CatalogRepository(db), novator))
        }
        BundledSQLiteDriver().open(path.toString()).use {
            it.execSQL("DROP INDEX index_incomeTab_repostAdId_chatId")
            it.execSQL("ALTER TABLE incomeTab DROP COLUMN repostAdId")
            it.execSQL("PRAGMA user_version=42")
        }
        RoomDatabaseStore(path).use { db ->
            val repo = CatalogRepository(db)
            assertTrue(promote(repo, novator.copy(chatId = -200, messageId = 2, sourceCreatedAt = 200)))
            assertNotNull(repo.claimForTest(repo.listings().single().id, RepostDestination.TIKTOK))
        }
    }

    private fun promote(repo: CatalogRepository, message: SourceMessage): Boolean {
        repo.receive(message, 400, 0)
        val incoming = assertNotNull(repo.source(message.chatId, message.messageId))
        assertTrue(repo.stage(incoming, IncomingStatus.ReadyForMedia, 400))
        assertTrue(repo.claim(incoming, 400))
        return repo.promote(incoming, listing().copy(
            chatId = message.chatId, messageId = message.messageId,
            timestamp = maxOf(message.sourceCreatedAt, message.sourceEditedAt),
        ), 400)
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
