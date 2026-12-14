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
    val destDir: String? = null,
    val pendingBackupName: String? = null,
    val pendingBackupDocumentId: String? = null,
    val pendingBackupSha256: String? = null
) {
    fun retainedBackupLog(rule: RuleEntity): MoveLogEntity? {
        val backup = pendingBackupName ?: return null
        val destination = rule.destinationPath.ifBlank { rule.destinationUri.orEmpty() }.trimEnd('/')
        val location = listOfNotNull(destination, destDir?.takeIf { it.isNotEmpty() }, backup).joinToString("/")
        return MoveLogEntity(
            ruleId = rule.id, timestamp = System.currentTimeMillis(), transferMode = TransferMode.COPY,
            status = MoveStatus.FAILED, sourcePath = rule.sourcePath.ifBlank { rule.sourceUri.orEmpty() },
            destinationPath = location,
            errorMessage = "Rule '${rule.name}' stopped tracking this pending copy. Check the previous version at '$location'."
        )
    }
}
