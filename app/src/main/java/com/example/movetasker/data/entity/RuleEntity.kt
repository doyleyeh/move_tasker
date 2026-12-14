package com.example.movetasker.data.entity

import androidx.room.Entity
import androidx.room.ColumnInfo
import androidx.room.PrimaryKey

@Entity(tableName = "rules")
data class RuleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val sourcePath: String,
    val destinationPath: String,
    val fileTypeFilter: FileTypeFilter = FileTypeFilter.ALL,
    val extensionsFilter: String? = null,
    val enabled: Boolean = true,
    val sourceUri: String? = null,
    val destinationUri: String? = null,
    val transferMode: TransferMode = TransferMode.MOVE,
    val includeSubfolders: Boolean = false,
    val conflictPolicy: ConflictPolicy = ConflictPolicy.RENAME,
    val wifiOnly: Boolean = false,
    @ColumnInfo(defaultValue = "0") val waitForStableFiles: Boolean = false
) {
    fun isSafCapable(): Boolean = !sourceUri.isNullOrBlank() && !destinationUri.isNullOrBlank()

    fun hasSameFoldersAs(other: RuleEntity): Boolean =
        sourcePath == other.sourcePath && sourceUri == other.sourceUri &&
            destinationPath == other.destinationPath && destinationUri == other.destinationUri
}
