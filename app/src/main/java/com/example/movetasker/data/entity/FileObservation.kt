package com.example.movetasker.data.entity

import androidx.room.Entity
import androidx.room.ForeignKey

@Entity(
    tableName = "file_observations",
    primaryKeys = ["ruleId", "sourceKey"],
    foreignKeys = [ForeignKey(
        entity = RuleEntity::class,
        parentColumns = ["id"],
        childColumns = ["ruleId"],
        onDelete = ForeignKey.CASCADE
    )]
)
data class FileObservation(
    val ruleId: Long,
    val sourceKey: String,
    val size: Long,
    val modified: Long,
    /** Android elapsed realtime at first sight. A smaller value after a reboot starts a new observation. */
    val unchangedSince: Long
)
