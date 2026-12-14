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
import com.example.movetasker.data.entity.RuleEntity

@Dao
interface CopiedRecordDao {
    @Transaction
    suspend fun beginStage(stage: MoveSourceStage) {
        saveStage(stage)
        deleteRecord(stage.ruleId, stage.sourceKey)
    }

    @Query("SELECT DISTINCT ruleId FROM move_source_stages")
    suspend fun rulesWithMoveStages(): List<Long>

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
