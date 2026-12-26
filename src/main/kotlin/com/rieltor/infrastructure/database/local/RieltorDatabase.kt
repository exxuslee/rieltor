package com.rieltor.infrastructure.database.local

import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import com.rieltor.domain.model.REPOST_SOURCE_CHAT_ID
import com.rieltor.domain.usecase.PrepareCatalogListingUseCase
import com.rieltor.infrastructure.database.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

@Database(
    entities = [IncomingEntity::class, AdEntity::class, StatisticsEvent::class, RepostAssignment::class, RepostAlias::class, RepostTurn::class],
    version = 43,
    exportSchema = true,
)
internal abstract class RieltorDatabase : RoomDatabase() {
    abstract fun catalogDao(): CatalogDao
    abstract fun statisticsDao(): StatisticsDao
}

// Migrations up to 22 intentionally keep the historical table name `incoming_telegram_messages`:
// it is what the schema was called at those versions. The table becomes `incomeTab` in 22 -> 23.
private fun migrations(stabilityMs: Long) = arrayOf(
    object : Migration(42, 43) {
        override fun migrate(connection: SQLiteConnection) {
            val hasRepostAdId = connection.prepare("PRAGMA table_info(incomeTab)").use { columns ->
                generateSequence { if (columns.step()) columns.getText(1) else null }.any { it == "repostAdId" }
            }
            if (!hasRepostAdId) connection.execSQL("ALTER TABLE incomeTab ADD COLUMN repostAdId TEXT")
            connection.execSQL("""
                UPDATE incomeTab SET repostAdId=(
                    SELECT adId FROM adsTab WHERE chatId=incomeTab.chatId AND messageId=incomeTab.messageId
                ) WHERE chatId=$REPOST_SOURCE_CHAT_ID AND status='PROMOTED' AND repostAdId IS NULL
            """.trimIndent())
            connection.execSQL("CREATE INDEX IF NOT EXISTS index_incomeTab_repostAdId_chatId ON incomeTab(repostAdId, chatId)")
        }
    },
    object : Migration(41, 42) {
        override fun migrate(connection: SQLiteConnection) = backfillLocations(connection, setOf("BLYSTAVYTSIA"))
    },
    object : Migration(40, 41) {
        override fun migrate(connection: SQLiteConnection) = backfillLocations(connection, setOf("SHEVCHENKOVE"))
    },
    RepostQueueMigration,
    object : Migration(38, 39) {
        override fun migrate(connection: SQLiteConnection) =
            backfillLocations(connection, setOf("NEMISHAIEVE", "HORENKA"))
    },
    object : Migration(37, 38) {
        override fun migrate(connection: SQLiteConnection) = restoreAdRepeats(connection, stabilityMs)
    },
    object : Migration(36, 37) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL("ALTER TABLE adsTab ADD COLUMN repeats INTEGER NOT NULL DEFAULT 0")
        }
    },
    object : Migration(35, 36) {
        override fun migrate(connection: SQLiteConnection) {
            for ((column, old) in listOf("repostTikTok" to "tiktok", "repostThreads" to "threads")) {
                connection.execSQL("ALTER TABLE adsTab ADD COLUMN $column TEXT NOT NULL DEFAULT 'PENDING'")
                // Dispatch state is newer than the last externally accepted snapshot.
                connection.execSQL("""
                    UPDATE adsTab SET $column = COALESCE(
                        (SELECT ${old}Status FROM repostAttemptsTab WHERE id=adsTab.id),
                        (SELECT ${old}Status FROM repostTab WHERE id=adsTab.id), 'PENDING')
                """.trimIndent())
                // A later dispatch status may coexist with an older successful receipt.
                // Preserve both historical tables before version 36 drops them.
                val kind = old.uppercase()
                for (table in listOf("repostTab", "repostAttemptsTab")) {
                    connection.execSQL("""INSERT OR IGNORE INTO statisticsEvents
                        (kind,sourceKey,chatId,messageId,listingId,adId,occurredAt,messageThreadId)
                        SELECT '$kind',a.adId,a.chatId,a.messageId,a.id,a.adId,
                            COALESCE(r.${old}RepostedAt,(SELECT MIN(json_extract(value,'$.updatedAt'))
                                FROM json_each(r.${old}State,'$.attempts')
                                WHERE json_extract(value,'$.status') IN ('DELIVERED_DRAFT','PUBLISHED'))),a.messageThreadId
                        FROM adsTab a JOIN $table r ON r.id=a.id
                        WHERE r.${old}RepostedAt IS NOT NULL OR r.${old}Status IN ('PUBLISHED','DELIVERED_DRAFT')
                          OR EXISTS(SELECT 1 FROM json_each(r.${old}State,'$.attempts')
                                    WHERE json_extract(value,'$.status') IN ('PUBLISHED','DELIVERED_DRAFT'))""")
                    connection.execSQL("""UPDATE adsTab SET $column='UNKNOWN'
                        WHERE $column IN ('PENDING','PREPARED','FAILED') AND EXISTS (
                            SELECT 1 FROM $table r,json_each(r.${old}State,'$.attempts') j
                            WHERE r.id=adsTab.id AND (json_extract(j.value,'$.publishId') IS NOT NULL OR
                                json_extract(j.value,'$.status') IN ('SENDING','UNKNOWN','AWAITING_CONFIRMATION')))""")
                }
            }
            connection.execSQL("DROP TABLE repostAttemptsTab")
            connection.execSQL("DROP TABLE repostTab")
        }
    },
    object : Migration(34, 35) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL("ALTER TABLE incomeTab ADD COLUMN isAllowRepost INTEGER NOT NULL DEFAULT 1")
            connection.prepare("SELECT id, rawText FROM incomeTab").use { query ->
                while (query.step()) {
                    if (allowsRepost(query.getText(1))) continue
                    connection.prepare("UPDATE incomeTab SET isAllowRepost=0 WHERE id=?").use {
                        it.bindLong(1, query.getLong(0))
                        it.step()
                    }
                }
            }
        }
    },
    object : Migration(33, 34) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL("""
                CREATE TABLE IF NOT EXISTS repostAttemptsTab (
                    id INTEGER NOT NULL PRIMARY KEY,
                    tiktokRepostedAt INTEGER, threadsRepostedAt INTEGER,
                    tiktokStatus TEXT NOT NULL, threadsStatus TEXT NOT NULL,
                    tiktokState TEXT NOT NULL, threadsState TEXT NOT NULL,
                    FOREIGN KEY(id) REFERENCES adsTab(id) ON UPDATE NO ACTION ON DELETE CASCADE
                )
            """.trimIndent())
            // Pending-only catalog placeholders need no persisted dispatch state.
            connection.execSQL("""
                INSERT OR REPLACE INTO repostAttemptsTab SELECT * FROM repostTab
                WHERE tiktokRepostedAt IS NOT NULL OR threadsRepostedAt IS NOT NULL
                    OR tiktokStatus != 'PENDING' OR threadsStatus != 'PENDING'
                    OR tiktokState != '{"attempts":[]}' OR threadsState != '{"attempts":[]}'
            """.trimIndent())
            connection.execSQL("CREATE INDEX IF NOT EXISTS index_repostAttemptsTab_tiktokStatus ON repostAttemptsTab(tiktokStatus)")
            connection.execSQL("CREATE INDEX IF NOT EXISTS index_repostAttemptsTab_threadsStatus ON repostAttemptsTab(threadsStatus)")
            val rows = mutableListOf<RepostEntity>()
            connection.prepare("SELECT * FROM repostTab").use { query ->
                while (query.step()) rows += RepostEntity(
                    id = query.getLong(0),
                    tiktokRepostedAt = if (query.isNull(1)) null else query.getLong(1),
                    threadsRepostedAt = if (query.isNull(2)) null else query.getLong(2),
                    tiktokStatus = query.getText(3), threadsStatus = query.getText(4),
                    tiktokState = query.getText(5), threadsState = query.getText(6),
                )
            }
            rows.forEach { original ->
                val row = original.recoverDeliveryTimes()
                for (table in listOf("repostTab", "repostAttemptsTab")) {
                    connection.prepare("UPDATE $table SET tiktokRepostedAt=?, threadsRepostedAt=? WHERE id=?").use {
                        if (row.tiktokRepostedAt == null) it.bindNull(1) else it.bindLong(1, row.tiktokRepostedAt)
                        if (row.threadsRepostedAt == null) it.bindNull(2) else it.bindLong(2, row.threadsRepostedAt)
                        it.bindLong(3, row.id); it.step()
                    }
                }
                if (!row.hasExternalSend()) {
                    connection.prepare("DELETE FROM repostTab WHERE id=?").use { it.bindLong(1, row.id); it.step() }
                }
            }
            for ((kind, column) in listOf("TIKTOK" to "tiktokRepostedAt", "THREADS" to "threadsRepostedAt")) {
                connection.execSQL("""
                    INSERT OR IGNORE INTO statisticsEvents
                    SELECT '$kind', a.adId, a.chatId, a.messageId, a.id, a.adId, r.$column, a.messageThreadId
                    FROM adsTab a JOIN repostTab r ON a.id=r.id WHERE r.$column IS NOT NULL
                """.trimIndent())
            }
        }
    },
    object : Migration(32, 33) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL("""
                UPDATE adsTab SET typeOfRealty = replace(typeOfRealty, ' ', '')
                WHERE typeOfRealty IN ('APARTMENT 1', 'APARTMENT 1+', 'APARTMENT 2',
                                       'APARTMENT 2+', 'APARTMENT 3', 'APARTMENT 3+')
            """.trimIndent())
        }
    },
    object : Migration(31, 32) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL("DROP TABLE IF EXISTS siteVisitors")
        }
    },
    object : Migration(30, 31) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL("ALTER TABLE statisticsEvents ADD COLUMN messageThreadId INTEGER")
            // Match the original source, never a reused row ID or a newer duplicate from another topic.
            connection.execSQL("""
                UPDATE statisticsEvents SET messageThreadId = COALESCE(
                    (SELECT i.messageThreadId FROM incomeTab i
                     WHERE i.chatId=statisticsEvents.chatId AND i.messageId IS statisticsEvents.messageId LIMIT 1),
                    (SELECT a.messageThreadId FROM adsTab a
                     WHERE a.chatId=statisticsEvents.chatId AND a.messageId IS statisticsEvents.messageId LIMIT 1)
                )
            """.trimIndent())
        }
    },
    object : Migration(29, 30) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL("CREATE TABLE IF NOT EXISTS statisticsEvents (kind TEXT NOT NULL, sourceKey TEXT NOT NULL, chatId INTEGER NOT NULL, messageId INTEGER, listingId INTEGER, adId TEXT, occurredAt INTEGER, PRIMARY KEY(kind, sourceKey))")
            connection.execSQL("CREATE INDEX index_statisticsEvents_occurredAt ON statisticsEvents(occurredAt)")
            connection.execSQL("CREATE TABLE IF NOT EXISTS siteVisitors (day TEXT NOT NULL, visitorId TEXT NOT NULL, PRIMARY KEY(day, visitorId))")
            // Historical receipt/acceptance times are unknown; include these rows only in all-time totals.
            connection.execSQL("INSERT OR IGNORE INTO statisticsEvents SELECT 'RECEIVED', chatId || ':' || messageId, chatId, messageId, NULL, NULL, NULL FROM incomeTab WHERE messageId IS NOT NULL")
            connection.execSQL("INSERT OR IGNORE INTO statisticsEvents SELECT 'PROCESSED', chatId || ':' || messageId, chatId, messageId, NULL, NULL, NULL FROM incomeTab WHERE messageId IS NOT NULL AND status IN ('PROMOTED','NEEDS_REVIEW')")
            for (kind in listOf("RECEIVED", "PROCESSED", "ACCEPTED")) {
                connection.execSQL("INSERT OR IGNORE INTO statisticsEvents SELECT '$kind', chatId || ':' || COALESCE(messageId, 'ad-' || id), chatId, messageId, id, adId, NULL FROM adsTab")
            }
            for ((kind, column) in listOf("TIKTOK" to "tiktokRepostedAt", "THREADS" to "threadsRepostedAt")) {
                connection.execSQL("INSERT OR IGNORE INTO statisticsEvents SELECT '$kind', a.adId, a.chatId, a.messageId, a.id, a.adId, r.$column FROM adsTab a JOIN repostTab r ON a.id=r.id WHERE r.$column IS NOT NULL")
            }
        }
    },
    object : Migration(17, 18) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL("ALTER TABLE listings ADD COLUMN rawText TEXT NOT NULL DEFAULT ''")
        }
    },
    object : Migration(18, 19) {
        override fun migrate(connection: SQLiteConnection) {
            // Keep an old successful flag representable before its redundant column is removed.
            connection.execSQL("UPDATE listings SET tiktokRepostedAt = updatedAt WHERE tiktokReposted = 1 AND tiktokRepostedAt IS NULL")
            connection.execSQL("UPDATE listings SET threadsRepostedAt = updatedAt WHERE threadsReposted = 1 AND threadsRepostedAt IS NULL")
            connection.execSQL("ALTER TABLE listings DROP COLUMN tiktokReposted")
            connection.execSQL("ALTER TABLE listings DROP COLUMN threadsReposted")
            connection.execSQL("ALTER TABLE listings DROP COLUMN tiktokPublishId")
            connection.execSQL("ALTER TABLE listings DROP COLUMN threadsPublishId")
        }
    },
    object : Migration(19, 20) {
        override fun migrate(connection: SQLiteConnection) = migrateAdIds(connection)
    },
    object : Migration(20, 21) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL("DROP INDEX index_incoming_telegram_messages_sourceKey")
            connection.execSQL("DROP INDEX index_listings_sourceKey")
            connection.execSQL("ALTER TABLE incoming_telegram_messages DROP COLUMN sourceKey")
            connection.execSQL("ALTER TABLE listings DROP COLUMN sourceKey")
        }
    },
    object : Migration(21, 22) {
        override fun migrate(connection: SQLiteConnection) {
            // Photos of the Telegram post itself; a listing no longer needs a Google Drive link.
            connection.execSQL(
                "ALTER TABLE incoming_telegram_messages ADD COLUMN sourcePhotos TEXT NOT NULL DEFAULT '[]'"
            )
        }
    },
    object : Migration(22, 23) {
        override fun migrate(connection: SQLiteConnection) {
            // Room derives index names from the table name, so they are recreated after the rename.
            connection.execSQL("DROP INDEX index_incoming_telegram_messages_chatId_messageId")
            connection.execSQL("DROP INDEX index_incoming_telegram_messages_status_verifyAfter")
            connection.execSQL("ALTER TABLE incoming_telegram_messages RENAME TO incomeTab")
            // The download lease was redundant: ownership is guarded by status + revision in one worker.
            connection.execSQL("ALTER TABLE incomeTab DROP COLUMN leaseToken")
            connection.execSQL("ALTER TABLE incomeTab DROP COLUMN leaseUntil")
            connection.execSQL("CREATE UNIQUE INDEX index_incomeTab_chatId_messageId ON incomeTab(chatId, messageId)")
            connection.execSQL("CREATE INDEX index_incomeTab_status_verifyAfter ON incomeTab(status, verifyAfter)")
        }
    },
    object : Migration(23, 24) {
        override fun migrate(connection: SQLiteConnection) {
            // Keep the compact sender identity used for deduplication before removing the TDLib dump.
            connection.execSQL("ALTER TABLE incomeTab ADD COLUMN senderIdentity TEXT")
            connection.prepare("SELECT id, rawMessage FROM incomeTab").use { query ->
                while (query.step()) {
                    val sender = com.rieltor.domain.model.senderFromRaw(query.getText(1)) ?: continue
                    connection.prepare("UPDATE incomeTab SET senderIdentity=? WHERE id=?").use { update ->
                        update.bindText(1, sender)
                        update.bindLong(2, query.getLong(0))
                        update.step()
                    }
                }
            }
            connection.execSQL("ALTER TABLE incomeTab DROP COLUMN rawMessage")
        }
    },
    object : Migration(24, 25) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL("ALTER TABLE incomeTab DROP COLUMN receivedAt")
        }
    },
    object : Migration(25, 26) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL("ALTER TABLE listings RENAME TO adsTab")
            // Room index names include the table name.
            connection.execSQL("DROP INDEX index_listings_adId")
            connection.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_adsTab_adId` ON `adsTab` (`adId`)")
            connection.execSQL("DROP INDEX index_listings_chatId_messageId")
            connection.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_adsTab_chatId_messageId` ON `adsTab` (`chatId`, `messageId`)")
            connection.execSQL("DROP INDEX index_listings_status_sourceCreatedAt_id")
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_adsTab_status_sourceCreatedAt_id` ON `adsTab` (`status`, `sourceCreatedAt`, `id`)")
            connection.execSQL("DROP INDEX index_listings_status_location_typeOfRealty_currency_price")
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_adsTab_status_location_typeOfRealty_currency_price` ON `adsTab` (`status`, `location`, `typeOfRealty`, `currency`, `price`)")
            connection.execSQL("DROP INDEX index_listings_status_tiktokStatus_sourceCreatedAt")
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_adsTab_status_tiktokStatus_sourceCreatedAt` ON `adsTab` (`status`, `tiktokStatus`, `sourceCreatedAt`)")
            connection.execSQL("DROP INDEX index_listings_status_threadsStatus_sourceCreatedAt")
            connection.execSQL("CREATE INDEX IF NOT EXISTS `index_adsTab_status_threadsStatus_sourceCreatedAt` ON `adsTab` (`status`, `threadsStatus`, `sourceCreatedAt`)")
        }
    },
    object : Migration(26, 27) {
        override fun migrate(connection: SQLiteConnection) {
            // Recover user IDs only; channel identities are not Telegram user IDs.
            connection.prepare("SELECT id, senderIdentity FROM incomeTab WHERE userId IS NULL AND senderIdentity IS NOT NULL").use { query ->
                while (query.step()) {
                    val userId = query.getText(1).toLongOrNull()?.takeIf { it > 0 } ?: continue
                    connection.prepare("UPDATE incomeTab SET userId=? WHERE id=?").use { update ->
                        update.bindLong(1, userId)
                        update.bindLong(2, query.getLong(0))
                        update.step()
                    }
                }
            }
            connection.execSQL("ALTER TABLE incomeTab DROP COLUMN senderIdentity")
        }
    },
    object : Migration(27, 28) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL("""
                CREATE TABLE repostTab (
                    id INTEGER NOT NULL PRIMARY KEY,
                    tiktokRepostedAt INTEGER, threadsRepostedAt INTEGER,
                    tiktokStatus TEXT NOT NULL, threadsStatus TEXT NOT NULL,
                    tiktokState TEXT NOT NULL, threadsState TEXT NOT NULL,
                    FOREIGN KEY(id) REFERENCES adsTab(id) ON UPDATE NO ACTION ON DELETE CASCADE
                )
            """.trimIndent())
            val columns = "id, tiktokRepostedAt, threadsRepostedAt, tiktokStatus, threadsStatus, tiktokState, threadsState"
            connection.execSQL("INSERT INTO repostTab ($columns) SELECT $columns FROM adsTab")
            connection.execSQL("DROP INDEX index_adsTab_status_tiktokStatus_sourceCreatedAt")
            connection.execSQL("DROP INDEX index_adsTab_status_threadsStatus_sourceCreatedAt")
            columns.split(", ").drop(1).forEach { column ->
                connection.execSQL("ALTER TABLE adsTab DROP COLUMN $column")
            }
            connection.execSQL("CREATE INDEX index_repostTab_tiktokStatus ON repostTab(tiktokStatus)")
            connection.execSQL("CREATE INDEX index_repostTab_threadsStatus ON repostTab(threadsStatus)")
        }
    },
    object : Migration(28, 29) {
        override fun migrate(connection: SQLiteConnection) {
            connection.execSQL("DROP INDEX index_adsTab_status_sourceCreatedAt_id")
            connection.execSQL("ALTER TABLE adsTab RENAME COLUMN sourceCreatedAt TO timestamp")
            listOf("createdAt", "updatedAt", "publishedAt").forEach { column ->
                connection.execSQL("ALTER TABLE adsTab DROP COLUMN $column")
            }
            connection.execSQL("CREATE INDEX index_adsTab_status_timestamp_id ON adsTab(status, timestamp, id)")
        }
    },
)

private fun backfillLocations(connection: SQLiteConnection, codes: Set<String>) {
    connection.prepare("SELECT id, rawText FROM adsTab WHERE location='OTHER' ORDER BY id").use { query ->
        connection.prepare("UPDATE adsTab SET location=? WHERE id=?").use { update ->
            while (query.step()) {
                val location = PrepareCatalogListingUseCase.detectLocation(query.getText(1)) ?: continue
                if (location !in codes) continue
                update.bindText(1, location)
                update.bindLong(2, query.getLong(0))
                update.step()
                update.reset()
            }
        }
    }
}

class RoomDatabaseStore(
    path: Path,
    val settings: com.rieltor.infrastructure.config.JsonSettingsStore = com.rieltor.infrastructure.config.JsonSettingsStore(
        path.resolveSibling("settings.json")
    ),
    private val ownsSettings: Boolean = true
) : AutoCloseable {
    internal val dispatchSession = java.util.UUID.randomUUID().toString()
    internal val room: RieltorDatabase

    init {
        path.parent?.let(Files::createDirectories)
        room = Room.databaseBuilder<RieltorDatabase>(name = path.toAbsolutePath().toString())
            .setDriver(BundledSQLiteDriver())
            // Synchronous repository callers can occupy every shared IO slot while
            // waiting in runBlocking. Room must have its own IO parallelism budget.
            .setQueryCoroutineContext(Dispatchers.IO.limitedParallelism(2))
            .addMigrations(*migrations(settings.snapshot().stabilityWindowMinutes * 60_000))
            .fallbackToDestructiveMigration(true)
            .addCallback(object : RoomDatabase.Callback() {
                override fun onOpen(connection: SQLiteConnection) {
                    connection.execSQL("PRAGMA busy_timeout=5000")
                    connection.execSQL("PRAGMA secure_delete=ON")

                }
            })
            .build()

        // Force opening and schema validation before the store becomes injectable.
        blocking { it.catalogDao().restoreInterruptedTurns(dispatchSession) }
        restrictFilePermissions(path)
    }

    internal fun <T> blocking(block: suspend (RieltorDatabase) -> T): T = runBlocking {
        block(room)
    }

    override fun close() {
        room.close(); if (ownsSettings) settings.close()
    }

    private fun restrictFilePermissions(path: Path) {
        runCatching {
            Files.setPosixFilePermissions(
                path,
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            )
        }
    }
}
