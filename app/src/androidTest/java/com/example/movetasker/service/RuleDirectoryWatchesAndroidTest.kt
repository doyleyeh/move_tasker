package com.example.movetasker.service

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.util.FileRuleEvaluator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class RuleDirectoryWatchesAndroidTest {
    private val parent = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
        "watch-" + UUID.randomUUID()).canonicalFile
    private val source = File(parent, "source")
    private val attachedRoots = LinkedBlockingQueue<Unit>()
    private val invalidatedRoots = LinkedBlockingQueue<Unit>()
    private val readyFiles = LinkedBlockingQueue<String>()

    private fun rule(name: String, extension: String) = WatchedRule(
        RuleEntity(name = name, sourcePath = source.path, destinationPath = "",
            extensionsFilter = extension),
        source.path
    )

    private fun makeWatches() = RuleDirectoryWatches(
        observe = { dir, callback ->
            observeDirectory(dir, callback).also { if (dir == source) attachedRoots.offer(Unit) }
        },
        onFile = { watch, event, relative ->
            if (FileWatchEventHelper.shouldTriggerTransfer(event) &&
                FileRuleEvaluator.matches(watch.rule, relative, isDirectory = false)
            ) readyFiles.offer(watch.rule.name + "/" + relative)
        },
        onInvalidate = { _, relative -> if (relative.isEmpty()) invalidatedRoots.offer(Unit) }
    )

    @Test
    fun bothRulesReceiveTheirOwnCloseWritesWhenMonitoringOneDirectory() {
        assertTrue(source.mkdirs())
        val watches = makeWatches()
        try {
            watches.replace(setOf(rule("photos", "jpg"), rule("videos", "mp4")))
            source.resolve("one.jpg").writeText("photo")
            source.resolve("two.mp4").writeText("video")
            assertEquals(setOf("photos/one.jpg", "videos/two.mp4"),
                setOf(readyFiles.await("first close"), readyFiles.await("second close")))
        } finally {
            watches.close()
            parent.deleteRecursively()
        }
    }

    @Test
    fun recreatingAnInitiallyAbsentRootResumesWithoutChangingTheRule() {
        assertTrue(parent.mkdir())
        val watches = makeWatches()
        try {
            watches.replace(setOf(rule("photos", "jpg")))
            assertTrue(source.mkdir())
            attachedRoots.await("initial source observer")
            source.resolve("first.jpg").writeText("one")
            assertEquals("photos/first.jpg", readyFiles.await("first close"))
            invalidatedRoots.clear()
            assertTrue(source.renameTo(parent.resolve("old-source")))
            invalidatedRoots.await("old source detached")
            assertTrue(source.mkdir())
            attachedRoots.await("replacement source observer")
            source.resolve("second.jpg").writeText("two")
            assertEquals("photos/second.jpg", readyFiles.await("replacement close"))
        } finally {
            watches.close()
            parent.deleteRecursively()
        }
    }

    private fun <T> LinkedBlockingQueue<T>.await(description: String): T =
        poll(10, TimeUnit.SECONDS) ?: throw AssertionError("Timed out waiting for " + description)
}
