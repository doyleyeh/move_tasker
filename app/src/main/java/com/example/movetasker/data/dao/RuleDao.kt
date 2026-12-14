package com.example.movetasker.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Update
import com.example.movetasker.data.entity.FileObservation
import com.example.movetasker.data.entity.CopiedRecordEntity
import com.example.movetasker.data.entity.MoveLogEntity
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.util.RuleCycleException
import com.example.movetasker.util.RuleCycles
import kotlinx.coroutines.flow.Flow

@Dao
interface RuleDao {
    @Query("SELECT * FROM rules ORDER BY id DESC")
    fun getAllRules(): Flow<List<RuleEntity>>

    @Query("SELECT * FROM rules WHERE enabled = 1")
    fun getEnabledRules(): Flow<List<RuleEntity>>

    @Query("SELECT * FROM rules WHERE enabled = 1")
    suspend fun getEnabledRulesOnce(): List<RuleEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertRule(rule: RuleEntity): Long

    @Transaction
    suspend fun insertValidatedRule(rule: RuleEntity): Long {
        requireAcyclic(rule)
        return insertRule(rule)
    }

    suspend fun requireAcyclic(rule: RuleEntity) {
        if (rule.enabled && RuleCycles.wouldCycle(rule, getEnabledRulesOnce())) throw RuleCycleException()
    }

    @Update
    suspend fun updateRule(rule: RuleEntity)

    @Query("UPDATE rules SET enabled = :enabled WHERE id = :id")
    suspend fun setRuleEnabled(id: Long, enabled: Boolean)

    @Query("DELETE FROM copied_records WHERE ruleId = :id")
    suspend fun clearCopiedRecords(id: Long)

    @Query("SELECT * FROM copied_records WHERE ruleId = :id AND pendingBackupName IS NOT NULL")
    suspend fun retainedCopies(id: Long): List<CopiedRecordEntity>

    @Insert
    suspend fun insertBackupLogs(logs: List<MoveLogEntity>)

    suspend fun logRetainedBackups(rule: RuleEntity) {
        val logs = retainedCopies(rule.id).mapNotNull { it.retainedBackupLog(rule) }
        if (logs.isNotEmpty()) insertBackupLogs(logs)
    }

    @Query("DELETE FROM move_destinations WHERE ruleId = :id")
    suspend fun clearMoveDestinations(id: Long)

    @Query("DELETE FROM file_observations WHERE ruleId = :id")
    suspend fun clearFileObservations(id: Long)

    @Query("SELECT * FROM file_observations WHERE ruleId = :id")
    suspend fun fileObservations(id: Long): List<FileObservation>

    @Query("SELECT * FROM file_observations WHERE ruleId = :id AND sourceKey IN (:keys)")
    suspend fun fileObservations(id: Long, keys: List<String>): List<FileObservation>

    @Query("DELETE FROM file_observations WHERE ruleId = :id AND sourceKey IN (:keys)")
    suspend fun removeFileObservations(id: Long, keys: List<String>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun storeFileObservations(entries: List<FileObservation>)

    @Transaction
    suspend fun applyFileObservations(rule: RuleEntity, entries: List<FileObservation>, retired: Collection<String>) {
        // The rule may have been edited while the provider was enumerating its source.
        if (!rule.waitForStableFiles || getRuleById(rule.id) != rule) return
        for (keys in retired.chunked(900)) removeFileObservations(rule.id, keys)
        if (entries.isNotEmpty()) storeFileObservations(entries)
    }

    @Transaction
    suspend fun changeEnabled(id: Long, enabled: Boolean) {
        val rule = getRuleById(id) ?: return
        if (enabled) requireAcyclic(rule.copy(enabled = true))
        if (!enabled && rule.waitForStableFiles) clearFileObservations(id)
        setRuleEnabled(id, enabled)
    }

    @Transaction
    suspend fun updateRuleAndInvalidateCopies(rule: RuleEntity) {
        val previous = getRuleById(rule.id) ?: return
        requireAcyclic(rule)
        if (previous.waitForStableFiles && previous != rule) clearFileObservations(rule.id)
        if (!previous.hasSameFoldersAs(rule)) {
            logRetainedBackups(previous)
            clearCopiedRecords(rule.id)
            clearMoveDestinations(rule.id)
        }
        updateRule(rule)
    }

    @Transaction
    suspend fun deleteRule(rule: RuleEntity) {
        val current = getRuleById(rule.id) ?: return
        logRetainedBackups(current)
        deleteRuleRow(current)
    }

    @Delete
    suspend fun deleteRuleRow(rule: RuleEntity)

    @Query("SELECT * FROM rules WHERE id = :id")
    suspend fun getRuleById(id: Long): RuleEntity?

    @Query("SELECT * FROM rules WHERE id = :id")
    fun observeRuleById(id: Long): Flow<RuleEntity?>
}
