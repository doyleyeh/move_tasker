package com.example.movetasker.data.entity

import androidx.room.Entity

// Independent of the rule's lifetime. A folder edit or deletion must not lose the old file.
@Entity(tableName = "overwrite_stages", primaryKeys = ["ruleId", "requestedName"])
data class OverwriteStage(
    val ruleId: Long,
    val requestedName: String,
    val sourcePath: String,
    val destinationIdentity: String,
    val relativeDir: String,
    val targetName: String,
    val backupPath: String,
    val backupName: String,
    val backupDocumentId: String?,
    val reported: Boolean = false
) {
    fun warning() = "Copy interrupted while replacing '$targetName'. Check '$backupPath' for the previous " +
        "version. Move the backup to a safe location before retrying."
}
