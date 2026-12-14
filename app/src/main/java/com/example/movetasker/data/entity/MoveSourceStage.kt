package com.example.movetasker.data.entity

import androidx.room.Entity

/** Written before renaming a source. Survives editing or deleting its rule. */
@Entity(tableName = "move_source_stages", primaryKeys = ["ruleId", "requestedName"])
data class MoveSourceStage(
    val ruleId: Long,
    val requestedName: String,
    val sourcePath: String,
    val sourceUri: String?,
    val sourceIdentity: String,
    val sourceKey: String,
    val originalRelativePath: String,
    val parentDocumentId: String?,
    val destination: String,
    val actualName: String? = null,
    val stagedDocumentId: String? = null
) {
    fun sourceRule() = RuleEntity(id = ruleId, name = "", sourcePath = sourcePath,
        sourceUri = sourceUri, destinationPath = "")
}
