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

class ShevchenkoveLocationMigrationTest {
    @Test fun `backfills existing listings and exposes the location in the public catalog`() {
        val path = Files.createTempDirectory("shevchenkove-location").resolve("test.db")
        val listing = AdEntity(
            id = 5622, adId = "existing-ad", chatId = -1, messageId = 5622, messageThreadId = 20,
            sourceRevision = "revision", title = "Продам одноповерховий будинок", price = 80000, currency = "USD",
            timestamp = 1000, status = ListingStatus.Active, location = "OTHER", typeOfRealty = "HOUSE",
            rawText = "Шевченкове\nОдноповерховий будинок\nЦіна 80000 USD", repostTikTok = "PUBLISHED", repeats = 3,
        )
        val unchanged = listOf(
            listing.copy(id = 2, adId = "street", messageId = 2, rawText = "вул. Шевченка, 5"),
            listing.copy(id = 3, adId = "ambiguous", messageId = 3, rawText = "Шевченкове або Буча"),
            listing.copy(id = 4, adId = "known", messageId = 4, location = "BUCHA"),
        )
        RoomDatabaseStore(path).use { db ->
            val repo = CatalogRepository(db)
            (unchanged + listing).forEach(repo::save)
        }
        BundledSQLiteDriver().open(path.toString()).use { it.execSQL("PRAGMA user_version=40") }

        RoomDatabaseStore(path).use { db ->
            val repo = CatalogRepository(db)
            val api = CatalogListingApi("https://example.test", CatalogQueryService(repo))
            assertEquals(listing.copy(location = "SHEVCHENKOVE"), repo.listing(listing.id))
            unchanged.forEach { assertEquals(it, repo.listing(it.id)) }
            assertEquals("Шевченкове", api.one(listing.id)?.location)
            assertEquals(listOf("5622"), api.list(parametersOf("location", "SHEVCHENKOVE")).items.map { it.id })
        }
    }
}
