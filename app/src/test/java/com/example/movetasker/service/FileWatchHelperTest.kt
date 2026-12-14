package com.example.movetasker.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class FileWatchHelperTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun debounceCoalescesBurstIntoSingleExecution() = runTest {
        val triggered = mutableListOf<Long>()
        val scheduler = RuleDebounceScheduler<Long>(
            scope = this,
            debounceMs = 1_500L,
            nowMillis = { testScheduler.currentTime },
            onTrigger = { ruleId, _ -> triggered.add(ruleId) }
        )

        // Fire 10 bursts for rule 1, 100ms apart
        repeat(10) { index ->
            scheduler.schedule(1L, "photo.jpg")
            if (index < 9) {
                advanceTimeBy(100L)
                runCurrent()
            }
        }
        assertTrue("Burst should not trigger before quiet period elapses", triggered.isEmpty())

        // Still 1ms shy of the 1,500ms quiet period after the 10th event
        advanceTimeBy(1_499L)
        runCurrent()
        assertTrue("Should not trigger before full 1,500ms quiet period", triggered.isEmpty())

        // Crossing 1,500ms quiet period fires once
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(1L), triggered)

        // Independent scheduling for rule 1 and rule 2; cancelling rule 1 leaves rule 2 intact
        triggered.clear()
        scheduler.schedule(1L, "photo.jpg")
        advanceTimeBy(500L)
        runCurrent()
        scheduler.schedule(2L, "clip.mp4")
        advanceTimeBy(500L)
        runCurrent()
        scheduler.cancel(1L)

        // Rule 1's original deadline (1,500ms) passes without firing
        advanceTimeBy(600L)
        runCurrent()
        assertTrue("Cancelled rule 1 must not trigger", triggered.isEmpty())

        // Rule 2 reaches 1,500ms from its schedule call and fires independently
        advanceTimeBy(400L)
        runCurrent()
        assertEquals(listOf(2L), triggered)

        // cancelAll prevents any scheduled rules from firing
        triggered.clear()
        scheduler.schedule(1L, "photo.jpg")
        scheduler.schedule(2L, "clip.mp4")
        advanceTimeBy(1_000L)
        runCurrent()
        scheduler.cancelAll()
        advanceTimeBy(2_000L)
        runCurrent()
        assertTrue("cancelAll must prevent all pending triggers", triggered.isEmpty())
    }

    @Test
    fun busySiblingCannotPostponeReadyFilesAndRecreatedPathWaitsForItsOwnClose() = runTest {
        val batches = mutableListOf<Set<String>>()
        val scheduler = RuleDebounceScheduler<Long>(
            scope = this,
            debounceMs = 100,
            nowMillis = { testScheduler.currentTime },
            onTrigger = { _, paths -> batches.add(paths) }
        )
        scheduler.schedule(1L, "album/a.jpg")
        scheduler.schedule(1L, "album/b.jpg")
        scheduler.schedule(1L, "album/replaced.jpg")
        repeat(3) {
            advanceTimeBy(30)
            scheduler.schedule(1L, "busy.jpg")
        }
        scheduler.discard(1L, "album/replaced.jpg")
        advanceTimeBy(10)
        runCurrent()
        assertEquals(listOf(setOf("album/a.jpg", "album/b.jpg")), batches)

        advanceTimeBy(90)
        runCurrent()
        assertEquals(listOf(setOf("album/a.jpg", "album/b.jpg"), setOf("busy.jpg")), batches)
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun removedDirectoryInvalidatesAlreadyDispatchedWorkWithoutDroppingOtherPaths() = runTest {
        val release = CompletableDeferred<Unit>()
        val scheduler = RuleDebounceScheduler<Long>(
            scope = this,
            debounceMs = 100,
            nowMillis = { testScheduler.currentTime },
            onTrigger = { _, _ -> release.await() }
        )
        listOf("album/moved.jpg", "album/nested/moved.jpg", "album2/stays.jpg", "reopened.jpg")
            .forEach { scheduler.schedule(1L, it) }
        advanceTimeBy(100)
        runCurrent()
        assertTrue(scheduler.isDispatched(1L, "album/moved.jpg"))
        scheduler.discardDirectory(1L, "album")
        scheduler.schedule(1L, "reopened.jpg")
        assertFalse(scheduler.isDispatched(1L, "album/moved.jpg"))
        assertFalse(scheduler.isDispatched(1L, "album/nested/moved.jpg"))
        assertFalse(scheduler.isDispatched(1L, "reopened.jpg"))
        assertTrue(scheduler.isDispatched(1L, "album2/stays.jpg"))
        release.complete(Unit)
        advanceTimeBy(100)
        runCurrent()
        assertEquals(0, scheduler.pendingCount())
    }

    @Test
    fun eventMaskHandlesCloseWriteMovedToAndIsDirHighBit() {
        val access = 0x00000001
        val open = 0x00000020
        val closeWrite = FileWatchEventHelper.CLOSE_WRITE
        val movedTo = FileWatchEventHelper.MOVED_TO
        val create = FileWatchEventHelper.CREATE
        val isDir = FileWatchEventHelper.ISDIR

        assertEquals(0x00000008, closeWrite)
        assertEquals(0x00000080, movedTo)
        assertEquals(0x00000100, create)
        assertEquals(0x40000000, isDir)
        assertEquals(0x00000FFF, FileWatchEventHelper.ALL_EVENTS)

        // File completion events trigger transfer, not subdir attach
        assertTrue(FileWatchEventHelper.shouldTriggerTransfer(closeWrite))
        assertFalse(FileWatchEventHelper.isSubdirEvent(closeWrite))

        assertTrue(FileWatchEventHelper.shouldTriggerTransfer(movedTo))
        assertFalse(FileWatchEventHelper.isSubdirEvent(movedTo))

        // Plain file CREATE should wait for CLOSE_WRITE
        assertFalse(FileWatchEventHelper.shouldTriggerTransfer(create))
        assertFalse(FileWatchEventHelper.isSubdirEvent(create))

        // Directory CREATE | ISDIR (0x40000100) attaches subdir watch, does not trigger transfer
        val createDir = create or isDir
        assertEquals(0x40000100, createDir)
        assertFalse(FileWatchEventHelper.shouldTriggerTransfer(createDir))
        assertTrue(FileWatchEventHelper.isSubdirEvent(createDir))

        // Directory MOVED_TO | ISDIR (0x40000080) attaches a subdir watch; its contents have no file completion signal
        val movedToDir = movedTo or isDir
        assertEquals(0x40000080, movedToDir)
        assertFalse(FileWatchEventHelper.shouldTriggerTransfer(movedToDir))
        assertTrue(FileWatchEventHelper.isSubdirEvent(movedToDir))

        // Non-transfer read/open events (with or without ISDIR) are ignored
        assertFalse(FileWatchEventHelper.shouldTriggerTransfer(access))
        assertFalse(FileWatchEventHelper.isSubdirEvent(access))
        assertFalse(FileWatchEventHelper.shouldTriggerTransfer(open))
        assertFalse(FileWatchEventHelper.isSubdirEvent(open))
        assertFalse(FileWatchEventHelper.shouldTriggerTransfer(access or isDir))
        assertFalse(FileWatchEventHelper.isSubdirEvent(access or isDir))
        assertFalse(FileWatchEventHelper.shouldTriggerTransfer(open or isDir))
        assertFalse(FileWatchEventHelper.isSubdirEvent(open or isDir))
    }

    @Test
    fun collectWatchableDirectoriesRespectsSubfolderFlagAndCap() {
        val root = tempFolder.newFolder("watch_root")
        for (i in 1..70) {
            File(root, "sub_%03d".format(i)).mkdirs()
        }

        // includeSubfolders = false -> only root directory
        val flat = FileWatchEventHelper.collectWatchableDirectories(
            rootDir = root,
            includeSubfolders = false
        )
        assertEquals(1, flat.size)
        assertEquals(root.canonicalPath, flat.first().canonicalPath)

        // includeSubfolders = true -> capped at MAX_OBSERVERS_PER_RULE (64)
        val recursive = FileWatchEventHelper.collectWatchableDirectories(
            rootDir = root,
            includeSubfolders = true
        )
        assertEquals(FileWatchEventHelper.MAX_OBSERVERS_PER_RULE, recursive.size)
        assertEquals(64, recursive.size)

        // Already watching 60 directories -> at most 4 additional directories returned
        val alreadyWatched = recursive.take(60).map { it.canonicalPath }.toSet()
        val incremental = FileWatchEventHelper.collectWatchableDirectories(
            rootDir = root,
            includeSubfolders = true,
            alreadyWatchedCanonicalPaths = alreadyWatched
        )
        assertEquals(4, incremental.size)
        assertTrue(incremental.none { it.canonicalPath in alreadyWatched })
    }

    @Test
    fun triggerFailureIsIsolatedAndDoesNotBlockSubsequentTriggers() = runTest {
        val succeeded = mutableListOf<Long>()
        val capturedErrors = mutableListOf<Pair<Long, Throwable>>()
        var failFirst = true

        val scheduler = RuleDebounceScheduler<Long>(
            scope = this,
            debounceMs = 1_500L,
            nowMillis = { testScheduler.currentTime },
            onTrigger = { ruleId, _ ->
                if (ruleId == 1L && failFirst) {
                    failFirst = false
                    throw IllegalStateException("Simulated transient DB failure")
                }
                succeeded.add(ruleId)
            },
            onError = { ruleId, throwable ->
                capturedErrors.add(ruleId to throwable)
            }
        )

        scheduler.schedule(1L, "photo.jpg")
        advanceTimeBy(1_500L)
        runCurrent()

        assertEquals(1, capturedErrors.size)
        assertEquals(1L, capturedErrors.first().first)
        assertTrue(capturedErrors.first().second is IllegalStateException)
        assertTrue(succeeded.isEmpty())
        assertEquals(0, scheduler.pendingCount())

        // Subsequent triggers on both the failed rule and another rule still execute
        scheduler.schedule(1L, "photo.jpg")
        scheduler.schedule(2L, "clip.mp4")
        assertEquals(2, scheduler.pendingCount())

        advanceTimeBy(1_500L)
        runCurrent()

        assertEquals(listOf(1L, 2L), succeeded.sorted())
        assertEquals(0, scheduler.pendingCount())
    }
}
