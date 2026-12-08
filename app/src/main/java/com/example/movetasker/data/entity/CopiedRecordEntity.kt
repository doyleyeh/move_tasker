package com.example.movetasker.data.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

@Entity(
    tableName = "copied_records",
    primaryKeys = ["ruleId", "sourceKey"],
    foreignKeys = [
        ForeignKey(
            entity = RuleEntity::class,
            parentColumns = ["id"],
            childColumns = ["ruleId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["ruleId"])]
)
data class CopiedRecordEntity(
    val ruleId: Long,
    val sourceKey: String,
    val fileSize: Long,
    val lastModified: Long,
    val copiedAt: Long,
    val destName: String? = null,
    val transferMode: TransferMode = TransferMode.COPY,
    val destDir: String? = null
)
