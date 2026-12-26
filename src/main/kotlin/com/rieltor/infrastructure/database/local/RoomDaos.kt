package com.rieltor.infrastructure.database.local

import androidx.room.*
import com.rieltor.infrastructure.database.model.*

private const val REPOST_SOURCE_ALLOWED = """
    (a.chatId=:chatId OR EXISTS (
        SELECT 1 FROM incomeTab i WHERE i.repostAdId=a.adId AND i.chatId=:chatId
          AND i.status='PROMOTED' AND i.isAllowRepost=1
    ))
    AND NOT EXISTS (SELECT 1 FROM incomeTab i WHERE i.chatId=a.chatId AND i.messageId IS a.messageId AND i.isAllowRepost=0)
"""

@Dao
internal interface CatalogDao {
    @Query("SELECT * FROM incomeTab")
    suspend fun allSources(): List<IncomingEntity>

    @Query("DELETE FROM incomeTab WHERE chatId=:chat AND messageId IS :message")
    suspend fun deleteSource(chat: Long, message: Long?)

    @Query("DELETE FROM adsTab WHERE adsTab.id=:id")
    suspend fun deleteListing(id: Long)

    @Query("SELECT * FROM incomeTab WHERE chatId=:chat AND messageId=:message")
    suspend fun source(chat: Long, message: Long): IncomingEntity?

    @Query("SELECT * FROM incomeTab WHERE messageId IS NOT NULL AND status NOT IN ('DELETED','NEEDS_REVIEW') ORDER BY sourceCreatedAt DESC, id DESC")
    suspend fun sources(): List<IncomingEntity>

    @Upsert
    suspend fun saveSource(row: IncomingEntity): Long

    @Query("SELECT * FROM adsTab WHERE id=:id")
    suspend fun listing(id: Long): AdEntity?

    @Query("SELECT * FROM adsTab WHERE chatId=:chat AND messageId IS :message")
    suspend fun listingForSource(chat: Long, message: Long?): AdEntity?

    @Query("SELECT * FROM adsTab ORDER BY timestamp DESC, id DESC")
    suspend fun listings(): List<AdEntity>

