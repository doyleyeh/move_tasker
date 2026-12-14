package com.example.movetasker.service

import com.example.movetasker.data.entity.RuleEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RuleDirectoryWatchesTest {
    @get:Rule val temp = TemporaryFolder()
    private val active = mutableMapOf<File, (Int, String?) -> Unit>()
    private val events = mutableListOf<Pair<String, String>>()
    private val invalidated = mutableListOf<Pair<String, String>>()
    private val watches = RuleDirectoryWatches(
        observe = { dir, send ->
            check(active.put(dir, send) == null) { "Second observer for $dir" }
            AutoCloseable { check(active.remove(dir) === send) }
        },
        onFile = { rule, _, path -> events.add(rule.rule.name to path) },
        onInvalidate = { rule, path -> invalidated.add(rule.rule.name to path) }
    )

    private fun rule(name: String, root: File, recursive: Boolean = false) = WatchedRule(
        RuleEntity(name = name, sourcePath = root.path, destinationPath = "", includeSubfolders = recursive),
        root.canonicalPath
    )

    @Test
    fun overlappingAndIdenticalRootsShareOneObserverAndKeepDistinctRelativePaths() {
        val root = temp.newFolder("source").canonicalFile
        val child = root.resolve("child").apply { mkdir() }
        val flat = rule("flat", root)
        val recursive = rule("recursive", root, true)
        val nested = rule("nested", child)
        watches.replace(setOf(flat, recursive, nested))
        val rootObserver = active.getValue(root)
        val childObserver = active.getValue(child)
        rootObserver(FileWatchEventHelper.CLOSE_WRITE, "a.jpg")
        childObserver(FileWatchEventHelper.MOVED_TO, "b.mp4")
        assertEquals(setOf("flat" to "a.jpg", "recursive" to "a.jpg",
            "recursive" to "child/b.mp4", "nested" to "b.mp4"), events.toSet())
        watches.replace(setOf(nested, recursive))
        assertTrue(rootObserver === active[root])
        assertTrue(childObserver === active[child])
        events.clear()
        rootObserver(FileWatchEventHelper.CLOSE_WRITE, "c.jpg")
        assertEquals(listOf("recursive" to "c.jpg"), events)
        watches.close()
        assertTrue(active.isEmpty())
    }

    @Test
    fun missingRootAndItsReplacementAttachWithoutRestartingOrTrustingTheOldObserver() {
        val parent = temp.newFolder("selected").canonicalFile
        val album = parent.resolve("album")
        val root = album.resolve("in")
        val photos = rule("photos", root)
        watches.replace(setOf(photos))
        assertFalse(root in active)
        assertTrue(root.mkdirs())
        val directoryCreated = FileWatchEventHelper.CREATE or FileWatchEventHelper.ISDIR
        active.getValue(parent)(directoryCreated, "album")
        val old = active.getValue(root)
        old(FileWatchEventHelper.CLOSE_WRITE, "first.jpg")
        assertTrue(album.renameTo(parent.resolve("old")))
        // The producer can recreate the path before the observer thread handles MOVED_FROM.
        assertTrue(root.mkdirs())
        active.getValue(parent)(FileWatchEventHelper.MOVED_FROM or FileWatchEventHelper.ISDIR, "album")
        assertFalse(root in active)
        active.getValue(parent)(directoryCreated, "album")
        old(FileWatchEventHelper.MOVE_SELF, null)
        old(FileWatchEventHelper.CLOSE_WRITE, "stale.jpg")
        active.getValue(root)(FileWatchEventHelper.CLOSE_WRITE, "second.jpg")
        assertEquals(listOf("photos" to "first.jpg", "photos" to "second.jpg"), events)
        assertTrue(("photos" to "") in invalidated)
    }
}
