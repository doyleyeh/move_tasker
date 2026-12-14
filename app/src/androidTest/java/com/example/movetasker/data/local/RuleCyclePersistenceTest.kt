package com.example.movetasker.data.local

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.movetasker.data.entity.ConflictPolicy
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.entity.TransferMode
import com.example.movetasker.data.repository.MoveTaskerRepository
import com.example.movetasker.util.RuleCycleException
import com.example.movetasker.util.RuleExecutor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RuleCyclePersistenceTest {
    @Test
    fun rejectsSavesAndEnablesAndStopsPreviouslySavedLoopsBeforeStorageAccess() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = db.ruleDao()
            val repo = MoveTaskerRepository(dao, db.moveLogDao(), db.copiedRecordDao())
            val first = RuleEntity(name = "out", sourcePath = "/a", destinationPath = "/b", extensionsFilter = "jpg")
            val id = repo.insertRule(first)
            val back = first.copy(name = "back", sourcePath = "/b", destinationPath = "/a")
            suspend fun rejected(save: suspend () -> Unit) {
                try {
                    save()
                    fail("A matching rule cycle was accepted")
                } catch (_: RuleCycleException) { }
            }
            rejected { repo.insertRule(back) }
            val disabled = repo.insertRule(back.copy(enabled = false))
            rejected { repo.setRuleEnabled(disabled, true) }
            assertFalse(dao.getRuleById(disabled)!!.enabled)
            repo.updateRule(back.copy(id = disabled, extensionsFilter = "mp4"))
            rejected { repo.updateRule(back.copy(id = disabled)) }
            assertEquals("mp4", dao.getRuleById(disabled)!!.extensionsFilter)
            dao.updateRule(back.copy(id = disabled)) // configuration written by a previous version
            val executor = RuleExecutor(repo, { error("cyclic rules must stop before opening folders") }, { true })
            assertNotNull(executor.executeRule(first.copy(id = id)).error)
        } finally {
            db.close()
        }
    }

    @Test
    fun mixedCycleIsRejectedOnSaveEnableAndExecution() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = db.ruleDao()
            val repo = MoveTaskerRepository(dao, db.moveLogDao(), db.copiedRecordDao())
            val first = RuleEntity(name = "AB", sourcePath = "/a", destinationPath = "/b",
                transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.OVERWRITE)
            repo.insertRule(first)
            repo.insertRule(first.copy(name = "BC", sourcePath = "/b", destinationPath = "/c"))
            val back = first.copy(name = "CA", sourcePath = "/c", destinationPath = "/a", transferMode = TransferMode.MOVE)
            try {
                repo.insertRule(back)
                fail("Saving a repeating route must fail")
            } catch (_: RuleCycleException) { }
            val id = repo.insertRule(back.copy(enabled = false))
            try {
                repo.setRuleEnabled(id, true)
                fail("Enabling a repeating route must fail")
            } catch (_: RuleCycleException) { }
            assertFalse(dao.getRuleById(id)!!.enabled)

            dao.updateRule(back.copy(id = id)) // Simulate a rule saved by an older version.
            var opened = false
            val executor = RuleExecutor(repo, { opened = true; error("Unexpected storage access") }, { true })
            for (rule in repo.getEnabledRulesOnce()) assertNotNull(executor.executeRule(rule).error)
            assertFalse(opened)
        } finally {
            db.close()
        }
    }
}
