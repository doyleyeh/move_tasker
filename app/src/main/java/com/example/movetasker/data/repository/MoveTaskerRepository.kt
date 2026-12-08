package com.example.movetasker.data.repository

import com.example.movetasker.data.dao.CopiedRecordDao
import com.example.movetasker.data.dao.MoveLogDao
import com.example.movetasker.data.dao.RuleDao
import com.example.movetasker.data.entity.CopiedRecordEntity
import com.example.movetasker.data.entity.MoveLogEntity
import com.example.movetasker.data.entity.MoveLogWithRule
import com.example.movetasker.data.entity.MoveStatus
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.entity.TransferMode
import com.example.movetasker.util.RuleExecutionStore
import kotlinx.coroutines.flow.Flow

class MoveTaskerRepository(
    private val ruleDao: RuleDao,
    private val moveLogDao: MoveLogDao,
    private val copiedRecordDao: CopiedRecordDao
) : RuleExecutionStore {
    fun getRules(): Flow<List<RuleEntity>> = ruleDao.getAllRules()

    fun getEnabledRules(): Flow<List<RuleEntity>> = ruleDao.getEnabledRules()

    suspend fun getEnabledRulesOnce(): List<RuleEntity> = ruleDao.getEnabledRulesOnce()

    suspend fun getRuleById(id: Long): RuleEntity? = ruleDao.getRuleById(id)

    fun observeRule(id: Long): Flow<RuleEntity?> = ruleDao.observeRuleById(id)

    suspend fun insertRule(rule: RuleEntity) = ruleDao.insertRule(rule)

    suspend fun updateRule(rule: RuleEntity) = ruleDao.updateRuleAndInvalidateCopies(rule)

    suspend fun setRuleEnabled(id: Long, enabled: Boolean) = ruleDao.setRuleEnabled(id, enabled)

    suspend fun deleteRule(rule: RuleEntity) = ruleDao.deleteRule(rule)

    suspend fun insertLog(log: MoveLogEntity) = moveLogDao.insertLog(log)

    fun getRecentLogs(limit: Int): Flow<List<MoveLogEntity>> = moveLogDao.getRecentLogs(limit)

    fun getRecentLogsWithRule(limit: Int): Flow<List<MoveLogWithRule>> = moveLogDao.getRecentLogsWithRule(limit)

    suspend fun hasLogForSource(sourcePath: String): Boolean = moveLogDao.hasLogForSource(sourcePath)

    override suspend fun getLatestLogForRule(ruleId: Long): MoveLogEntity? = moveLogDao.getLatestLogForRule(ruleId)

    override suspend fun getCopiedRecord(
        ruleId: Long,
        sourceKey: String
    ): CopiedRecordEntity? = copiedRecordDao.getRecord(ruleId, sourceKey)

    override suspend fun getCopiedRecordsForRule(
        ruleId: Long
    ): List<CopiedRecordEntity> = copiedRecordDao.getRecordsForRule(ruleId)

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
        record: CopiedRecordEntity?
    ) = copiedRecordDao.replaceRecords(rule, retiredSourceKeys, record)

    override suspend fun ruleFoldersAreCurrent(rule: RuleEntity): Boolean =
        ruleDao.getRuleById(rule.id)?.hasSameFoldersAs(rule) == true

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
