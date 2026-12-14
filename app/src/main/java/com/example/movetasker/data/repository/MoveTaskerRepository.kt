package com.example.movetasker.data.repository

import com.example.movetasker.data.dao.CopiedRecordDao
import com.example.movetasker.data.dao.MoveLogDao
import com.example.movetasker.data.dao.RuleDao
import com.example.movetasker.data.entity.CopiedRecordEntity
import com.example.movetasker.data.entity.FileObservation
import com.example.movetasker.data.entity.MoveDestination
import com.example.movetasker.data.entity.MoveSourceStage
import com.example.movetasker.data.entity.MoveLogEntity
import com.example.movetasker.data.entity.MoveLogWithRule
import com.example.movetasker.data.entity.MoveStatus
import com.example.movetasker.data.entity.OverwriteStage
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.entity.TransferMode
import com.example.movetasker.util.RuleExecutionStore
import com.example.movetasker.util.RuleCycles
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class MoveTaskerRepository(
    private val ruleDao: RuleDao,
    private val moveLogDao: MoveLogDao,
    private val copiedRecordDao: CopiedRecordDao
) : RuleExecutionStore {
    // Saving an edit and an irreversible filesystem step have a defined order. Verification
    // and copying run outside this lock, so a slow transfer does not block ordinary edits.
    private val ruleWriteLocks = ConcurrentHashMap<Long, Mutex>()
    private fun writeLock(id: Long): Mutex = ruleWriteLocks.computeIfAbsent(id) { Mutex() }

    fun getRules(): Flow<List<RuleEntity>> = ruleDao.getAllRules()

    fun getEnabledRules(): Flow<List<RuleEntity>> = ruleDao.getEnabledRules()

    suspend fun getEnabledRulesOnce(): List<RuleEntity> = ruleDao.getEnabledRulesOnce()

    suspend fun getRuleById(id: Long): RuleEntity? = ruleDao.getRuleById(id)

    fun observeRule(id: Long): Flow<RuleEntity?> = ruleDao.observeRuleById(id)

    suspend fun insertRule(rule: RuleEntity) = writeLock(rule.id).withLock { ruleDao.insertValidatedRule(rule) }

    suspend fun updateRule(rule: RuleEntity) = writeLock(rule.id).withLock { ruleDao.updateRuleAndInvalidateCopies(rule) }

    suspend fun setRuleEnabled(id: Long, enabled: Boolean) = writeLock(id).withLock { ruleDao.changeEnabled(id, enabled) }

    suspend fun deleteRule(rule: RuleEntity) = writeLock(rule.id).withLock { ruleDao.deleteRule(rule) }

    suspend fun insertLog(log: MoveLogEntity) = moveLogDao.insertLog(log)

    fun getRecentLogs(limit: Int): Flow<List<MoveLogEntity>> = moveLogDao.getRecentLogs(limit)

    fun getRecentLogsWithRule(limit: Int): Flow<List<MoveLogWithRule>> = moveLogDao.getRecentLogsWithRule(limit)

    suspend fun hasLogForSource(sourcePath: String): Boolean = moveLogDao.hasLogForSource(sourcePath)

    override suspend fun getLatestLogForRule(ruleId: Long): MoveLogEntity? = moveLogDao.getLatestLogForRule(ruleId)

    override suspend fun getCopiedRecord(
        ruleId: Long,
        sourceKey: String
    ): CopiedRecordEntity? = copiedRecordDao.getRecord(ruleId, sourceKey)

    override suspend fun rulesWithPendingRecovery() = copiedRecordDao.rulesWithPendingRecovery()
    override fun saveOverwriteStage(stage: OverwriteStage) = copiedRecordDao.saveOverwriteStage(stage)
    override fun finishOverwriteStage(ruleId: Long, name: String) = copiedRecordDao.finishOverwriteStage(ruleId, name)
    override suspend fun overwriteStages(ruleId: Long) = copiedRecordDao.overwriteStages(ruleId)
    override suspend fun reportOverwrite(stage: OverwriteStage, retire: Boolean) = copiedRecordDao.reportOverwrite(stage, retire)

    override suspend fun moveStages(ruleId: Long) = copiedRecordDao.moveStages(ruleId)
    override suspend fun beginStage(rule: RuleEntity, stage: MoveSourceStage) = copiedRecordDao.beginStage(stage)
    override suspend fun saveStage(stage: MoveSourceStage) = copiedRecordDao.saveStage(stage)
    override suspend fun finishStage(stage: MoveSourceStage) =
        copiedRecordDao.finishStage(stage.ruleId, stage.requestedName)

    override suspend fun getCopiedRecordsForRule(
        ruleId: Long
    ): List<CopiedRecordEntity> = copiedRecordDao.getRecordsForRule(ruleId)

    override suspend fun moveDestination(id: Long, dir: String, name: String): MoveDestination? =
        copiedRecordDao.moveDestination(id, dir, name)

    override suspend fun lastMovedName(id: Long, sourceKey: String): String? =
        copiedRecordDao.lastMovedName(id, sourceKey)

    override suspend fun updateMoveDestination(rule: RuleEntity, slot: MoveDestination, replacement: MoveDestination?): Boolean =
        copiedRecordDao.updateMoveDestination(rule, slot, replacement)

    override suspend fun hasCopiedRecord(
        ruleId: Long,
        sourceKey: String,
        fileSize: Long,
        lastModified: Long
    ): Boolean = copiedRecordDao.hasMatchingRecord(ruleId, sourceKey, fileSize, lastModified)

    override suspend fun recordCopied(
        ruleId: Long,
        sourceKey: String,
        fileSize: Long,
        lastModified: Long,
        copiedAt: Long
    ) {
        recordCopied(
            ruleId = ruleId,
            sourceKey = sourceKey,
            fileSize = fileSize,
            lastModified = lastModified,
            copiedAt = copiedAt,
            destName = null,
            transferMode = TransferMode.COPY
        )
    }

    override suspend fun recordCopied(
        ruleId: Long,
        sourceKey: String,
        fileSize: Long,
        lastModified: Long,
        copiedAt: Long,
        destName: String?,
        transferMode: TransferMode
    ) {
        recordCopied(
            ruleId = ruleId,
            sourceKey = sourceKey,
            fileSize = fileSize,
            lastModified = lastModified,
            copiedAt = copiedAt,
            destName = destName,
            transferMode = transferMode,
            destDir = null
        )
    }

    override suspend fun recordCopied(
        ruleId: Long,
        sourceKey: String,
        fileSize: Long,
        lastModified: Long,
        copiedAt: Long,
        destName: String?,
        transferMode: TransferMode,
        destDir: String?
    ) {
        copiedRecordDao.upsert(
            CopiedRecordEntity(
                ruleId = ruleId,
                sourceKey = sourceKey,
                fileSize = fileSize,
                lastModified = lastModified,
                copiedAt = copiedAt,
                destName = destName,
                transferMode = transferMode,
                destDir = destDir
            )
        )
    }

    override suspend fun replaceCopiedRecords(
        rule: RuleEntity,
        retiredSourceKeys: Set<String>,
        record: CopiedRecordEntity?,
        confirmedPending: CopiedRecordEntity?
    ) = copiedRecordDao.replaceRecords(rule, retiredSourceKeys, record, confirmedPending)

    override suspend fun ruleIsCurrent(rule: RuleEntity): Boolean = ruleDao.getRuleById(rule.id) == rule

    override suspend fun ruleWouldCycle(rule: RuleEntity): Boolean =
        rule.enabled && RuleCycles.wouldCycle(rule, ruleDao.getEnabledRulesOnce())

    override suspend fun <T> withCurrentRule(rule: RuleEntity, action: suspend () -> T): T =
        writeLock(rule.id).withLock { super<RuleExecutionStore>.withCurrentRule(rule, action) }

    override suspend fun fileObservations(ruleId: Long, keys: Set<String>?): List<FileObservation> =
        if (keys == null) ruleDao.fileObservations(ruleId)
        else keys.chunked(900).flatMap { ruleDao.fileObservations(ruleId, it) }

    override suspend fun applyFileObservations(
        rule: RuleEntity, entries: List<FileObservation>, retired: Collection<String>
    ) = ruleDao.applyFileObservations(rule, entries, retired)

    override suspend fun deleteCopiedRecord(ruleId: Long, sourceKey: String) {
        copiedRecordDao.deleteRecord(ruleId, sourceKey)
    }

    override suspend fun saveMoveResult(
        rule: RuleEntity,
        sourceFilePath: String,
        destinationFilePath: String,
        status: MoveStatus,
        error: String?,
        transferMode: TransferMode
    ) {
        val log = MoveLogEntity(
            timestamp = System.currentTimeMillis(),
            sourcePath = sourceFilePath,
            destinationPath = destinationFilePath,
            ruleId = rule.id,
            status = status,
            errorMessage = error,
            transferMode = transferMode
        )
        insertLog(log)
    }
}
