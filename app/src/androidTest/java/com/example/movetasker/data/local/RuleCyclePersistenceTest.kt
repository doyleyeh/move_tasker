package com.example.movetasker.data.local

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.movetasker.data.entity.RuleEntity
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
}
