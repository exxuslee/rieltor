package com.rieltor.infrastructure.database

import com.rieltor.domain.model.REPOST_SOURCE_CHAT_ID
import com.rieltor.domain.model.RepostDestination
import com.rieltor.infrastructure.database.local.RoomDatabaseStore
import com.rieltor.infrastructure.database.repository.CatalogRepository

internal fun CatalogRepository.claimForTest(id: Long, destination: RepostDestination) =
    reserveSlots(listOf(CatalogRepository.Slot("iryna", destination, "test")), id).singleOrNull()
        ?.also { markSending(it) }

internal fun RoomDatabaseStore.nextCandidate(tiktok: Boolean, threads: Boolean) = blocking { room ->
    RepostDestination.entries.filter { if (it == RepostDestination.TIKTOK) tiktok else threads }.firstNotNullOfOrNull {
        room.catalogDao().candidate(REPOST_SOURCE_CHAT_ID, "iryna", it.name, "test", 0L, null, dispatchSession)
    }
}

internal fun androidx.sqlite.SQLiteConnection.restoreV39Tables() {
    for (sql in listOf("DROP TABLE repostAssignments", "DROP TABLE repostAliases", "DROP TABLE repostTurns",
        "ALTER TABLE statisticsEvents DROP COLUMN profile")) prepare(sql).use { it.step() }
}
