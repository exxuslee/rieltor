package com.rieltor.infrastructure.database.model

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "repostAssignments", indices = [Index("attempt", unique = true)])
data class RepostAssignment(
    @PrimaryKey val identity: String,
    val attempt: String,
    val profile: String,
    val destination: String,
    val account: String?,
    val status: String,
    val owner: String? = null,
)

@Entity(tableName = "repostAliases", indices = [Index("identity")])
data class RepostAlias(@PrimaryKey val alias: String, val identity: String, val firstSeen: Long?)

@Entity(tableName = "repostTurns")
data class RepostTurn(@PrimaryKey val scope: String, val preferred: String, val previous: String? = null, val attempt: String? = null)
