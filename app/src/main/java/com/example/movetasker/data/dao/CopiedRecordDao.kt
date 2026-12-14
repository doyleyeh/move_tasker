package com.example.movetasker.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.example.movetasker.data.entity.CopiedRecordEntity
import com.example.movetasker.data.entity.MoveLogEntity
import com.example.movetasker.data.entity.MoveDestination
import com.example.movetasker.data.entity.MoveSourceStage
import com.example.movetasker.data.entity.MoveStatus
import com.example.movetasker.data.entity.TransferMode
import com.example.movetasker.data.entity.OverwriteStage
import com.example.movetasker.data.entity.RuleEntity

@Dao
interface CopiedRecordDao {
    @Transaction
    suspend fun beginStage(stage: MoveSourceStage) {
        saveStage(stage)
        deleteRecord(stage.ruleId, stage.sourceKey)
    }

    @Query("SELECT ruleId FROM move_source_stages UNION SELECT ruleId FROM overwrite_stages")
    suspend fun rulesWithPendingRecovery(): List<Long>

    // Synchronous writes are part of the provider's blocking rename sequence on the IO worker.
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun saveOverwriteStage(stage: OverwriteStage)

    @Query("DELETE FROM overwrite_stages WHERE ruleId = :id AND requestedName = :name")
    fun finishOverwriteStage(id: Long, name: String)

    @Query("SELECT * FROM overwrite_stages WHERE ruleId = :id")
    suspend fun overwriteStages(id: Long): List<OverwriteStage>

    @Query("UPDATE overwrite_stages SET reported = 1 WHERE ruleId = :id AND requestedName = :name AND reported = 0")
    suspend fun markReported(id: Long, name: String): Int

    @Transaction
    suspend fun reportOverwrite(stage: OverwriteStage, retire: Boolean) {
        if (markReported(stage.ruleId, stage.requestedName) == 1) {
            insertBackupLog(MoveLogEntity(
                ruleId = stage.ruleId, timestamp = System.currentTimeMillis(), transferMode = TransferMode.COPY,
                status = MoveStatus.FAILED, sourcePath = stage.sourcePath, destinationPath = stage.backupPath,
                errorMessage = stage.warning()
            ))
        }
        if (retire || getRule(stage.ruleId) == null) finishOverwriteStage(stage.ruleId, stage.requestedName)
    }

    @Query("DELETE FROM overwrite_stages WHERE ruleId = :id AND relativeDir = :dir " +
        "AND backupName = :name AND backupDocumentId = :documentId")
    suspend fun handOffBackup(id: Long, dir: String, name: String, documentId: String)

    @Query("SELECT * FROM move_source_stages WHERE ruleId = :id")
    suspend fun moveStages(id: Long): List<MoveSourceStage>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveStage(stage: MoveSourceStage)

    @Query("DELETE FROM move_source_stages WHERE ruleId = :id AND requestedName = :name")
    suspend fun finishStage(id: Long, name: String)

    @Query(
        "SELECT EXISTS(SELECT 1 FROM copied_records " +
            "WHERE ruleId = :ruleId AND sourceKey = :sourceKey " +
            "AND fileSize = :fileSize AND lastModified = :lastModified)"
    )
    suspend fun hasMatchingRecord(
        ruleId: Long,
        sourceKey: String,
        fileSize: Long,
        lastModified: Long
    ): Boolean

    @Query(
        "SELECT * FROM copied_records " +
            "WHERE ruleId = :ruleId AND sourceKey = :sourceKey LIMIT 1"
    )
    suspend fun getRecord(ruleId: Long, sourceKey: String): CopiedRecordEntity?

    @Query("SELECT * FROM copied_records WHERE ruleId = :ruleId")
    suspend fun getRecordsForRule(ruleId: Long): List<CopiedRecordEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(record: CopiedRecordEntity)

    @Query("DELETE FROM copied_records WHERE ruleId = :ruleId AND sourceKey = :sourceKey")
    suspend fun deleteRecord(ruleId: Long, sourceKey: String)

    @Query("SELECT * FROM rules WHERE id = :id")
    suspend fun getRule(id: Long): RuleEntity?

    @Insert
    suspend fun insertBackupLog(log: MoveLogEntity)

    @Query("SELECT * FROM move_destinations WHERE ruleId = :id AND directoryKey = :dir AND nameKey = :name")
    suspend fun moveDestination(id: Long, dir: String, name: String): MoveDestination?

    @Query("SELECT displayName FROM move_destinations WHERE ruleId = :id AND sourceKey = :sourceKey ORDER BY rowid DESC LIMIT 1")
    suspend fun lastMovedName(id: Long, sourceKey: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveMoveDestination(claim: MoveDestination)

    @Query("DELETE FROM move_destinations WHERE ruleId = :id AND directoryKey = :dir AND nameKey = :name")
    suspend fun deleteMoveDestination(id: Long, dir: String, name: String)

    @Transaction
    suspend fun updateMoveDestination(rule: RuleEntity, slot: MoveDestination, replacement: MoveDestination?): Boolean {
        if (getRule(rule.id)?.hasSameFoldersAs(rule) != true) return false
        if (replacement == null) deleteMoveDestination(rule.id, slot.directoryKey, slot.nameKey)
        else saveMoveDestination(replacement)
        return true
    }

    @Transaction
    suspend fun replaceRecords(
        rule: RuleEntity, retiredSourceKeys: Set<String>, record: CopiedRecordEntity?,
        confirmedPending: CopiedRecordEntity? = null
    ) {
        // Commit the pending record (or the detached-rule warning) and retire its journal
        // entry in one transaction. A failed commit leaves the journal available on restart.
        if (record?.pendingBackupName != null && record.pendingBackupDocumentId != null) {
            handOffBackup(rule.id, record.destDir.orEmpty(), record.pendingBackupName, record.pendingBackupDocumentId)
        }
        // A transfer can finish after the user has changed the rule's folders or deleted it.
        if (getRule(rule.id)?.hasSameFoldersAs(rule) != true) {
            record?.retainedBackupLog(rule)?.let { insertBackupLog(it) }
            return
        }
        val affectedKeys = if (record == null) retiredSourceKeys else retiredSourceKeys + record.sourceKey
        for (key in affectedKeys) {
            val previous = getRecord(rule.id, key) ?: continue
            if (previous.pendingBackupName != null && previous != confirmedPending &&
                (record == null || previous.pendingBackupName != record.pendingBackupName || previous.destDir != record.destDir ||
                    previous.pendingBackupDocumentId != record.pendingBackupDocumentId ||
                    previous.pendingBackupSha256 != record.pendingBackupSha256)) {
                previous.retainedBackupLog(rule)?.let { insertBackupLog(it) }
            }
        }
        for (key in retiredSourceKeys) deleteRecord(rule.id, key)
        if (record != null) upsert(record)
    }

    @Query("DELETE FROM copied_records WHERE ruleId = :ruleId")
    suspend fun deleteForRule(ruleId: Long)
}
