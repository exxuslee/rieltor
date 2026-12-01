package com.rieltor.infrastructure.database.local

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

internal object RepostQueueMigration : Migration(39, 40) {
    override fun migrate(connection: SQLiteConnection) = with(connection) {
        execSQL("CREATE TABLE repostAliases (alias TEXT NOT NULL PRIMARY KEY, identity TEXT NOT NULL, firstSeen INTEGER)")
        execSQL("CREATE INDEX index_repostAliases_identity ON repostAliases(identity)")
        execSQL("CREATE TABLE repostAssignments (identity TEXT NOT NULL PRIMARY KEY, attempt TEXT NOT NULL, profile TEXT NOT NULL, destination TEXT NOT NULL, account TEXT, status TEXT NOT NULL, owner TEXT)")
        execSQL("CREATE UNIQUE INDEX index_repostAssignments_attempt ON repostAssignments(attempt)")
        execSQL("CREATE TABLE repostTurns (scope TEXT NOT NULL PRIMARY KEY, preferred TEXT NOT NULL, previous TEXT, attempt TEXT)")
        execSQL("ALTER TABLE statisticsEvents ADD COLUMN profile TEXT")
        execSQL("UPDATE statisticsEvents SET profile='iryna' WHERE kind IN ('TIKTOK','THREADS')")
        // Include retained events even when their catalog row has expired. Connected aliases
        // identify edits (same source) and reimports (same catalog id) transitively.
        execSQL("CREATE TEMP TABLE links (a TEXT NOT NULL, b TEXT NOT NULL, PRIMARY KEY(a,b))")
        for (table in listOf("adsTab", "statisticsEvents")) {
            execSQL("""INSERT OR IGNORE INTO links SELECT 'ad:' || adId,
                CASE WHEN messageId IS NULL THEN 'ad:' || adId ELSE 'msg:' || chatId || ':' || messageId END
                FROM $table WHERE adId IS NOT NULL""")
        }
        execSQL("""INSERT OR IGNORE INTO links SELECT 'msg:' || chatId || ':' || messageId,
            'msg:' || chatId || ':' || messageId FROM statisticsEvents
            WHERE adId IS NULL AND messageId IS NOT NULL AND kind IN ('TIKTOK','THREADS')""")
        execSQL("INSERT OR IGNORE INTO links SELECT b,a FROM links")
        execSQL("""WITH RECURSIVE family(alias,member) AS (
            SELECT a,a FROM links UNION SELECT f.alias,l.b FROM family f JOIN links l ON l.a=f.member
        ) INSERT INTO repostAliases SELECT alias, MIN(member), NULL FROM family GROUP BY alias""")
        execSQL("""UPDATE repostAliases SET firstSeen=(SELECT COALESCE(i.sourceCreatedAt,a.timestamp)
            FROM adsTab a LEFT JOIN incomeTab i ON i.chatId=a.chatId AND i.messageId=a.messageId
            WHERE alias LIKE 'ad:%' AND a.adId=substr(alias,4))""")
        execSQL("DROP TABLE links")
        for ((kind, column) in listOf("TIKTOK" to "repostTikTok", "THREADS" to "repostThreads")) {
            execSQL("""INSERT OR IGNORE INTO statisticsEvents(kind,sourceKey,chatId,messageId,listingId,adId,occurredAt,messageThreadId,profile)
                SELECT '$kind',adId,chatId,messageId,id,adId,NULL,messageThreadId,'iryna' FROM adsTab
                WHERE $column IN ('PUBLISHED','DELIVERED_DRAFT')""")
        }
        execSQL("""INSERT OR IGNORE INTO repostAssignments(identity,attempt,profile,destination,account,status)
            SELECT r.identity, 'legacy:' || r.identity, 'iryna', e.kind, NULL,
                CASE WHEN e.kind='TIKTOK' AND a.repostTikTok='DELIVERED_DRAFT' THEN 'DELIVERED_DRAFT' ELSE 'PUBLISHED' END
            FROM statisticsEvents e JOIN repostAliases r ON r.alias=COALESCE('ad:' || e.adId,'msg:' || e.chatId || ':' || e.messageId)
            LEFT JOIN adsTab a ON a.adId=e.adId
            WHERE e.kind IN ('TIKTOK','THREADS') ORDER BY e.occurredAt IS NULL,e.occurredAt,e.kind""")
        for ((kind,column) in listOf("TIKTOK" to "repostTikTok", "THREADS" to "repostThreads")) {
            execSQL("""INSERT OR IGNORE INTO repostAssignments(identity,attempt,profile,destination,account,status)
                SELECT identity,'legacy:' || identity,'iryna','$kind',NULL,'UNKNOWN'
                FROM adsTab JOIN repostAliases ON alias='ad:' || adId
                WHERE $column NOT IN ('PENDING','PREPARED','FAILED')""")
        }
        if (prepare("SELECT 1 FROM repostAssignments WHERE status IN ('DELIVERED_DRAFT','PUBLISHED') LIMIT 1").use { it.step() }) {
            execSQL("INSERT INTO repostTurns(scope,preferred) VALUES ('profile','kateryna')")
        }
    }
}
