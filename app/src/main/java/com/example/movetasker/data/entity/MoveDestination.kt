package com.example.movetasker.data.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

/** A published name remains owned after its source is removed. It never authorizes deletion. */
@Entity(
    tableName = "move_destinations",
    primaryKeys = ["ruleId", "directoryKey", "nameKey"],
    foreignKeys = [ForeignKey(
        entity = RuleEntity::class, parentColumns = ["id"], childColumns = ["ruleId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index(value = ["ruleId", "sourceKey"])]
)
data class MoveDestination(
    val ruleId: Long,
    val directoryKey: String,
    val nameKey: String,
    val sourceKey: String,
    val displayName: String
)
