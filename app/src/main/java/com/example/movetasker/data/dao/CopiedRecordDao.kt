package com.example.movetasker.data.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.example.movetasker.data.entity.CopiedRecordEntity
import com.example.movetasker.data.entity.RuleEntity

@Dao
interface CopiedRecordDao {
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

    @Transaction
    suspend fun replaceRecords(rule: RuleEntity, retiredSourceKeys: Set<String>, record: CopiedRecordEntity?) {
        // A transfer can finish after the user has changed the rule's folders or deleted it.
        if (getRule(rule.id)?.hasSameFoldersAs(rule) != true) return
        for (key in retiredSourceKeys) deleteRecord(rule.id, key)
        if (record != null) upsert(record)
    }

    @Query("DELETE FROM copied_records WHERE ruleId = :ruleId")
    suspend fun deleteForRule(ruleId: Long)
}
