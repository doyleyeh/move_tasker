package com.example.movetasker.storage

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.movetasker.data.entity.ConflictPolicy
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.local.AppDatabase
import com.example.movetasker.data.repository.MoveTaskerRepository
import com.example.movetasker.util.RuleExecutor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class InterruptedMoveTest {
    private class StopProcess : Error()

    @Test fun restartRecoversStagedFileAfterRuleDeletionWithoutOverwritingReplacement() =
        exerciseInterruption(afterUnlink = false)

    @Test fun restartCannotDeleteAnIdenticalReplacementWithSkipPolicy() =
        exerciseInterruption(afterUnlink = true)

    private fun exerciseInterruption(afterUnlink: Boolean) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val dbName = "stage-" + UUID.randomUUID()
        val root = File(context.cacheDir, dbName)
        val sourceDir = root.resolve("source").apply { check(mkdirs()) }
        val destDir = root.resolve("dest").apply { check(mkdirs()) }
        val original = sourceDir.resolve("capture.txt").apply { writeText("complete") }
        val mod = original.lastModified()
        val unrelated = sourceDir.resolve(".movetasker.del.unowned").apply { writeText("keep") }
        fun openDb() = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
        fun repository(db: AppDatabase) = MoveTaskerRepository(db.ruleDao(), db.moveLogDao(), db.copiedRecordDao())
        var db = openDb()
        try {
            val store = repository(db)
            val rule = RuleEntity(id = 12, name = "Move", sourcePath = sourceDir.path,
                destinationPath = destDir.path, conflictPolicy = ConflictPolicy.SKIP)
            store.insertRule(rule)
            val src = object : LocalStorageEndpoint(sourceDir) {
                override fun deleteStagedIfUnchanged(stagedItem: StorageItem, originalItem: StorageItem,
                    expectedSize: Long, expectedSha256: ByteArray): SafeDeleteResult {
                    if (afterUnlink) assertEquals(SafeDeleteResult.Deleted,
                        super.deleteStagedIfUnchanged(stagedItem, originalItem, expectedSize, expectedSha256))
                    throw StopProcess()
                }
            }
            val dest = object : LocalStorageEndpoint(destDir) {
                override fun tryFastLocalMove(sourceFile: File, relativeDir: String, targetName: String): WrittenFile? = null
            }
            val first = RuleExecutor(store, { src to dest }, { true })
            try {
                first.executeRule(rule)
                throw AssertionError("Expected interruption")
            } catch (_: StopProcess) { }
            assertEquals("complete", destDir.resolve("capture.txt").readText())
            assertFalse(original.exists())
            assertEquals(1, store.moveStages(rule.id).size)
            if (!afterUnlink) store.deleteRule(rule)
            db.close()
            db = openDb()

            original.writeText(if (afterUnlink) "complete" else "new")
            assertTrue(original.setLastModified(mod))
            val afterRestart = repository(db)
            val next = RuleExecutor(afterRestart, { LocalStorageEndpoint(sourceDir) to dest }, { true })
            next.recoverInterruptedMoves { saved ->
                assertEquals(sourceDir.path, saved.sourcePath)
                LocalStorageEndpoint(sourceDir)
            }
            assertTrue(afterRestart.moveStages(rule.id).isEmpty())
            assertEquals("keep", unrelated.readText())
            if (afterUnlink) {
                val result = next.executeRule(rule)
                assertEquals(0, result.transferred)
                assertEquals(1, result.skipped)
                assertEquals("complete", original.readText())
            } else {
                assertEquals("new", original.readText())
                assertEquals("complete", sourceDir.resolve("capture (1).txt").readText())
                assertNotNull(afterRestart.getLatestLogForRule(rule.id)?.errorMessage)
            }
        } finally {
            db.close()
            context.deleteDatabase(dbName)
            root.deleteRecursively()
        }
    }
}