    @Query("""
        SELECT a.* FROM adsTab a
        LEFT JOIN repostAliases alias ON alias.alias='ad:' || a.adId
        LEFT JOIN repostAssignments job ON job.identity=alias.identity
        WHERE a.status='ACTIVE'
          AND (:id IS NULL OR a.id=:id)
          AND NOT EXISTS (SELECT 1 FROM repostAssignments busy
              WHERE busy.profile=:profile AND busy.destination=:destination AND busy.owner=:owner
                AND busy.status IN ('SENDING','PREPARED'))
          AND $REPOST_SOURCE_ALLOWED
          AND (job.identity IS NULL OR (job.profile=:profile AND job.destination=:destination AND job.account=:account
              AND (job.owner IS NULL OR job.owner != :owner) AND job.status IN ('PREPARED','FAILED')))
        ORDER BY a.repeats ASC, CASE WHEN job.status='FAILED' THEN 1 ELSE 0 END, a.timestamp DESC, a.id DESC
        LIMIT 1
    """)
    suspend fun candidate(chatId: Long, profile: String, destination: String, account: String, id: Long?, owner: String): AdEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM adsTab a WHERE a.id=:id AND a.status='ACTIVE' AND $REPOST_SOURCE_ALLOWED)")
    suspend fun isAutomaticRepostAllowed(id: Long, chatId: Long): Boolean

    @Query("SELECT identity FROM repostAliases WHERE alias=:alias")
    suspend fun identity(alias: String): String?
    @Query("SELECT MIN(firstSeen) FROM repostAliases WHERE identity=:first OR identity=:second")
    suspend fun firstSeen(first: String, second: String): Long?
    @Upsert suspend fun alias(row: RepostAlias)
    @Query("UPDATE repostAliases SET identity=:to WHERE identity=:from")
    suspend fun merge(from: String, to: String)
    @Query("SELECT * FROM repostAssignments WHERE identity=:identity")
    suspend fun assignment(identity: String): RepostAssignment?
    @Query("SELECT * FROM repostAssignments WHERE attempt=:attempt")
    suspend fun attempt(attempt: String): RepostAssignment?
    @Upsert suspend fun assign(row: RepostAssignment)
    @Query("DELETE FROM repostAssignments WHERE identity=:identity")
    suspend fun removeAssignment(identity: String)
    @Query("SELECT preferred FROM repostTurns WHERE scope=:scope")
    suspend fun preferred(scope: String): String?
    @Query("""UPDATE repostTurns SET preferred=COALESCE(previous,preferred),previous=NULL,attempt=NULL
        WHERE attempt IN (SELECT attempt FROM repostAssignments WHERE status='PREPARED' AND owner != :session)""")
    suspend fun restoreInterruptedTurns(session: String)
    @Upsert suspend fun turn(row: RepostTurn)
    @Query("UPDATE repostTurns SET preferred=COALESCE(previous,preferred),previous=NULL,attempt=NULL WHERE attempt=:attempt")
    suspend fun restoreTurn(attempt: String)
    @Query("UPDATE repostTurns SET previous=NULL,attempt=NULL WHERE attempt=:attempt")
    suspend fun confirmTurn(attempt: String)

    suspend fun link(row: AdEntity): String {
        val ad = "ad:${row.adId}"
        val message = row.messageId?.let { "msg:${row.chatId}:$it" }
        val left = identity(ad) ?: ad
        val right = message?.let { identity(it) } ?: left
        val created = row.messageId?.let { source(row.chatId, it)?.sourceCreatedAt } ?: row.timestamp
        val earliest = minOf(created, firstSeen(left, right) ?: created)
        val keep = if (left == right) left else {
            val leftJob = assignment(left)
            val rightJob = assignment(right)
            val primary = if (priority(rightJob) > priority(leftJob)) right else left
            val other = if (primary == left) right else left
            removeAssignment(other)
            if (priority(leftJob) == 2 && priority(rightJob) == 2) {
                // Both requests may already be in flight. A rejection of either one cannot reopen the merged object.
                val kept = checkNotNull(if (primary == left) leftJob else rightJob)
                assign(kept.copy(status = "UNKNOWN", owner = null))
            }
            merge(other, primary)
            primary
        }
        alias(RepostAlias(ad, keep, earliest))
        message?.let { alias(RepostAlias(it, keep, earliest)) }
        return keep
    }

    /** Keep the strongest delivery evidence when a source edit joins catalog identities. */
    private fun priority(job: RepostAssignment?) = when (job?.status) {
        "PUBLISHED", "DELIVERED_DRAFT" -> 3
        "SENDING", "UNKNOWN" -> 2
        null -> 0
        else -> 1
    }

    @Query("UPDATE adsTab SET repostTikTok=:status WHERE id=:id")
    suspend fun updateTikTok(id: Long, status: String)

    @Query("UPDATE adsTab SET repostThreads=:status WHERE id=:id")
    suspend fun updateThreads(id: Long, status: String)

    @Query("SELECT EXISTS(SELECT 1 FROM adsTab WHERE id=:id AND status='ACTIVE')")
    suspend fun isActive(id: Long): Boolean

    @Query("SELECT photos FROM adsTab WHERE adId=:adId")
    suspend fun photosForAd(adId: String): String?

    @Query("SELECT * FROM adsTab WHERE (chatId=:chat AND messageId IS :message) OR adId=:adId")
    suspend fun promotionMatches(chat: Long, message: Long?, adId: String): List<AdEntity>

    @Query("SELECT EXISTS(SELECT 1 FROM statisticsEvents WHERE kind='ACCEPTED' AND sourceKey=:sourceKey)")
    suspend fun wasAccepted(sourceKey: String): Boolean

    @Query("SELECT COUNT(*) FROM adsTab")
    suspend fun count(): Int

    @Upsert
    suspend fun saveAd(row: AdEntity): Long

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun recordStatistic(event: StatisticsEvent)

    /** Preserve publication history when advertisement content changes. */
    @Transaction
    suspend fun saveListing(row: AdEntity): Long {
        val previous = if (row.id > 0) listing(row.id) else null
        previous?.let { link(it) }
        link(row)
        val preserved = row.copy(
            repostTikTok = previous?.repostTikTok ?: row.repostTikTok,
            repostThreads = previous?.repostThreads ?: row.repostThreads,
        )
        val id =
            saveAd(preserved.copy(typeOfRealty = com.rieltor.domain.model.CatalogCodes.normalizeType(row.typeOfRealty))).takeIf { it > 0 }
                ?: row.id
        return id
    }

    @Query("SELECT " + CatalogListingRow.COLUMNS + " FROM adsTab WHERE id=:id AND status='ACTIVE' AND currency='USD' AND price>0")
    suspend fun publicListing(id: Long): CatalogListingRow?

    @RawQuery
    suspend fun query(query: androidx.room.RoomRawQuery): List<CatalogListingRow>
}
