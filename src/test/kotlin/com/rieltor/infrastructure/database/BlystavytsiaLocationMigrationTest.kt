package com.rieltor.infrastructure.database

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.rieltor.application.service.CatalogQueryService
import com.rieltor.domain.model.ListingStatus
import com.rieltor.infrastructure.database.local.RoomDatabaseStore
import com.rieltor.infrastructure.database.model.AdEntity
import com.rieltor.infrastructure.database.repository.CatalogRepository
import com.rieltor.web.api.CatalogListingApi
import io.ktor.http.*
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

class BlystavytsiaLocationMigrationTest {
    @Test fun `backfills Blystavytsia listings from version 41 and exposes them in the catalog`() {
        val path = Files.createTempDirectory("blystavytsia-location").resolve("test.db")
        val listing = AdEntity(
            id = 1, adId = "existing-ad", chatId = -1, messageId = 1, messageThreadId = 20,
            sourceRevision = "revision", title = "Продам будинок", price = 80000, currency = "USD",
            timestamp = 1000, status = ListingStatus.Active, location = "OTHER", typeOfRealty = "HOUSE",
            rawText = "Будинок у Блиставиці\n8 км до Бучі", repostTikTok = "PUBLISHED", repeats = 3,
        )
        val ambiguous = listing.copy(id = 2, adId = "ambiguous", messageId = 2, rawText = "Блиставиця або Буча")
        val known = listing.copy(id = 3, adId = "known", messageId = 3, location = "BUCHA")
        RoomDatabaseStore(path).use { db ->
            val repo = CatalogRepository(db)
            listOf(listing, ambiguous, known).forEach(repo::save)
        }
        BundledSQLiteDriver().open(path.toString()).use { it.execSQL("PRAGMA user_version=41") }

        RoomDatabaseStore(path).use { db ->
            val repo = CatalogRepository(db)
            val api = CatalogListingApi("https://example.test", CatalogQueryService(repo))
            assertEquals(listing.copy(location = "BLYSTAVYTSIA"), repo.listing(listing.id))
            assertEquals(ambiguous, repo.listing(ambiguous.id))
            assertEquals(known, repo.listing(known.id))
            assertEquals("Блиставиця", api.one(listing.id)?.location)
            assertEquals(listOf("1"), api.list(parametersOf("location", "BLYSTAVYTSIA")).items.map { it.id })
        }
    }
}
