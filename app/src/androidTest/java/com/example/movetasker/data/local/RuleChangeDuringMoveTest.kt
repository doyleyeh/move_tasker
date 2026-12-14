package com.example.movetasker.data.local

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.movetasker.data.entity.MoveStatus
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.entity.TransferMode
import com.example.movetasker.data.repository.MoveTaskerRepository
import com.example.movetasker.storage.LocalStorageEndpoint
import com.example.movetasker.util.RuleExecutionStore
import com.example.movetasker.util.RuleExecutor
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RuleChangeDuringMoveTest {
    @Test
    fun savedCopySettingStopsTheNextFileAndQueuedOldMove() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "rule-change-" + UUID.randomUUID())
        val source = root.resolve("source").apply { mkdirs() }
        val target = root.resolve("target").apply { mkdirs() }
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val repo = MoveTaskerRepository(db.ruleDao(), db.moveLogDao(), db.copiedRecordDao())
            val draft = RuleEntity(name = "two files", sourcePath = source.path, destinationPath = target.path)
            val rule = draft.copy(id = repo.insertRule(draft))
            val copy = rule.copy(transferMode = TransferMode.COPY)
            val store = object : RuleExecutionStore by repo {
                override suspend fun saveMoveResult(rule: RuleEntity, sourceFilePath: String,
                    destinationFilePath: String, status: MoveStatus, error: String?, transferMode: TransferMode) {
                    repo.saveMoveResult(rule, sourceFilePath, destinationFilePath, status, error, transferMode)
                    if (status == MoveStatus.SUCCESS && sourceFilePath.endsWith("a.jpg")) repo.updateRule(copy)
                }
            }
            source.resolve("a.jpg").writeText("one")
            source.resolve("b.jpg").writeText("two")
            val executor = RuleExecutor(store, { LocalStorageEndpoint(source) to LocalStorageEndpoint(target) }, { true })
            val interrupted = executor.executeRule(rule)
            assertEquals(1, interrupted.transferred)
            assertNotNull(interrupted.error)
            assertEquals("two", source.resolve("b.jpg").readText())
            assertFalse(target.resolve("b.jpg").exists())
            assertNotNull(executor.executeRule(rule).error)
            assertEquals(1, executor.executeRule(copy).transferred)
            assertEquals("two", target.resolve("b.jpg").readText())
            assertTrue(source.resolve("b.jpg").exists())
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }
}
