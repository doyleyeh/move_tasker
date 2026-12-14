package com.example.movetasker.util

import com.example.movetasker.data.entity.ConflictPolicy
import com.example.movetasker.data.entity.CopiedRecordEntity
import com.example.movetasker.data.entity.FileTypeFilter
import com.example.movetasker.data.entity.MoveDestination
import com.example.movetasker.data.entity.MoveLogEntity
import com.example.movetasker.data.entity.MoveStatus
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.entity.TransferMode
import com.example.movetasker.storage.LocalStorageEndpoint
import com.example.movetasker.storage.StorageEndpoint
import com.example.movetasker.storage.StorageItem
import com.example.movetasker.storage.WrittenFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RuleExecutorTest {
    @Test
    fun overwriteDetectsDifferentBytesWithSameSizeAndTimestamp() = runBlocking {
        val src = tempFolder.newFolder("overwrite-source")
        val dst = tempFolder.newFolder("overwrite-target")
        val file = src.resolve("photo.jpg").apply { writeText("ABC") }
        val timestamp = file.lastModified()
        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(store, { LocalStorageEndpoint(src) to LocalStorageEndpoint(dst) }, { true })
        val rule = RuleEntity(id = 1, name = "Backup", sourcePath = src.path, destinationPath = dst.path,
            transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.OVERWRITE)
        assertEquals(1, executor.executeRule(rule).transferred)
        file.writeText("DEF")
        assertTrue(file.setLastModified(timestamp))
        assertEquals(1, executor.executeRule(rule).transferred)
        assertEquals("DEF", dst.resolve("photo.jpg").readText())
        assertEquals(1, executor.executeRule(rule).skipped)
    }

    @Test
    fun copyWaitsForPartialPublishedDestinationWithoutCreatingDuplicates() = runBlocking {
        val src = tempFolder.newFolder("source")
        val file = src.resolve("file.txt").apply { writeText("twelve bytes") }
        val backing = InMemorySafEndpoint("Provider", "saf://provider/remote")
        var partial = true
        val dest = object : StorageEndpoint by backing {
            override fun findChild(relativeDir: String, displayName: String): StorageItem? =
                backing.findChild(relativeDir, displayName)?.copy(isPartial = partial, size = -1L)
            override fun findUniqueChild(relativeDir: String, displayName: String): StorageItem? =
                findChild(relativeDir, displayName)
            override fun statFile(item: StorageItem): StorageItem? = findChild("", item.name)
            override fun openInputStream(item: StorageItem): InputStream {
                val bytes = backing.openInputStream(item).use { it.readBytes() }
                return ByteArrayInputStream(if (partial) bytes.copyOf(4) else bytes)
            }
        }
        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(store, { LocalStorageEndpoint(src) to dest }, { true })
        val rule = RuleEntity(id = 1, name = "Cloud copy", sourcePath = src.path, destinationPath = "Provider",
            transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.RENAME)
        repeat(2) {
            val result = executor.executeRule(rule)
            assertEquals(0, result.transferred)
            assertEquals(0, result.failed)
            assertEquals(1, result.waitingForDestination)
            assertTrue(store.logs.isEmpty())
            assertEquals(listOf("file.txt"), backing.listChildren("").map { it.name })
        }
        partial = false
        assertEquals(1, executor.executeRule(rule).transferred)
        assertEquals(1, executor.executeRule(rule).skipped)
        assertEquals(listOf("file.txt"), backing.listChildren("").map { it.name })
        assertEquals(MoveStatus.SUCCESS, store.logs.single().status)
        assertEquals("twelve bytes", file.readText())
    }

    @Test
    fun completedPendingUploadStillCopiesChangesMadeWhileWaiting() = runBlocking {
        val src = tempFolder.newFolder("source")
        val file = src.resolve("file.txt").apply { writeText("one") }
        val stamp = file.lastModified()
        val backing = InMemorySafEndpoint("Provider", "saf://provider/remote")
        var partial = true
        val dest = object : StorageEndpoint by backing {
            override fun findChild(relativeDir: String, displayName: String): StorageItem? =
                backing.findChild(relativeDir, displayName)?.copy(isPartial = partial)
            override fun findUniqueChild(relativeDir: String, displayName: String): StorageItem? =
                findChild(relativeDir, displayName)
            override fun statFile(item: StorageItem): StorageItem? = findChild("", item.name)
        }
        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(store, { LocalStorageEndpoint(src) to dest }, { true })
        val rule = RuleEntity(id = 1, name = "Copy versions", sourcePath = src.path,
            destinationPath = "Provider", transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.RENAME)
        assertEquals(1, executor.executeRule(rule).waitingForDestination)
        file.writeText("two")
        assertTrue(file.setLastModified(stamp))
        assertEquals(1, executor.executeRule(rule).waitingForDestination)
        partial = false
        assertEquals(1, executor.executeRule(rule).transferred)
        assertEquals(1, executor.executeRule(rule).skipped)
        val contents = backing.listChildren("").associate { item ->
            item.name to backing.openInputStream(item).bufferedReader().use { it.readText() }
        }
        assertEquals(mapOf("file.txt" to "one", "file (1).txt" to "two"), contents)
        partial = true
        // A new pending publication can complete even if the writer removes the local original.
        val secondSrc = tempFolder.newFolder("second-pending").apply { resolve("new.txt").writeText("original") }
        val second = rule.copy(id = 2, sourcePath = secondSrc.path)
        val otherExecutor = RuleExecutor(store, { LocalStorageEndpoint(secondSrc) to dest }, { true })
        assertEquals(1, otherExecutor.executeRule(second).waitingForDestination)
        assertTrue(secondSrc.resolve("new.txt").delete())
        partial = false
        assertEquals(1, otherExecutor.executeRule(second).transferred)
        assertEquals(0, otherExecutor.executeRule(second).transferred)
    }

    @Test
    fun legacyMetadataCannotConfirmADifferentPreviouslyPartialCopy() = runBlocking {
        val src = tempFolder.newFolder("legacy-source")
        val file = src.resolve("file.txt").apply { writeText("new") }
        val backing = InMemorySafEndpoint("Provider", "saf://provider/legacy")
        val bytes = "old".toByteArray()
        backing.writeFile("", file.name, "text/plain", bytes.inputStream(), bytes.size.toLong())
        var partial = true
        val dest = object : StorageEndpoint by backing {
            override fun findChild(relativeDir: String, displayName: String): StorageItem? =
                backing.findChild(relativeDir, displayName)?.copy(isPartial = partial)
            override fun findUniqueChild(relativeDir: String, displayName: String): StorageItem? =
                findChild(relativeDir, displayName)
            override fun statFile(item: StorageItem): StorageItem? = findChild("", item.name)
        }
        val store = FakeRuleExecutionStore()
        val rule = RuleEntity(id = 1, name = "Legacy", sourcePath = src.path, destinationPath = "Provider",
            transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.OVERWRITE)
        store.recordCopied(rule.id, file.name, file.length(), file.lastModified(), 1L, file.name, TransferMode.COPY)
        val executor = RuleExecutor(store, { LocalStorageEndpoint(src) to dest }, { true })
        assertEquals(1, executor.executeRule(rule).waitingForDestination)
        partial = false
        assertEquals(1, executor.executeRule(rule).failed)
        assertEquals("old", backing.openInputStream(backing.findChild("", file.name)!!).bufferedReader().use { it.readText() })
        assertTrue(file.delete())
        assertEquals(1, executor.executeRule(rule).failed)
        assertTrue(store.logs.none { it.status == MoveStatus.SUCCESS })
    }


    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun observedMoveLooksUpOnlyCompletedLocalFilesAndPreservesOpenSiblings() = runBlocking {
        val sourceDir = tempFolder.newFolder("observed")
        val destDir = tempFolder.newFolder("received")
        val album = sourceDir.resolve("album").apply { mkdir() }
        album.resolve("ready.jpg").writeText("ready")
        val unfinished = album.resolve("unfinished.jpg")
        val lookups = mutableListOf<String>()
        val source = object : LocalStorageEndpoint(sourceDir) {
            override fun findChild(relativeDir: String, displayName: String): StorageItem? {
                lookups += "$relativeDir/$displayName"
                return super.findChild(relativeDir, displayName)
            }
            override fun listChildren(relativeDir: String): List<StorageItem> =
                error("An observed file must not enumerate the source")
        }
        val rule = RuleEntity(
            id = 1, name = "Watched image", sourcePath = sourceDir.path, destinationPath = destDir.path,
            fileTypeFilter = FileTypeFilter.IMAGE, includeSubfolders = true
        )
        val executor = RuleExecutor(FakeRuleExecutionStore(), { source to LocalStorageEndpoint(destDir) }, { true })
        unfinished.outputStream().use { writer ->
            writer.write(1)
            val paths = setOf(
                "album/ready.jpg", "album/ignored.txt", "../outside.jpg", "/absolute.jpg",
                "album//ready.jpg", "album/./ready.jpg", "folder\\name.jpg",
                "folder/".repeat(RuleExecutor.MAX_DEPTH + 1) + "deep.jpg"
            )
            val result = executor.executeObservedFiles(rule, source.canonicalIdentity, paths)
            assertEquals(1, result.transferred)
            assertEquals(0, result.failed)
            writer.write(2)
        }
        assertEquals(listOf("album/ready.jpg"), lookups)
        assertEquals("ready", destDir.resolve("album/ready.jpg").readText())
        assertFalse(album.resolve("ready.jpg").exists())
        assertArrayEquals(byteArrayOf(1, 2), unfinished.readBytes())
        assertFalse(destDir.resolve("album/unfinished.jpg").exists())
    }

    @Test
    fun separateMoveEventsPreserveCaseCollisionsAndOverwriteOnlyTheSameSource() = runBlocking {
        for (fast in listOf(true, false)) {
            val src = tempFolder.newFolder("sequential-source-$fast")
            val dst = tempFolder.newFolder("sequential-dest-$fast")
            val source = LocalStorageEndpoint(src)
            val store = FakeRuleExecutionStore()
            val destination = object : LocalStorageEndpoint(dst) {
                override fun isCaseInsensitive(relativeDir: String): Boolean = true
                override fun findChild(relativeDir: String, displayName: String): StorageItem? {
                    val name = dst.listFiles().orEmpty().firstOrNull { it.name.equals(displayName, true) }?.name
                    return name?.let { super.findChild(relativeDir, it) }
                }
                override fun tryFastLocalMove(sourceFile: File, relativeDir: String, targetName: String): WrittenFile? =
                    if (fast) super.tryFastLocalMove(sourceFile, relativeDir, targetName) else null
            }
            val rule = RuleEntity(id = 1, name = "Moves", sourcePath = src.path, destinationPath = dst.path,
                conflictPolicy = ConflictPolicy.OVERWRITE)
            suspend fun move(name: String, content: String, policy: ConflictPolicy = ConflictPolicy.OVERWRITE): RuleRunResult {
                src.resolve(name).writeText(content)
                src.resolve(name).setLastModified(1_700_000_000_000L)
                val executor = RuleExecutor(store, { source to destination }, { true })
                return executor.executeObservedFiles(rule.copy(conflictPolicy = policy), source.canonicalIdentity, setOf(name))
            }

            assertEquals(1, move("A.jpg", "first").transferred)
            assertEquals(1, move("a.jpg", "other").transferred)
            assertEquals("first", dst.resolve("A.jpg").readText())
            assertEquals("other", dst.resolve("a (1).jpg").readText())
            assertEquals(1, move("a.jpg", "third").transferred)
            assertEquals("third", dst.resolve("a (1).jpg").readText())
            assertEquals("first", dst.resolve("A.jpg").readText())
            assertEquals(2, dst.listFiles()!!.size)

            // A freshly recreated, byte-identical source is not a pending deletion.
            assertEquals(1, move("A.jpg", "first", ConflictPolicy.SKIP).skipped)
            assertTrue(src.resolve("A.jpg").exists())
            assertEquals(1, move("A.jpg", "first", ConflictPolicy.RENAME).transferred)
            assertEquals("first", dst.resolve("A (2).jpg").readText())
            assertFalse(src.resolve("A.jpg").exists())
        }
    }

    @Test
    fun replacementDuringDestinationLookupIsNotMovedByTheOlderEvent() = runBlocking {
        val src = tempFolder.newFolder("superseded-source")
        val dst = tempFolder.newFolder("superseded-dest")
        val original = src.resolve("ready.jpg").apply { writeText("old") }
        val source = LocalStorageEndpoint(src)
        var current = true
        val destination = object : LocalStorageEndpoint(dst) {
            override fun findChild(relativeDir: String, displayName: String): StorageItem? {
                if (current) {
                    check(original.delete())
                    original.writeText("new")
                    current = false
                }
                return super.findChild(relativeDir, displayName)
            }
        }
        val rule = RuleEntity(id = 1, name = "Watch", sourcePath = src.path, destinationPath = dst.path)
        val executor = RuleExecutor(FakeRuleExecutionStore(), { source to destination }, { true })
        val result = executor.executeObservedFiles(rule, source.canonicalIdentity, setOf("ready.jpg"),
            isPathCurrent = { current })
        assertEquals(1, result.skipped)
        assertEquals(0, result.transferred)
        assertEquals("new", original.readText())
        assertFalse(dst.resolve("ready.jpg").exists())
    }

    @Test
    fun observedFilesRespectRuleRootScopeAndRecheckEligibilityInsideLock() = runBlocking {
        val sourceDir = tempFolder.newFolder("watched")
        val destDir = tempFolder.newFolder("dest")
        sourceDir.resolve("sub").apply { mkdir() }.resolve("nested.jpg").writeText("nested")
        sourceDir.resolve("root.jpg").writeText("root")
        val source = LocalStorageEndpoint(sourceDir)
        val rule = RuleEntity(id = 1, name = "Flat", sourcePath = sourceDir.path, destinationPath = destDir.path)
        val executor = RuleExecutor(FakeRuleExecutionStore(), { source to LocalStorageEndpoint(destDir) }, { true })
        val path = setOf("root.jpg")
        assertEquals(0, executor.executeObservedFiles(rule, source.canonicalIdentity, setOf("sub/nested.jpg", "sub")).transferred)
        assertEquals(0, executor.executeObservedFiles(rule, "old-root", path).transferred)
        assertEquals(0, executor.executeObservedFiles(rule.copy(enabled = false), source.canonicalIdentity, path).transferred)

        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holding = async {
            executor.executeObservedFiles(rule, source.canonicalIdentity, path) {
                entered.complete(Unit)
                release.await()
                false
            }
        }
        entered.await()
        var enabled = true
        val queued = async(start = CoroutineStart.UNDISPATCHED) {
            executor.executeObservedFiles(rule, source.canonicalIdentity, path) { enabled }
        }
        enabled = false
        release.complete(Unit)
        assertEquals(0, holding.await().transferred)
        assertEquals(0, queued.await().transferred)
        assertTrue(sourceDir.resolve("root.jpg").exists())
        assertTrue(sourceDir.resolve("sub/nested.jpg").exists())
        assertTrue(destDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun moveAndCopyRespectIncludeSubfoldersAndPreserveRelativePaths() = runBlocking {
        // 1. includeSubfolders = false ignores nested files in MOVE mode
        val srcFlat = tempFolder.newFolder("src_flat")
        val dstFlat = tempFolder.newFolder("dst_flat")
        srcFlat.resolve("top.jpg").writeBytes("top-bytes".toByteArray())
        srcFlat.resolve("sub").apply { mkdirs() }.resolve("nested.jpg").writeBytes("nested-bytes".toByteArray())

        val store = FakeRuleExecutionStore()
        val flatRule = RuleEntity(
            id = 1L,
            name = "Flat Move",
            sourcePath = srcFlat.absolutePath,
            destinationPath = dstFlat.absolutePath,
            fileTypeFilter = FileTypeFilter.IMAGE,
            transferMode = TransferMode.MOVE,
            includeSubfolders = false,
            conflictPolicy = ConflictPolicy.RENAME
        )
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { LocalStorageEndpoint(File(it.sourcePath)) to LocalStorageEndpoint(File(it.destinationPath)) },
            isWifiConnected = { true }
        )

        val flatResult = executor.executeRule(flatRule)
        assertEquals(1, flatResult.transferred)
        assertEquals(0, flatResult.skipped)
        assertEquals(0, flatResult.failed)
        assertNull(flatResult.error)
        assertFalse(srcFlat.resolve("top.jpg").exists())
        assertTrue(dstFlat.resolve("top.jpg").exists())
        assertTrue(srcFlat.resolve("sub/nested.jpg").exists())
        assertFalse(dstFlat.resolve("sub/nested.jpg").exists())

        // 2. includeSubfolders = true preserves relative paths in MOVE mode (deletes source)
        val srcRecMove = tempFolder.newFolder("src_rec_move")
        val dstRecMove = tempFolder.newFolder("dst_rec_move")
        srcRecMove.resolve("a/b").apply { mkdirs() }.resolve("nested.jpg").writeBytes("deep-move".toByteArray())

        val recMoveRule = RuleEntity(
            id = 2L,
            name = "Recursive Move",
            sourcePath = srcRecMove.absolutePath,
            destinationPath = dstRecMove.absolutePath,
            fileTypeFilter = FileTypeFilter.IMAGE,
            transferMode = TransferMode.MOVE,
            includeSubfolders = true,
            conflictPolicy = ConflictPolicy.RENAME
        )

        val recMoveResult = executor.executeRule(recMoveRule)
        assertEquals(1, recMoveResult.transferred)
        assertEquals(0, recMoveResult.failed)
        assertFalse(srcRecMove.resolve("a/b/nested.jpg").exists())
        assertArrayEquals("deep-move".toByteArray(), dstRecMove.resolve("a/b/nested.jpg").readBytes())
        assertEquals(TransferMode.MOVE, store.logs.last().transferMode)
        assertEquals(MoveStatus.SUCCESS, store.logs.last().status)

        // 3. includeSubfolders = true preserves relative paths in COPY mode (retains source)
        val srcRecCopy = tempFolder.newFolder("src_rec_copy")
        val dstRecCopy = tempFolder.newFolder("dst_rec_copy")
        srcRecCopy.resolve("a/b").apply { mkdirs() }.resolve("nested.jpg").writeBytes("deep-copy".toByteArray())

        val recCopyRule = RuleEntity(
            id = 3L,
            name = "Recursive Copy",
            sourcePath = srcRecCopy.absolutePath,
            destinationPath = dstRecCopy.absolutePath,
            fileTypeFilter = FileTypeFilter.IMAGE,
            transferMode = TransferMode.COPY,
            includeSubfolders = true,
            conflictPolicy = ConflictPolicy.RENAME
        )

        val recCopyResult = executor.executeRule(recCopyRule)
        assertEquals(1, recCopyResult.transferred)
        assertEquals(0, recCopyResult.failed)
        assertTrue(srcRecCopy.resolve("a/b/nested.jpg").exists())
        assertArrayEquals("deep-copy".toByteArray(), dstRecCopy.resolve("a/b/nested.jpg").readBytes())
        assertEquals(TransferMode.COPY, store.logs.last().transferMode)
        assertEquals(MoveStatus.SUCCESS, store.logs.last().status)
    }

    @Test
    fun conflictPoliciesSkipOverwriteAndRenameWorkDeterministically() = runBlocking {
        // SKIP: retains source even in MOVE mode and increments skipped
        val srcSkip = tempFolder.newFolder("src_skip")
        val dstSkip = tempFolder.newFolder("dst_skip")
        srcSkip.resolve("pic.jpg").writeBytes("new-pic".toByteArray())
        dstSkip.resolve("pic.jpg").writeBytes("old-pic".toByteArray())

        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { LocalStorageEndpoint(File(it.sourcePath)) to LocalStorageEndpoint(File(it.destinationPath)) },
            isWifiConnected = { true }
        )

        val skipRule = RuleEntity(
            id = 10L,
            name = "Skip",
            sourcePath = srcSkip.absolutePath,
            destinationPath = dstSkip.absolutePath,
            transferMode = TransferMode.MOVE,
            conflictPolicy = ConflictPolicy.SKIP
        )
        val skipResult = executor.executeRule(skipRule)
        assertEquals(0, skipResult.transferred)
        assertEquals(1, skipResult.skipped)
        assertEquals(0, skipResult.failed)
        assertTrue(srcSkip.resolve("pic.jpg").exists())
        assertArrayEquals("old-pic".toByteArray(), dstSkip.resolve("pic.jpg").readBytes())
        assertEquals(0, store.logs.size)

        // OVERWRITE: replaces destination content and deletes source in MOVE mode
        val srcOverwrite = tempFolder.newFolder("src_overwrite")
        val dstOverwrite = tempFolder.newFolder("dst_overwrite")
        srcOverwrite.resolve("pic.jpg").writeBytes("replacement-bytes".toByteArray())
        dstOverwrite.resolve("pic.jpg").writeBytes("old-bytes".toByteArray())

        val overwriteRule = RuleEntity(
            id = 11L,
            name = "Overwrite",
            sourcePath = srcOverwrite.absolutePath,
            destinationPath = dstOverwrite.absolutePath,
            transferMode = TransferMode.MOVE,
            conflictPolicy = ConflictPolicy.OVERWRITE
        )
        val overwriteResult = executor.executeRule(overwriteRule)
        assertEquals(1, overwriteResult.transferred)
        assertEquals(0, overwriteResult.skipped)
        assertEquals(0, overwriteResult.failed)
        assertFalse(srcOverwrite.resolve("pic.jpg").exists())
        assertArrayEquals("replacement-bytes".toByteArray(), dstOverwrite.resolve("pic.jpg").readBytes())

        // RENAME: writes pic (1).jpg keeping both
        val srcRename = tempFolder.newFolder("src_rename")
        val dstRename = tempFolder.newFolder("dst_rename")
        srcRename.resolve("pic.jpg").writeBytes("incoming-bytes".toByteArray())
        dstRename.resolve("pic.jpg").writeBytes("existing-bytes".toByteArray())

        val renameRule = RuleEntity(
            id = 12L,
            name = "Rename",
            sourcePath = srcRename.absolutePath,
            destinationPath = dstRename.absolutePath,
            transferMode = TransferMode.MOVE,
            conflictPolicy = ConflictPolicy.RENAME
        )
        val renameResult = executor.executeRule(renameRule)
        assertEquals(1, renameResult.transferred)
        assertEquals(0, renameResult.skipped)
        assertEquals(0, renameResult.failed)
        assertFalse(srcRename.resolve("pic.jpg").exists())
        assertArrayEquals("existing-bytes".toByteArray(), dstRename.resolve("pic.jpg").readBytes())
        assertArrayEquals("incoming-bytes".toByteArray(), dstRename.resolve("pic (1).jpg").readBytes())
    }

    @Test
    fun fileVsDirectoryCollisionNeverOverwritesDirectory() = runBlocking {
        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { LocalStorageEndpoint(File(it.sourcePath)) to LocalStorageEndpoint(File(it.destinationPath)) },
            isWifiConnected = { true }
        )

        // SKIP
        val srcSkip = tempFolder.newFolder("dircol_src_skip")
        val dstSkip = tempFolder.newFolder("dircol_dst_skip")
        srcSkip.resolve("notes").writeBytes("note-data".toByteArray())
        dstSkip.resolve("notes").mkdirs()

        val skipRes = executor.executeRule(
            RuleEntity(
                id = 20L,
                name = "DirCol Skip",
                sourcePath = srcSkip.absolutePath,
                destinationPath = dstSkip.absolutePath,
                transferMode = TransferMode.MOVE,
                conflictPolicy = ConflictPolicy.SKIP
            )
        )
        assertEquals(0, skipRes.transferred)
        assertEquals(1, skipRes.skipped)
        assertEquals(0, skipRes.failed)
        assertTrue(srcSkip.resolve("notes").exists())
        assertTrue(dstSkip.resolve("notes").isDirectory)

        // RENAME -> creates "notes (1)"
        val srcRename = tempFolder.newFolder("dircol_src_rename")
        val dstRename = tempFolder.newFolder("dircol_dst_rename")
        srcRename.resolve("notes").writeBytes("note-data".toByteArray())
        dstRename.resolve("notes").mkdirs()

        val renameRes = executor.executeRule(
            RuleEntity(
                id = 21L,
                name = "DirCol Rename",
                sourcePath = srcRename.absolutePath,
                destinationPath = dstRename.absolutePath,
                transferMode = TransferMode.MOVE,
                conflictPolicy = ConflictPolicy.RENAME
            )
        )
        assertEquals(1, renameRes.transferred)
        assertEquals(0, renameRes.failed)
        assertFalse(srcRename.resolve("notes").exists())
        assertTrue(dstRename.resolve("notes").isDirectory)
        assertArrayEquals("note-data".toByteArray(), dstRename.resolve("notes (1)").readBytes())

        // OVERWRITE -> fails with "Destination path is a directory" and preserves source + directory
        val srcOverwrite = tempFolder.newFolder("dircol_src_overwrite")
        val dstOverwrite = tempFolder.newFolder("dircol_dst_overwrite")
        srcOverwrite.resolve("notes").writeBytes("note-data".toByteArray())
        dstOverwrite.resolve("notes").apply { mkdirs() }.resolve("keep.txt").writeBytes("keep".toByteArray())

        val overwriteRes = executor.executeRule(
            RuleEntity(
                id = 22L,
                name = "DirCol Overwrite",
                sourcePath = srcOverwrite.absolutePath,
                destinationPath = dstOverwrite.absolutePath,
                transferMode = TransferMode.MOVE,
                conflictPolicy = ConflictPolicy.OVERWRITE
            )
        )
        assertEquals(0, overwriteRes.transferred)
        assertEquals(0, overwriteRes.skipped)
        assertEquals(1, overwriteRes.failed)
        assertTrue(srcOverwrite.resolve("notes").exists())
        assertTrue(dstOverwrite.resolve("notes").isDirectory)
        assertTrue(dstOverwrite.resolve("notes/keep.txt").exists())

        val failLog = store.logs.last()
        assertEquals(MoveStatus.FAILED, failLog.status)
        assertEquals("Destination path is a directory", failLog.errorMessage)
        assertEquals(TransferMode.MOVE, failLog.transferMode)
    }

    @Test
    fun localRulesSkipSymbolicLinksToFilesOutsideTheSelectedSource() = runBlocking {
        val src = tempFolder.newFolder("symbolic-source")
        val external = tempFolder.newFile("private.txt").apply { writeText("private") }
        val link = src.resolve("linked.txt")
        try {
            java.nio.file.Files.createSymbolicLink(link.toPath(), external.toPath())
        } catch (e: java.io.IOException) {
            org.junit.Assume.assumeNoException(e)
        } catch (e: UnsupportedOperationException) {
            org.junit.Assume.assumeNoException(e)
        }
        src.resolve("selected.txt").writeText("selected")
        for (mode in listOf(TransferMode.COPY, TransferMode.MOVE)) {
            val dst = tempFolder.newFolder("symbolic-dest-$mode")
            val executor = RuleExecutor(FakeRuleExecutionStore(), { LocalStorageEndpoint(src) to LocalStorageEndpoint(dst) }, { true })
            val rule = RuleEntity(id = 1, name = "Selected files", sourcePath = src.path,
                destinationPath = dst.path, transferMode = mode)

            assertEquals(1, executor.executeRule(rule).transferred)
            assertEquals(listOf("selected.txt"), dst.list()?.toList())
            assertTrue(java.nio.file.Files.isSymbolicLink(link.toPath()))
            assertEquals("private", external.readText())
        }
    }

    @Test
    fun unchangedCopyReappliesConflictPolicyWhenRecordedBackupIsMissingOrTruncated() = runBlocking {
        val src = tempFolder.newFolder("recheck-source")
        val dst = tempFolder.newFolder("recheck-dest")
        val original = src.resolve("photo.jpg").apply { writeText("photo bytes") }
        val backup = dst.resolve(original.name)
        val executor = RuleExecutor(FakeRuleExecutionStore(), { LocalStorageEndpoint(src) to LocalStorageEndpoint(dst) }, { true })
        val rule = RuleEntity(id = 1, name = "Backup", sourcePath = src.path, destinationPath = dst.path,
            transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.SKIP)

        assertEquals(1, executor.executeRule(rule).transferred)
        assertTrue(backup.delete())
        assertEquals(1, executor.executeRule(rule).transferred)
        assertArrayEquals(original.readBytes(), backup.readBytes())
        backup.writeText("x")
        assertEquals(1, executor.executeRule(rule).skipped)
        assertEquals("x", backup.readText())
        val overwrite = rule.copy(conflictPolicy = ConflictPolicy.OVERWRITE)
        assertEquals(1, executor.executeRule(overwrite).transferred)
        assertArrayEquals(original.readBytes(), backup.readBytes())
        assertEquals(1, executor.executeRule(overwrite).skipped)
        assertTrue(backup.delete())
        assertTrue(backup.mkdir())
        assertEquals(1, executor.executeRule(overwrite).failed)
    }

    @Test
    fun copyModeDeduplicatesUnchangedFilesAndRecopiesModifiedFiles() = runBlocking {
        val src = tempFolder.newFolder("src_dedup")
        val dst = tempFolder.newFolder("dst_dedup")
        val srcFile = src.resolve("doc.txt").apply {
            writeBytes("version-1".toByteArray())
            setLastModified(1_700_000_000_000L)
        }

        val store = FakeRuleExecutionStore()
        var fakeClock = 10_000L
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { LocalStorageEndpoint(File(it.sourcePath)) to LocalStorageEndpoint(File(it.destinationPath)) },
            isWifiConnected = { true },
            nowMillis = { fakeClock }
        )

        val rule = RuleEntity(
            id = 30L,
            name = "Copy Backup",
            sourcePath = src.absolutePath,
            destinationPath = dst.absolutePath,
            transferMode = TransferMode.COPY,
            conflictPolicy = ConflictPolicy.OVERWRITE
        )

        // Run 1: copies & records (size, mtime)
        val run1 = executor.executeRule(rule)
        assertEquals(1, run1.transferred)
        assertEquals(0, run1.skipped)
        assertEquals(0, run1.failed)
        assertEquals(1, store.logs.size)
        assertEquals(TransferMode.COPY, store.logs[0].transferMode)
        assertArrayEquals("version-1".toByteArray(), dst.resolve("doc.txt").readBytes())

        // Run 2: unchanged file skips silently without adding a log row
        fakeClock = 20_000L
        val run2 = executor.executeRule(rule)
        assertEquals(0, run2.transferred)
        assertEquals(1, run2.skipped)
        assertEquals(0, run2.failed)
        assertEquals(1, store.logs.size)

        // Run 3: modified size triggers re-copy
        fakeClock = 30_000L
        srcFile.writeBytes("version-2-longer".toByteArray())
        srcFile.setLastModified(1_700_000_000_000L)
        val run3 = executor.executeRule(rule)
        assertEquals(1, run3.transferred)
        assertEquals(0, run3.skipped)
        assertEquals(0, run3.failed)
        assertEquals(2, store.logs.size)
        assertEquals(TransferMode.COPY, store.logs[1].transferMode)
        assertArrayEquals("version-2-longer".toByteArray(), dst.resolve("doc.txt").readBytes())

        // Run 4: modified mtime (same size) triggers re-copy
        fakeClock = 40_000L
        srcFile.writeBytes("version-3-longer".toByteArray())
        srcFile.setLastModified(1_700_000_005_000L)
        val run4 = executor.executeRule(rule)
        assertEquals(1, run4.transferred)
        assertEquals(0, run4.skipped)
        assertEquals(0, run4.failed)
        assertEquals(3, store.logs.size)
        assertArrayEquals("version-3-longer".toByteArray(), dst.resolve("doc.txt").readBytes())
    }

    @Test
    fun movePreservesSourceAndCleansPartialDestinationOnWriteOrCloseFailure() = runBlocking {
        val src = tempFolder.newFolder("src_fault")
        val payload = "critical-photo-payload-1234567890".toByteArray()
        val srcFile = src.resolve("important.jpg").apply { writeBytes(payload) }

        val store = FakeRuleExecutionStore()
        val safDest = InMemorySafEndpoint(
            displayLabel = "AndroidCrypt/Photos",
            canonicalIdentity = "saf://dev.yeh.rsaf/AndroidCrypt:Photos"
        )

        val rule = RuleEntity(
            id = 40L,
            name = "Move to Crypt",
            sourcePath = src.absolutePath,
            destinationPath = safDest.displayLabel,
            destinationUri = "content://dev.yeh.rsaf/tree/AndroidCrypt%3APhotos",
            transferMode = TransferMode.MOVE,
            conflictPolicy = ConflictPolicy.RENAME
        )

        val executor = RuleExecutor(
            store = store,
            endpointFactory = { LocalStorageEndpoint(src) to safDest },
            isWifiConnected = { true }
        )

        // 1. Mid-stream write failure
        safDest.failOnWriteAfterBytes = 8
        safDest.failOnClose = false

        val midWriteResult = executor.executeRule(rule)
        assertEquals(0, midWriteResult.transferred)
        assertEquals(1, midWriteResult.failed)
        assertTrue(srcFile.exists())
        assertArrayEquals(payload, srcFile.readBytes())
        assertNull(safDest.findChild("", "important.jpg"))
        assertTrue(safDest.listChildren("").isEmpty())
        assertEquals(1, store.logs.size)
        assertEquals(MoveStatus.FAILED, store.logs[0].status)
        assertEquals(TransferMode.MOVE, store.logs[0].transferMode)

        // 2. OutputStream.close() failure (simulating sync SAF upload error on close)
        safDest.failOnWriteAfterBytes = null
        safDest.failOnClose = true

        val closeFailResult = executor.executeRule(rule)
        assertEquals(0, closeFailResult.transferred)
        assertEquals(1, closeFailResult.failed)
        assertTrue(srcFile.exists())
        assertArrayEquals(payload, srcFile.readBytes())
        assertNull(safDest.findChild("", "important.jpg"))
        assertTrue(safDest.listChildren("").isEmpty())
        assertEquals(2, store.logs.size)
        assertEquals(MoveStatus.FAILED, store.logs[1].status)
        assertEquals(TransferMode.MOVE, store.logs[1].transferMode)
    }

    @Test
    fun rejectsOverlappingSourceAndDestinationAndDeduplicatesRepeatedRuleErrors() = runBlocking {
        // 1. Overlapping destination inside source with includeSubfolders = true
        val parentDir = tempFolder.newFolder("overlap_parent")
        val childDir = parentDir.resolve("nested_dest").apply { mkdirs() }
        parentDir.resolve("a.jpg").writeBytes("img".toByteArray())

        val store = FakeRuleExecutionStore()
        val localExecutor = RuleExecutor(
            store = store,
            endpointFactory = { LocalStorageEndpoint(File(it.sourcePath)) to LocalStorageEndpoint(File(it.destinationPath)) },
            isWifiConnected = { true }
        )
        val overlapRule = RuleEntity(
            id = 50L,
            name = "Overlap",
            sourcePath = parentDir.absolutePath,
            destinationPath = childDir.absolutePath,
            includeSubfolders = true,
            transferMode = TransferMode.COPY
        )

        val overlapRes1 = localExecutor.executeRule(overlapRule)
        assertNotNull(overlapRes1.error)
        assertEquals(0, overlapRes1.transferred)
        assertEquals(1, store.logs.count { it.ruleId == 50L })

        // Repeated run with same overlap error should NOT spam logs
        val overlapRes2 = localExecutor.executeRule(overlapRule)
        assertNotNull(overlapRes2.error)
        assertEquals(1, store.logs.count { it.ruleId == 50L })

        // 2. Repeated SecurityException (revoked SAF permission) deduplicates to ONE FAILED log row,
        //    and resumes logging after a subsequent SUCCESS
        val safSrc = InMemorySafEndpoint(
            displayLabel = "AndroidDrive/Inbox",
            canonicalIdentity = "saf://dev.yeh.rsaf/AndroidDrive:Inbox"
        )
        safSrc.putFile("report.pdf", "pdf-bytes".toByteArray(), lastModified = 1000L)
        val dstLocal = tempFolder.newFolder("dst_perm_recovery")

        val permRule = RuleEntity(
            id = 51L,
            name = "Revoked Perm",
            sourcePath = safSrc.displayLabel,
            sourceUri = "content://dev.yeh.rsaf/tree/AndroidDrive%3AInbox",
            destinationPath = dstLocal.absolutePath,
            transferMode = TransferMode.COPY
        )
        val safExecutor = RuleExecutor(
            store = store,
            endpointFactory = { safSrc to LocalStorageEndpoint(dstLocal) },
            isWifiConnected = { true }
        )

        safSrc.existsError = SecurityException("SAF tree permission revoked")
        val secRun1 = safExecutor.executeRule(permRule)
        val secRun2 = safExecutor.executeRule(permRule)
        val secRun3 = safExecutor.executeRule(permRule)
        assertNotNull(secRun1.error)
        assertNotNull(secRun2.error)
        assertNotNull(secRun3.error)
        assertEquals(1, store.logs.count { it.ruleId == 51L && it.status == MoveStatus.FAILED })

        // Restore permission -> file transfers and logs SUCCESS
        safSrc.existsError = null
        val okRun = safExecutor.executeRule(permRule)
        assertNull(okRun.error)
        assertEquals(1, okRun.transferred)
        assertEquals(2, store.logs.count { it.ruleId == 51L })
        assertEquals(MoveStatus.SUCCESS, store.logs.last { it.ruleId == 51L }.status)

        // Revoke permission again -> logs a new FAILED entry since latest log was SUCCESS
        safSrc.existsError = SecurityException("SAF tree permission revoked")
        val secRunAfterRecovery = safExecutor.executeRule(permRule)
        assertNotNull(secRunAfterRecovery.error)
        assertEquals(3, store.logs.count { it.ruleId == 51L })
        assertEquals(2, store.logs.count { it.ruleId == 51L && it.status == MoveStatus.FAILED })
    }

    @Test
    fun wifiOnlyDefersBackgroundRunWhenMeteredButManualRunExecutesImmediately() = runBlocking {
        val src = tempFolder.newFolder("src_wifi")
        src.resolve("clip.mp4").writeBytes("video-bytes".toByteArray())

        val safDest = InMemorySafEndpoint(
            displayLabel = "AndroidCrypt/Videos",
            canonicalIdentity = "saf://dev.yeh.rsaf/AndroidCrypt:Videos"
        )
        val store = FakeRuleExecutionStore()
        val endpointFactoryCalls = AtomicInteger(0)
        val executor = RuleExecutor(
            store = store,
            endpointFactory = {
                endpointFactoryCalls.incrementAndGet()
                LocalStorageEndpoint(src) to safDest
            },
            isWifiConnected = { false }
        )

        val rule = RuleEntity(
            id = 60L,
            name = "Cloud Video Backup",
            sourcePath = src.absolutePath,
            destinationPath = "",
            destinationUri = "content://dev.yeh.rsaf/tree/AndroidCrypt%3AVideos",
            transferMode = TransferMode.COPY,
            wifiOnly = true
        )

        // Background run respects wifiOnly -> defers BEFORE calling endpointFactory, with 0 transfers and 0 logs
        val bgResult = executor.executeRule(rule, respectWifiOnly = true)
        assertTrue(bgResult.deferredForWifi)
        assertEquals(0, endpointFactoryCalls.get())
        assertEquals(0, bgResult.transferred)
        assertEquals(0, bgResult.skipped)
        assertEquals(0, bgResult.failed)
        assertNull(bgResult.error)
        assertEquals(0, store.logs.size)
        assertNull(safDest.findChild("", "clip.mp4"))

        // Manual Run once ignores wifiOnly -> executes immediately
        val manualResult = executor.executeRule(rule, respectWifiOnly = false)
        assertFalse(manualResult.deferredForWifi)
        assertEquals(1, endpointFactoryCalls.get())
        assertEquals(1, manualResult.transferred)
        assertEquals(0, manualResult.failed)
        assertNull(manualResult.error)
        assertNotNull(safDest.findChild("", "clip.mp4"))
        assertEquals(1, store.logs.size)
        assertEquals(TransferMode.COPY, store.logs[0].transferMode)
    }

    @Test
    fun perRuleMutexPreventsConcurrentDoubleTransfer() = runBlocking {
        val src = tempFolder.newFolder("src_mutex")
        src.resolve("photo.jpg").writeBytes("photo-bytes".toByteArray())

        val writeStarted = CountDownLatch(1)
        val allowWriteFinish = CountDownLatch(1)
        val writeCount = AtomicInteger(0)

        val safDest = InMemorySafEndpoint(
            displayLabel = "AndroidCrypt/Mutex",
            canonicalIdentity = "saf://dev.yeh.rsaf/AndroidCrypt:Mutex"
        ).apply {
            onBeforeWrite = {
                writeCount.incrementAndGet()
                writeStarted.countDown()
                allowWriteFinish.await(5, TimeUnit.SECONDS)
            }
        }

        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { LocalStorageEndpoint(src) to safDest },
            isWifiConnected = { true }
        )

        val rule = RuleEntity(
            id = 70L,
            name = "Mutex Rule",
            sourcePath = src.absolutePath,
            destinationPath = safDest.displayLabel,
            destinationUri = "content://dev.yeh.rsaf/tree/AndroidCrypt%3AMutex",
            transferMode = TransferMode.MOVE,
            conflictPolicy = ConflictPolicy.RENAME
        )

        val firstRun = async(Dispatchers.IO) {
            executor.executeRule(rule, respectWifiOnly = false, skipIfLocked = false)
        }

        assertTrue("First run did not reach writeFile in time", writeStarted.await(5, TimeUnit.SECONDS))

        // Overlapping background call with skipIfLocked = true exits cleanly without touching files
        val secondResult = executor.executeRule(rule, respectWifiOnly = false, skipIfLocked = true)
        assertEquals(0, secondResult.transferred)
        assertEquals(0, secondResult.skipped)
        assertEquals(0, secondResult.failed)
        assertNull(secondResult.error)

        allowWriteFinish.countDown()
        val firstResult = firstRun.await()

        assertEquals(1, firstResult.transferred)
        assertEquals(0, firstResult.failed)
        assertEquals(1, writeCount.get())
        assertFalse(src.resolve("photo.jpg").exists())
        assertNotNull(safDest.findChild("", "photo.jpg"))
        assertNull(safDest.findChild("", "photo (1).jpg"))
        assertEquals(1, store.logs.size)
    }

    @Test
    fun rejectsUnsafeEntryNamesFromRemoteProviderCleanly() = runBlocking {
        val safSrc = InMemorySafEndpoint(
            displayLabel = "Remote/Source",
            canonicalIdentity = "saf://com.example.remote/src:root"
        )
        safSrc.putFile("good.jpg", "ok".toByteArray(), lastModified = 500L)
        safSrc.extraUnsafeChildren = mapOf(
            "" to listOf(
                StorageItem(
                    name = "../escape.jpg",
                    relativePath = "../escape.jpg",
                    isDirectory = false,
                    size = 4L,
                    lastModified = 500L,
                    mimeType = "image/jpeg",
                    nativeRef = "unsafe-1"
                ),
                StorageItem(
                    name = "..",
                    relativePath = "..",
                    isDirectory = true,
                    size = 0L,
                    lastModified = 500L,
                    mimeType = null,
                    nativeRef = "unsafe-2"
                )
            )
        )

        val dstParent = tempFolder.newFolder("safe_parent")
        val dst = dstParent.resolve("dest").apply { mkdirs() }
        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { safSrc to LocalStorageEndpoint(dst) },
            isWifiConnected = { true }
        )
        val rule = RuleEntity(
            id = 80L,
            name = "Unsafe Names",
            sourcePath = safSrc.displayLabel,
            sourceUri = "content://com.example.remote/tree/src%3Aroot",
            destinationPath = dst.absolutePath,
            transferMode = TransferMode.COPY,
            includeSubfolders = true
        )

        val result = executor.executeRule(rule)
        assertEquals(1, result.transferred)
        assertEquals(2, result.failed)
        assertTrue(dst.resolve("good.jpg").exists())
        assertFalse(dstParent.resolve("escape.jpg").exists())
    }

    @Test
    fun moveDeleteFailureLogsPartialMoveErrorAndIncrementsFailed() = runBlocking {
        // Case A: source.deleteFile returns false
        val safSrcFalse = InMemorySafEndpoint(
            displayLabel = "AndroidDrive/Outbox",
            canonicalIdentity = "saf://dev.yeh.rsaf/AndroidDrive:Outbox"
        ).apply {
            putFile("doc.pdf", "pdf-content".toByteArray(), lastModified = 1000L)
            failOnDelete = true
        }
        val dstA = tempFolder.newFolder("dst_del_false")
        val store = FakeRuleExecutionStore()
        val executorA = RuleExecutor(
            store = store,
            endpointFactory = { safSrcFalse to LocalStorageEndpoint(dstA) },
            isWifiConnected = { true }
        )
        val ruleA = RuleEntity(
            id = 90L,
            name = "Move Delete False",
            sourcePath = safSrcFalse.displayLabel,
            sourceUri = "content://dev.yeh.rsaf/tree/AndroidDrive%3AOutbox",
            destinationPath = dstA.absolutePath,
            transferMode = TransferMode.MOVE
        )

        val resA = executorA.executeRule(ruleA)
        assertEquals(0, resA.transferred)
        assertEquals(1, resA.failed)
        assertNull(resA.error)
        assertArrayEquals("pdf-content".toByteArray(), dstA.resolve("doc.pdf").readBytes())
        assertNotNull(safSrcFalse.findChild("", "doc.pdf"))
        val logA = store.logs.last { it.ruleId == 90L }
        assertEquals(MoveStatus.FAILED, logA.status)
        assertEquals(TransferMode.MOVE, logA.transferMode)
        assertEquals("Copied to destination, but failed to delete source", logA.errorMessage)

        // Case B: source.deleteFile throws IOException
        val safSrcThrow = InMemorySafEndpoint(
            displayLabel = "AndroidDrive/Outbox2",
            canonicalIdentity = "saf://dev.yeh.rsaf/AndroidDrive:Outbox2"
        ).apply {
            putFile("img.jpg", "jpg-content".toByteArray(), lastModified = 2000L)
            deleteError = IOException("Remote delete refused")
        }
        val dstB = tempFolder.newFolder("dst_del_throw")
        val executorB = RuleExecutor(
            store = store,
            endpointFactory = { safSrcThrow to LocalStorageEndpoint(dstB) },
            isWifiConnected = { true }
        )
        val ruleB = RuleEntity(
            id = 91L,
            name = "Move Delete IOException",
            sourcePath = safSrcThrow.displayLabel,
            sourceUri = "content://dev.yeh.rsaf/tree/AndroidDrive%3AOutbox2",
            destinationPath = dstB.absolutePath,
            transferMode = TransferMode.MOVE
        )

        val resB = executorB.executeRule(ruleB)
        assertEquals(0, resB.transferred)
        assertEquals(1, resB.failed)
        assertNull(resB.error)
        assertArrayEquals("jpg-content".toByteArray(), dstB.resolve("img.jpg").readBytes())
        assertNotNull(safSrcThrow.findChild("", "img.jpg"))
        val logB = store.logs.last { it.ruleId == 91L }
        assertEquals(MoveStatus.FAILED, logB.status)
        assertEquals(TransferMode.MOVE, logB.transferMode)
        assertTrue(logB.errorMessage.orEmpty().contains("Copied to destination, but failed to delete source"))
        assertTrue(logB.errorMessage.orEmpty().contains("Remote delete refused"))
    }

    @Test
    fun cancellationRethrowsWithoutLoggingFailedAndReleasesPerRuleMutex() = runBlocking {
        val src = tempFolder.newFolder("src_cancel")
        src.resolve("a.jpg").writeBytes("first".toByteArray())
        src.resolve("b.jpg").writeBytes("second".toByteArray())

        val firstWriteStarted = CountDownLatch(1)
        val allowFirstWriteFinish = CountDownLatch(1)
        val writeCounter = AtomicInteger(0)

        val safDest = InMemorySafEndpoint(
            displayLabel = "AndroidCrypt/Cancel",
            canonicalIdentity = "saf://dev.yeh.rsaf/AndroidCrypt:Cancel"
        ).apply {
            onBeforeWrite = {
                if (writeCounter.incrementAndGet() == 1) {
                    firstWriteStarted.countDown()
                    allowFirstWriteFinish.await(5, TimeUnit.SECONDS)
                }
            }
        }

        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { LocalStorageEndpoint(src) to safDest },
            isWifiConnected = { true }
        )
        val rule = RuleEntity(
            id = 92L,
            name = "Cancel Rule",
            sourcePath = src.absolutePath,
            destinationPath = safDest.displayLabel,
            destinationUri = "content://dev.yeh.rsaf/tree/AndroidCrypt%3ACancel",
            transferMode = TransferMode.MOVE
        )

        val deferred = async(Dispatchers.IO) {
            executor.executeRule(rule)
        }

        assertTrue("First write did not start in time", firstWriteStarted.await(5, TimeUnit.SECONDS))
        deferred.cancel()
        allowFirstWriteFinish.countDown()

        var caughtCancellation = false
        try {
            deferred.await()
        } catch (_: CancellationException) {
            caughtCancellation = true
        }
        assertTrue("Expected CancellationException to be rethrown", caughtCancellation)
        assertTrue(
            "Cancellation must not log FAILED entries",
            store.logs.none { it.status == MoveStatus.FAILED }
        )

        // Verify per-rule mutex was released cleanly so a subsequent skipIfLocked=true run proceeds
        val followUp = executor.executeRule(rule, skipIfLocked = true)
        assertEquals(1, followUp.transferred)
        assertEquals(0, followUp.failed)
        assertNull(followUp.error)
        assertNotNull(safDest.findChild("", "a.jpg"))
        assertNotNull(safDest.findChild("", "b.jpg"))
        assertFalse(src.resolve("a.jpg").exists())
        assertFalse(src.resolve("b.jpg").exists())
    }

    @Test
    fun localPermissionGuardBlocksLocalRulesWithDeduplicatedErrorWhileAllowingSafOnlyRules() = runBlocking {
        val store = FakeRuleExecutionStore()

        // 1. Local -> Local rule blocked when hasLocalStoragePermission = false (deduplicated FAILED log)
        val localSrc = tempFolder.newFolder("perm_local_src")
        val localDst = tempFolder.newFolder("perm_local_dst")
        localSrc.resolve("photo.jpg").writeBytes("img-bytes".toByteArray())

        val localExecutor = RuleExecutor(
            store = store,
            endpointFactory = { LocalStorageEndpoint(File(it.sourcePath)) to LocalStorageEndpoint(File(it.destinationPath)) },
            isWifiConnected = { true },
            hasLocalStoragePermission = { false }
        )
        val localRule = RuleEntity(
            id = 95L,
            name = "Local Guarded Rule",
            sourcePath = localSrc.absolutePath,
            destinationPath = localDst.absolutePath,
            transferMode = TransferMode.MOVE
        )

        val localRun1 = localExecutor.executeRule(localRule)
        assertEquals(0, localRun1.transferred)
        assertEquals(0, localRun1.skipped)
        assertEquals(0, localRun1.failed)
        assertEquals(RuleExecutor.ERROR_LOCAL_STORAGE_PERMISSION_REQUIRED, localRun1.error)
        assertTrue(localSrc.resolve("photo.jpg").exists())
        assertFalse(localDst.resolve("photo.jpg").exists())
        assertEquals(1, store.logs.count { it.ruleId == 95L && it.status == MoveStatus.FAILED })
        assertEquals(
            RuleExecutor.ERROR_LOCAL_STORAGE_PERMISSION_REQUIRED,
            store.logs.last { it.ruleId == 95L }.errorMessage
        )

        // Second run deduplicates the rule-level FAILED log
        val localRun2 = localExecutor.executeRule(localRule)
        assertEquals(RuleExecutor.ERROR_LOCAL_STORAGE_PERMISSION_REQUIRED, localRun2.error)
        assertEquals(1, store.logs.count { it.ruleId == 95L && it.status == MoveStatus.FAILED })

        // 2. Hybrid Local -> SAF rule is also blocked when hasLocalStoragePermission = false
        val hybridSafDst = InMemorySafEndpoint(
            displayLabel = "AndroidCrypt/Hybrid",
            canonicalIdentity = "saf://dev.yeh.rsaf/AndroidCrypt:Hybrid"
        )
        val hybridExecutor = RuleExecutor(
            store = store,
            endpointFactory = { LocalStorageEndpoint(localSrc) to hybridSafDst },
            isWifiConnected = { true },
            hasLocalStoragePermission = { false }
        )
        val hybridRule = RuleEntity(
            id = 96L,
            name = "Hybrid Local To SAF",
            sourcePath = localSrc.absolutePath,
            destinationPath = hybridSafDst.displayLabel,
            destinationUri = "content://dev.yeh.rsaf/tree/AndroidCrypt%3AHybrid",
            transferMode = TransferMode.COPY
        )

        val hybridRun = hybridExecutor.executeRule(hybridRule)
        assertEquals(0, hybridRun.transferred)
        assertEquals(RuleExecutor.ERROR_LOCAL_STORAGE_PERMISSION_REQUIRED, hybridRun.error)
        assertNull(hybridSafDst.findChild("", "photo.jpg"))
        assertEquals(1, store.logs.count { it.ruleId == 96L && it.status == MoveStatus.FAILED })

        // 3. SAF-only rule executes normally even when hasLocalStoragePermission = false
        val safSrc = InMemorySafEndpoint(
            displayLabel = "AndroidDrive/Inbox",
            canonicalIdentity = "saf://dev.yeh.rsaf/AndroidDrive:Inbox"
        ).apply {
            putFile("doc.pdf", "saf-pdf-bytes".toByteArray(), lastModified = 1234L)
        }
        val safDst = InMemorySafEndpoint(
            displayLabel = "AndroidCrypt/Archive",
            canonicalIdentity = "saf://dev.yeh.rsaf/AndroidCrypt:Archive"
        )
        val safOnlyExecutor = RuleExecutor(
            store = store,
            endpointFactory = { safSrc to safDst },
            isWifiConnected = { true },
            hasLocalStoragePermission = { false }
        )
        val safOnlyRule = RuleEntity(
            id = 97L,
            name = "SAF Only Rule",
            sourcePath = safSrc.displayLabel,
            sourceUri = "content://dev.yeh.rsaf/tree/AndroidDrive%3AInbox",
            destinationPath = safDst.displayLabel,
            destinationUri = "content://dev.yeh.rsaf/tree/AndroidCrypt%3AArchive",
            transferMode = TransferMode.COPY
        )

        val safOnlyRun = safOnlyExecutor.executeRule(safOnlyRule)
        assertNull(safOnlyRun.error)
        assertEquals(1, safOnlyRun.transferred)
        assertEquals(0, safOnlyRun.skipped)
        assertEquals(0, safOnlyRun.failed)
        assertNotNull(safDst.findChild("", "doc.pdf"))
        assertEquals(1, store.logs.count { it.ruleId == 97L && it.status == MoveStatus.SUCCESS })
    }

    @Test
    fun rejectsRecursiveMoveFromSubfolderIntoAncestorAndPreservesBothFiles() = runBlocking {
        val parentDir = tempFolder.newFolder("rev_overlap_A")
        val subDir = parentDir.resolve("sub").apply { mkdirs() }
        val parentFile = parentDir.resolve("x.txt").apply { writeBytes("parent-version".toByteArray()) }
        val subFile = subDir.resolve("x.txt").apply { writeBytes("sub-version".toByteArray()) }

        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { LocalStorageEndpoint(File(it.sourcePath)) to LocalStorageEndpoint(File(it.destinationPath)) },
            isWifiConnected = { true }
        )
        val rule = RuleEntity(
            id = 98L,
            name = "Reverse Overlap",
            sourcePath = subDir.absolutePath,
            destinationPath = parentDir.absolutePath,
            fileTypeFilter = FileTypeFilter.ALL,
            transferMode = TransferMode.MOVE,
            includeSubfolders = true,
            conflictPolicy = ConflictPolicy.OVERWRITE
        )

        val result = executor.executeRule(rule)
        assertNotNull(result.error)
        assertEquals(0, result.transferred)
        assertEquals(0, result.failed)
        assertArrayEquals("parent-version".toByteArray(), parentFile.readBytes())
        assertArrayEquals("sub-version".toByteArray(), subFile.readBytes())
    }

    @Test
    fun movePreservesSourceWhenSourceChangesDuringCrossStorageTransfer() = runBlocking {
        val src = tempFolder.newFolder("src_concurrent_mod")
        val sizeChangedFile = src.resolve("changing_size.txt").apply {
            writeBytes("old-v1".toByteArray())
            setLastModified(1_700_000_000_000L)
        }
        val mtimeChangedFile = src.resolve("changing_mtime.txt").apply {
            writeBytes("aaaa".toByteArray())
            setLastModified(1_700_000_000_000L)
        }

        val safDest = InMemorySafEndpoint(
            displayLabel = "AndroidCrypt/Concurrent",
            canonicalIdentity = "saf://dev.yeh.rsaf/AndroidCrypt:Concurrent"
        ).apply {
            onAfterWrite = { writtenName ->
                if (writtenName == "changing_size.txt") {
                    sizeChangedFile.writeBytes("new-v2-longer-content".toByteArray())
                    sizeChangedFile.setLastModified(1_700_000_000_000L)
                } else if (writtenName == "changing_mtime.txt") {
                    mtimeChangedFile.writeBytes("bbbb".toByteArray())
                    mtimeChangedFile.setLastModified(1_700_000_010_000L)
                }
            }
        }

        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { LocalStorageEndpoint(src) to safDest },
            isWifiConnected = { true }
        )
        val rule = RuleEntity(
            id = 99L,
            name = "Concurrent Move Guard",
            sourcePath = src.absolutePath,
            destinationPath = safDest.displayLabel,
            destinationUri = "content://dev.yeh.rsaf/tree/AndroidCrypt%3AConcurrent",
            fileTypeFilter = FileTypeFilter.ALL,
            transferMode = TransferMode.MOVE,
            conflictPolicy = ConflictPolicy.OVERWRITE
        )

        val result = executor.executeRule(rule)
        assertNull(result.error)
        assertEquals(0, result.transferred)
        assertEquals(2, result.failed)

        // Both updated source files must be preserved intact
        assertTrue(sizeChangedFile.exists())
        assertArrayEquals("new-v2-longer-content".toByteArray(), sizeChangedFile.readBytes())
        assertTrue(mtimeChangedFile.exists())
        assertArrayEquals("bbbb".toByteArray(), mtimeChangedFile.readBytes())

        val ruleLogs = store.logs.filter { it.ruleId == 99L }
        assertEquals(2, ruleLogs.size)
        assertTrue(ruleLogs.all { it.status == MoveStatus.FAILED })
        assertTrue(ruleLogs.all { it.errorMessage.orEmpty().contains("Source file changed during transfer") })
    }

    @Test
    fun movePreservesSourceWhenSourceChangesWithSameSizeAndSameMtime() = runBlocking {
        val fixedMtime = 1_700_000_000_000L
        val src = tempFolder.newFolder("src_same_len_mtime")
        val srcFile = src.resolve("doc.txt").apply {
            writeBytes("old1".toByteArray())
            setLastModified(fixedMtime)
        }

        val safDest = InMemorySafEndpoint(
            displayLabel = "AndroidCrypt/SameLenMtime",
            canonicalIdentity = "saf://dev.yeh.rsaf/AndroidCrypt:SameLenMtime"
        ).apply {
            onAfterWrite = { writtenName ->
                if (writtenName == "doc.txt") {
                    // Overwrite with exact same length (4 bytes) and exact same lastModified timestamp
                    srcFile.writeBytes("new2".toByteArray())
                    srcFile.setLastModified(fixedMtime)
                }
            }
        }

        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { LocalStorageEndpoint(src) to safDest },
            isWifiConnected = { true }
        )
        val rule = RuleEntity(
            id = 101L,
            name = "Same Size Mtime Guard",
            sourcePath = src.absolutePath,
            destinationPath = safDest.displayLabel,
            destinationUri = "content://dev.yeh.rsaf/tree/AndroidCrypt%3ASameLenMtime",
            fileTypeFilter = FileTypeFilter.ALL,
            transferMode = TransferMode.MOVE,
            conflictPolicy = ConflictPolicy.OVERWRITE
        )

        val result = executor.executeRule(rule)
        assertNull(result.error)
        assertEquals(0, result.transferred)
        assertEquals(1, result.failed)

        // Source must retain new2 and not be deleted
        assertTrue(srcFile.exists())
        assertArrayEquals("new2".toByteArray(), srcFile.readBytes())
        // Destination keeps the earlier copied old1
        val destItem = safDest.findChild("", "doc.txt")
        assertNotNull(destItem)
        assertArrayEquals("old1".toByteArray(), safDest.openInputStream(destItem!!).use { it.readBytes() })

        val failLog = store.logs.last { it.ruleId == 101L }
        assertEquals(MoveStatus.FAILED, failLog.status)
        assertTrue(failLog.errorMessage.orEmpty().contains("Source file changed during transfer"))
    }

    @Test
    fun moveDoesNotDeleteNewFileCreatedAtOriginalPathAfterVerification() = runBlocking {
        val src = tempFolder.newFolder("src_after_verify_race")
        val srcFile = src.resolve("doc.txt").apply {
            writeBytes("old1".toByteArray())
            setLastModified(1_700_000_000_000L)
        }
        val safDest = InMemorySafEndpoint(
            displayLabel = "AndroidCrypt/AfterVerify",
            canonicalIdentity = "saf://dev.yeh.rsaf/AndroidCrypt:AfterVerify"
        )
        val openCount = AtomicInteger(0)
        val delegate = LocalStorageEndpoint(src)
        val raceInjectingSource = object : StorageEndpoint by delegate {
            override fun openInputStream(item: StorageItem): InputStream {
                val stream = delegate.openInputStream(item)
                val callNum = openCount.incrementAndGet()
                if (callNum == 2) {
                    // Wrap verification read so that right when verification finishes (before delete),
                    // another process creates a brand-new file at the original path src/doc.txt.
                    return object : InputStream() {
                        override fun read(): Int = stream.read()
                        override fun read(b: ByteArray, off: Int, len: Int): Int = stream.read(b, off, len)
                        override fun close() {
                            stream.close()
                            srcFile.writeBytes("brand-new-after-verify".toByteArray())
                        }
                    }
                }
                return stream
            }
        }

        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { raceInjectingSource to safDest },
            isWifiConnected = { true }
        )
        val rule = RuleEntity(
            id = 102L,
            name = "Post-Verify New File Guard",
            sourcePath = src.absolutePath,
            destinationPath = safDest.displayLabel,
            destinationUri = "content://dev.yeh.rsaf/tree/AndroidCrypt%3AAfterVerify",
            fileTypeFilter = FileTypeFilter.ALL,
            transferMode = TransferMode.MOVE,
            conflictPolicy = ConflictPolicy.OVERWRITE
        )

        val result = executor.executeRule(rule)
        assertNull(result.error)
        assertEquals(1, result.transferred)
        assertEquals(0, result.failed)

        // Destination received old1; brand-new file created at original path after verify MUST survive!
        val destItem = safDest.findChild("", "doc.txt")
        assertNotNull(destItem)
        assertArrayEquals("old1".toByteArray(), safDest.openInputStream(destItem!!).use { it.readBytes() })
        assertTrue("New file created at original path after verification must not be deleted", srcFile.exists())
        assertArrayEquals("brand-new-after-verify".toByteArray(), srcFile.readBytes())
        // Staged quarantine file was cleanly deleted
        assertEquals(listOf("doc.txt"), src.list()?.toList().orEmpty())
    }

    @Test
    fun movePreservesBothModifiedAndNewlyCreatedSourceFilesWhenRestoreCannotOverwrite() = runBlocking {
        val fixedMtime = 1_700_000_000_000L
        val src = tempFolder.newFolder("src_restore_collision")
        val srcFile = src.resolve("doc.txt").apply {
            writeBytes("old1".toByteArray())
            setLastModified(fixedMtime)
        }
        val safDest = InMemorySafEndpoint(
            displayLabel = "AndroidCrypt/RestoreCollision",
            canonicalIdentity = "saf://dev.yeh.rsaf/AndroidCrypt:RestoreCollision"
        ).apply {
            onAfterWrite = {
                // First concurrent edit before quarantine (same length + same mtime)
                srcFile.writeBytes("mod2".toByteArray())
                srcFile.setLastModified(fixedMtime)
            }
        }
        val delegate = LocalStorageEndpoint(src)
        val racingSource = object : StorageEndpoint by delegate {
            override fun stageForSafeDelete(item: StorageItem, stagedName: String): com.example.movetasker.storage.DeleteStageResult {
                val res = delegate.stageForSafeDelete(item, stagedName)
                // Second concurrent app creates a brand-new file at original path while mod2 is staged
                srcFile.writeBytes("newest3".toByteArray())
                return res
            }
        }

        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { racingSource to safDest },
            isWifiConnected = { true }
        )
        val rule = RuleEntity(
            id = 103L,
            name = "Restore Collision Guard",
            sourcePath = src.absolutePath,
            destinationPath = safDest.displayLabel,
            destinationUri = "content://dev.yeh.rsaf/tree/AndroidCrypt%3ARestoreCollision",
            fileTypeFilter = FileTypeFilter.ALL,
            transferMode = TransferMode.MOVE,
            conflictPolicy = ConflictPolicy.OVERWRITE
        )

        val result = executor.executeRule(rule)
        assertEquals(0, result.transferred)
        assertEquals(1, result.failed)

        // Newest file at original path is untouched
        assertArrayEquals("newest3".toByteArray(), srcFile.readBytes())
        // Modified file mod2 is preserved in its staged file and reported in error message
        val stagedFiles = src.list()?.filter { it.startsWith(com.example.movetasker.storage.DELETE_STAGING_PREFIX) }.orEmpty()
        assertEquals(1, stagedFiles.size)
        assertArrayEquals("mod2".toByteArray(), src.resolve(stagedFiles.single()).readBytes())
        val failLog = store.logs.last { it.ruleId == 103L }
        assertTrue(failLog.errorMessage.orEmpty().contains(stagedFiles.single()))
    }

    @Test
    fun copyModeRecopiesSameLengthUpdatesAndRevertsWhenLastModifiedIsMissing() = runBlocking {
        val safSrc = InMemorySafEndpoint(
            displayLabel = "Remote/NoMtime",
            canonicalIdentity = "saf://com.example.nomtime/root"
        ).apply {
            putFile("doc.txt", "old1".toByteArray(), lastModified = 0L)
        }
        val dst = tempFolder.newFolder("dst_copy_nomtime")
        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { safSrc to LocalStorageEndpoint(dst) },
            isWifiConnected = { true }
        )
        val rule = RuleEntity(
            id = 104L,
            name = "Copy Without Mtime",
            sourcePath = safSrc.displayLabel,
            sourceUri = "content://com.example.nomtime/tree/root",
            destinationPath = dst.absolutePath,
            fileTypeFilter = FileTypeFilter.ALL,
            transferMode = TransferMode.COPY,
            conflictPolicy = ConflictPolicy.OVERWRITE
        )

        // Run 1: copies old1
        val run1 = executor.executeRule(rule)
        assertEquals(1, run1.transferred)
        assertArrayEquals("old1".toByteArray(), dst.resolve("doc.txt").readBytes())

        // Run 2: unchanged content with missing mtime -> skips
        val run2 = executor.executeRule(rule)
        assertEquals(0, run2.transferred)
        assertEquals(1, run2.skipped)

        // Run 3: updated to same-length new2 with missing mtime -> MUST re-copy
        safSrc.putFile("doc.txt", "new2".toByteArray(), lastModified = 0L)
        val run3 = executor.executeRule(rule)
        assertEquals(1, run3.transferred)
        assertEquals(0, run3.skipped)
        assertArrayEquals("new2".toByteArray(), dst.resolve("doc.txt").readBytes())

        // Run 4: reverted back to old1 with missing mtime -> MUST re-copy
        safSrc.putFile("doc.txt", "old1".toByteArray(), lastModified = 0L)
        val run4 = executor.executeRule(rule)
        assertEquals(1, run4.transferred)
        assertEquals(0, run4.skipped)
        assertArrayEquals("old1".toByteArray(), dst.resolve("doc.txt").readBytes())
    }

    @Test
    fun moveKeepsSafSourceWhenProviderDoesNotSupportStagedRename() = runBlocking {
        val safSrc = InMemorySafEndpoint(
            displayLabel = "Remote/NoRename",
            canonicalIdentity = "saf://com.example.norename/root"
        ).apply {
            putFile("doc.txt", "old1".toByteArray(), lastModified = 1_700_000_000_000L)
            supportsStageRename = false
        }
        val dst = tempFolder.newFolder("dst_saf_norename")
        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { safSrc to LocalStorageEndpoint(dst) },
            isWifiConnected = { true }
        )
        val rule = RuleEntity(
            id = 105L,
            name = "SAF No Rename Move",
            sourcePath = safSrc.displayLabel,
            sourceUri = "content://com.example.norename/tree/root",
            destinationPath = dst.absolutePath,
            fileTypeFilter = FileTypeFilter.ALL,
            transferMode = TransferMode.MOVE,
            conflictPolicy = ConflictPolicy.OVERWRITE
        )

        val result = executor.executeRule(rule)
        assertNull(result.error)
        assertEquals(0, result.transferred)
        assertEquals(1, result.failed)
        assertArrayEquals("old1".toByteArray(), dst.resolve("doc.txt").readBytes())
        assertNotNull("SAF source must be kept when staged rename is unsupported", safSrc.findChild("", "doc.txt"))

        val failLog = store.logs.last { it.ruleId == 105L }
        assertEquals(MoveStatus.FAILED, failLog.status)
        assertTrue(failLog.errorMessage.orEmpty().contains("does not support safe staged deletion"))

        // Second run on unchanged file MUST recognize it is already copied and NOT create doc (1).txt
        val run2 = executor.executeRule(rule.copy(conflictPolicy = ConflictPolicy.RENAME))
        assertNull(run2.error)
        assertEquals(0, run2.transferred)
        assertEquals(1, run2.skipped)
        assertEquals(0, run2.failed)
        assertEquals(listOf("doc.txt"), dst.list()?.toList().orEmpty())
        assertNotNull(safSrc.findChild("", "doc.txt"))
    }

    @Test
    fun moveLocalStagedFileMutationAfterHashIsDetectedAndPreserved() = runBlocking {
        val src = tempFolder.newFolder("src_open_fd_race")
        val srcFile = src.resolve("doc.txt").apply {
            writeBytes("old1".toByteArray())
            setLastModified(1_700_000_000_000L)
        }
        val safDest = InMemorySafEndpoint(
            displayLabel = "AndroidCrypt/OpenFd",
            canonicalIdentity = "saf://dev.yeh.rsaf/AndroidCrypt:OpenFd"
        )

        val openCount = AtomicInteger(0)
        val delegate = LocalStorageEndpoint(src)
        val raceInjectingSource = object : StorageEndpoint by delegate {
            override fun openInputStream(item: StorageItem): InputStream {
                val stream = delegate.openInputStream(item)
                val callNum = openCount.incrementAndGet()
                if (callNum == 2) {
                    // Simulate an external writer mutating the staged inode right after
                    // RuleExecutor's SHA-256 read finishes and right before deleteStagedIfUnchanged runs.
                    val stagedFile = item.nativeRef as File
                    return object : InputStream() {
                        override fun read(): Int = stream.read()
                        override fun read(b: ByteArray, off: Int, len: Int): Int = stream.read(b, off, len)
                        override fun close() {
                            stream.close()
                            stagedFile.writeBytes("new2".toByteArray())
                        }
                    }
                }
                return stream
            }
        }

        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { raceInjectingSource to safDest },
            isWifiConnected = { true }
        )
        val rule = RuleEntity(
            id = 106L,
            name = "Staged Post-Hash Write Guard",
            sourcePath = src.absolutePath,
            destinationPath = safDest.displayLabel,
            destinationUri = "content://dev.yeh.rsaf/tree/AndroidCrypt%3AOpenFd",
            fileTypeFilter = FileTypeFilter.ALL,
            transferMode = TransferMode.MOVE,
            conflictPolicy = ConflictPolicy.OVERWRITE
        )

        val result = executor.executeRule(rule)
        assertNull(result.error)
        assertEquals(0, result.transferred)
        assertEquals(1, result.failed)

        // Destination has old1; source MUST retain new2 restored at doc.txt!
        val destItem = safDest.findChild("", "doc.txt")
        assertNotNull(destItem)
        assertArrayEquals("old1".toByteArray(), safDest.openInputStream(destItem!!).use { it.readBytes() })
        assertTrue(srcFile.exists())
        assertArrayEquals("new2".toByteArray(), srcFile.readBytes())
    }

    @Test
    fun switchingRuleFromCopyToMoveSkipDoesNotDeleteSource() = runBlocking {
        val src = tempFolder.newFolder("src_copy_to_move_skip")
        val dst = tempFolder.newFolder("dst_copy_to_move_skip")
        val srcFile = src.resolve("doc.txt").apply {
            writeBytes("keep-both".toByteArray())
            setLastModified(1_700_000_000_000L)
        }

        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { LocalStorageEndpoint(File(it.sourcePath)) to LocalStorageEndpoint(File(it.destinationPath)) },
            isWifiConnected = { true }
        )
        val copyRule = RuleEntity(
            id = 107L,
            name = "Copy Then Move Skip",
            sourcePath = src.absolutePath,
            destinationPath = dst.absolutePath,
            fileTypeFilter = FileTypeFilter.ALL,
            transferMode = TransferMode.COPY,
            conflictPolicy = ConflictPolicy.RENAME
        )

        val copyRes = executor.executeRule(copyRule)
        assertEquals(1, copyRes.transferred)
        assertTrue(srcFile.exists())
        assertTrue(dst.resolve("doc.txt").exists())

        // Switch the SAME rule to MOVE + SKIP: must skip and NEVER delete source!
        val moveSkipRule = copyRule.copy(
            transferMode = TransferMode.MOVE,
            conflictPolicy = ConflictPolicy.SKIP
        )
        val moveSkipRes = executor.executeRule(moveSkipRule)
        assertNull(moveSkipRes.error)
        assertEquals(0, moveSkipRes.transferred)
        assertEquals(1, moveSkipRes.skipped)
        assertEquals(0, moveSkipRes.failed)
        assertTrue("Source must NOT be deleted when COPY rule is switched to MOVE+SKIP", srcFile.exists())
        assertArrayEquals("keep-both".toByteArray(), srcFile.readBytes())
        assertArrayEquals("keep-both".toByteArray(), dst.resolve("doc.txt").readBytes())
    }

    @Test
    fun copyRenameUpdatesProduceSequentialNumbersInsteadOfStacking() = runBlocking {
        val src = tempFolder.newFolder("src_copy_rename_seq")
        val dst = tempFolder.newFolder("dst_copy_rename_seq")
        val srcFile = src.resolve("doc.txt").apply {
            writeBytes("v1".toByteArray())
            setLastModified(1_700_000_001_000L)
        }

        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { LocalStorageEndpoint(File(it.sourcePath)) to LocalStorageEndpoint(File(it.destinationPath)) },
            isWifiConnected = { true }
        )
        val rule = RuleEntity(
            id = 108L,
            name = "Copy Rename Sequential",
            sourcePath = src.absolutePath,
            destinationPath = dst.absolutePath,
            fileTypeFilter = FileTypeFilter.ALL,
            transferMode = TransferMode.COPY,
            conflictPolicy = ConflictPolicy.RENAME
        )

        assertEquals(1, executor.executeRule(rule).transferred)
        srcFile.writeBytes("v2".toByteArray())
        srcFile.setLastModified(1_700_000_002_000L)
        assertEquals(1, executor.executeRule(rule).transferred)
        srcFile.writeBytes("v3".toByteArray())
        srcFile.setLastModified(1_700_000_003_000L)
        assertEquals(1, executor.executeRule(rule).transferred)

        val destNames = dst.list()?.sorted().orEmpty()
        assertEquals(listOf("doc (1).txt", "doc (2).txt", "doc.txt"), destNames)
        assertFalse(dst.resolve("doc (1) (1).txt").exists())
    }

    @Test
    fun deleteSecurityExceptionAfterStagingReportsStagedPathWhenRestoreFails() = runBlocking {
        val src = tempFolder.newFolder("src_del_sec")
        src.resolve("secret.txt").apply {
            writeBytes("keep-me".toByteArray())
            setLastModified(1_700_000_000_000L)
        }
        val safDest = InMemorySafEndpoint(
            displayLabel = "AndroidCrypt/DelSec",
            canonicalIdentity = "saf://dev.yeh.rsaf/AndroidCrypt:DelSec"
        )
        val delegate = LocalStorageEndpoint(src)
        val failingSource = object : StorageEndpoint by delegate {
            override fun deleteStagedIfUnchanged(
                stagedItem: StorageItem,
                originalItem: StorageItem,
                expectedSize: Long,
                expectedSha256: ByteArray
            ): com.example.movetasker.storage.SafeDeleteResult {
                throw SecurityException("Permission revoked on delete")
            }

            override fun restoreStagedDeleteWithLocation(stagedItem: StorageItem, originalItem: StorageItem) =
                com.example.movetasker.storage.StagedRestoreResult(false, displayPathFor(stagedItem.relativePath))
        }

        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { failingSource to safDest },
            isWifiConnected = { true }
        )
        val rule = RuleEntity(
            id = 109L,
            name = "Delete Security Staged Path",
            sourcePath = src.absolutePath,
            destinationPath = safDest.displayLabel,
            destinationUri = "content://dev.yeh.rsaf/tree/AndroidCrypt%3ADelSec",
            fileTypeFilter = FileTypeFilter.ALL,
            transferMode = TransferMode.MOVE,
            conflictPolicy = ConflictPolicy.OVERWRITE
        )

        val result = executor.executeRule(rule)
        assertNotNull(result.error)
        val stagedFiles = src.list()?.filter { it.startsWith(com.example.movetasker.storage.DELETE_STAGING_PREFIX) }.orEmpty()
        assertEquals(1, stagedFiles.size)
        assertTrue(
            "Error message must include preserved staged filename '${stagedFiles.single()}', got: ${result.error}",
            result.error.orEmpty().contains(stagedFiles.single())
        )
    }

    @Test
    fun allFilesRulePreservesNomediaInSourceWhileMovingRegularFiles() = runBlocking {
        val src = tempFolder.newFolder("src_nomedia")
        val dst = tempFolder.newFolder("dst_nomedia")
        src.resolve(".nomedia").writeBytes(ByteArray(0))
        src.resolve("photo.jpg").writeBytes("jpg-bytes".toByteArray())

        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { LocalStorageEndpoint(File(it.sourcePath)) to LocalStorageEndpoint(File(it.destinationPath)) },
            isWifiConnected = { true }
        )
        val rule = RuleEntity(
            id = 100L,
            name = "All Files Keep Nomedia",
            sourcePath = src.absolutePath,
            destinationPath = dst.absolutePath,
            fileTypeFilter = FileTypeFilter.ALL,
            transferMode = TransferMode.MOVE,
            conflictPolicy = ConflictPolicy.RENAME
        )

        val result = executor.executeRule(rule)
        assertNull(result.error)
        assertEquals(1, result.transferred)
        assertEquals(0, result.failed)
        assertTrue(src.resolve(".nomedia").exists())
        assertFalse(dst.resolve(".nomedia").exists())
        assertFalse(src.resolve("photo.jpg").exists())
        assertArrayEquals("jpg-bytes".toByteArray(), dst.resolve("photo.jpg").readBytes())
    }

    @Test
    fun stripSafDocIdSuffixPreservesHashIdInFolderNamesAndPathBasedDocIds() {
        assertEquals(
            "album#id=1/same.txt",
            RuleExecutor.stripSafDocIdSuffix("album#id=1/same.txt#id=vdoc-Z")
        )
        assertEquals(
            "album#id=1/same.txt",
            RuleExecutor.stripSafDocIdSuffix("album#id=1/same.txt#id=primary:album#id=1/same.txt")
        )
        assertEquals(
            "a#id=1/b#id=2/file#id=3.txt",
            RuleExecutor.stripSafDocIdSuffix("a#id=1/b#id=2/file#id=3.txt#id=vdoc-Z")
        )
        assertEquals(
            "a#id=1/b#id=2/file#id=3.txt",
            RuleExecutor.stripSafDocIdSuffix("a#id=1/b#id=2/file#id=3.txt#id=primary:a#id=1/b#id=2/file#id=3.txt")
        )
    }

    @Test
    fun copySkipDoesNotSkipNewDuplicateNamedFileAfterOldBackupMovedAway() = runBlocking {
        val safSrc = InMemorySafEndpoint(
            displayLabel = "Remote/SkipEmpty",
            canonicalIdentity = "saf://com.example.skipempty/root"
        ).apply {
            putFile("same.txt", "old-Z".toByteArray(), lastModified = 1_700_000_000_000L)
        }
        val dst = tempFolder.newFolder("dst_copy_skip_empty")
        val store = FakeRuleExecutionStore()
        // Pre-seed a stale record from a different docId ("same.txt#id=vdoc-OLD") whose backup was moved away
        store.recordCopied(
            ruleId = 112L,
            sourceKey = "same.txt#id=vdoc-OLD",
            fileSize = 5L,
            lastModified = 1_700_000_000_000L,
            copiedAt = 1_700_000_000_100L,
            destName = "same.txt",
            transferMode = TransferMode.COPY,
            destDir = ""
        )
        val executor = RuleExecutor(
            store = store,
            endpointFactory = { safSrc to LocalStorageEndpoint(dst) },
            isWifiConnected = { true }
        )
        val rule = RuleEntity(
            id = 112L,
            name = "Copy Skip Empty Dest",
            sourcePath = safSrc.displayLabel,
            sourceUri = "content://com.example.skipempty/tree/root",
            destinationPath = dst.absolutePath,
            fileTypeFilter = FileTypeFilter.ALL,
            transferMode = TransferMode.COPY,
            conflictPolicy = ConflictPolicy.SKIP
        )

        val result = executor.executeRule(rule)
        assertNull(result.error)
        assertEquals("Empty destination must receive new file under COPY+SKIP", 1, result.transferred)
        assertEquals(0, result.skipped)
        assertEquals(0, result.failed)
        assertArrayEquals("old-Z".toByteArray(), dst.resolve("same.txt").readBytes())
    }

    @Test
    fun moveCaseDifferingFilenamesToCaseInsensitiveDestPreservesBothFiles() = runBlocking {
        val safSrc = InMemorySafEndpoint(
            displayLabel = "Remote/CasePhotos",
            canonicalIdentity = "saf://com.example.casephotos/root"
        ).apply {
            putFile("Photo.jpg", "upper-photo".toByteArray(), lastModified = 1_700_000_000_000L)
            putFile("photo.jpg", "lower-photo".toByteArray(), lastModified = 1_700_000_000_000L)
        }
        val dst = tempFolder.newFolder("dst_case_insensitive_photos")
        val localDest = object : LocalStorageEndpoint(dst) {
            override fun isCaseInsensitive(relativeDir: String): Boolean = true
        }
        val executor = RuleExecutor(
            store = FakeRuleExecutionStore(),
            endpointFactory = { safSrc to localDest },
            isWifiConnected = { true }
        )
        val rule = RuleEntity(
            id = 113L,
            name = "Move Case Colliding Photos",
            sourcePath = safSrc.displayLabel,
            sourceUri = "content://com.example.casephotos/tree/root",
            destinationPath = dst.absolutePath,
            fileTypeFilter = FileTypeFilter.ALL,
            transferMode = TransferMode.MOVE,
            conflictPolicy = ConflictPolicy.OVERWRITE
        )

        val result = executor.executeRule(rule)
        assertNull(result.error)
        assertEquals(2, result.transferred)
        assertEquals(0, result.failed)
        assertTrue("Both source SAF files must be removed after safe move", safSrc.listChildren("").isEmpty())
        val destFiles = dst.listFiles()?.toList().orEmpty()
        assertEquals("Both Photo.jpg and photo.jpg must survive on case-insensitive dest", 2, destFiles.size)
        assertEquals(setOf("upper-photo", "lower-photo"), destFiles.map { String(it.readBytes()) }.toSet())
    }

    @Test
    fun reusingAnEmptyBackupSlotRetiresItsOldOwnerAcrossScans() = runBlocking {
        val backing = InMemorySafEndpoint("Test SAF", "saf://example.tests/records")
        val names = mutableMapOf("A" to "same.txt")
        val src = sourceWithDisplayNames(backing, names)
        val dir = tempFolder.newFolder("reused-claim")
        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(store, { src to LocalStorageEndpoint(dir) }, { true })
        val rule = RuleEntity(id = 200, name = "Copies", sourcePath = "Source", destinationPath = dir.path,
            transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.OVERWRITE)

        backing.putFile("A", "aaa".toByteArray())
        assertEquals(1, executor.executeRule(rule).transferred)
        names.remove("A")
        assertTrue(dir.resolve("same.txt").delete())
        names["B"] = "same.txt"
        backing.putFile("B", "bbb".toByteArray())
        assertEquals(1, executor.executeRule(rule).transferred)
        assertEquals(1, store.getCopiedRecordsForRule(rule.id).size)

        names["A"] = "same.txt"
        backing.putFile("A", "new".toByteArray(), lastModified = 2000L)
        val last = executor.executeRule(rule)
        assertEquals(1, last.transferred)
        assertEquals(1, last.skipped)
        assertEquals("bbb", dir.resolve("same.txt").readText())
        assertEquals("new", dir.resolve("same (1).txt").readText())
        assertEquals(2, executor.executeRule(rule).skipped)
    }

    @Test
    fun conflictingV5RecordsDoNotSkipTheLastUnverifiedSource() = runBlocking {
        val backing = InMemorySafEndpoint("Test SAF", "saf://example.tests/records")
        val src = sourceWithDisplayNames(backing, mapOf("A" to "same.txt", "B" to "same.txt"))
        val dir = tempFolder.newFolder("old-conflicting-claims")
        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(store, { src to LocalStorageEndpoint(dir) }, { true })
        val rule = RuleEntity(id = 203, name = "Conflicts", sourcePath = "Source", destinationPath = dir.path,
            transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.OVERWRITE)

        backing.putFile("A", "aaa".toByteArray())
        backing.putFile("B", "bbb".toByteArray())
        dir.resolve("same.txt").writeText("aaa")
        for (id in listOf("A", "B")) {
            store.recordCopied(rule.id, "same.txt#id=$id", 3, 1000, 1000,
                "same.txt", TransferMode.COPY, "")
        }

        assertEquals(0, executor.executeRule(rule).failed)
        assertEquals(setOf("aaa", "bbb"), dir.listFiles()!!.map { it.readText() }.toSet())
        assertEquals(2, executor.executeRule(rule).skipped)
    }

    @Test
    fun safPathAndDocumentIdMayBothContainLegacyRecordDelimiter() = runBlocking {
        val backing = InMemorySafEndpoint("Test SAF", "saf://example.tests/records")
        val names = mapOf("A#id=B" to "x", "B" to "x#id=A")
        backing.putFile("A#id=B", "aaa".toByteArray())
        backing.putFile("B", "bbb".toByteArray())
        val src = sourceWithDisplayNames(backing, names)
        val dir = tempFolder.newFolder("framed-keys")
        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(store, { src to LocalStorageEndpoint(dir) }, { true })
        val rule = RuleEntity(id = 201, name = "Delimiter", sourcePath = "Source", destinationPath = dir.path,
            transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.RENAME)

        assertEquals(2, executor.executeRule(rule).transferred)
        assertEquals("aaa", dir.resolve("x").readText())
        assertEquals("bbb", dir.resolve("x#id=A").readText())
        assertEquals(2, store.getCopiedRecordsForRule(rule.id).size)
        assertEquals(2, executor.executeRule(rule).skipped)
    }

    @Test
    fun pathOnlyLegacyCopyRecordChecksBytesBeforeAdoptingTheCurrentDocumentId() = runBlocking {
        val backing = InMemorySafEndpoint("Test SAF", "saf://example.tests/records")
        val src = sourceWithDisplayNames(backing, mapOf("new-A" to "changed.txt", "new-B" to "same.txt"))
        val dir = tempFolder.newFolder("v2-path-only")
        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(store, { src to LocalStorageEndpoint(dir) }, { true })
        val rule = RuleEntity(id = 204, name = "Legacy", sourcePath = "Source", destinationPath = dir.path,
            transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.RENAME)
        backing.putFile("new-A", "new".toByteArray())
        backing.putFile("new-B", "old".toByteArray())
        for (name in listOf("changed.txt", "same.txt")) {
            dir.resolve(name).writeText("old")
            store.recordCopied(rule.id, name, 3, 1000, 1000)
        }

        val first = executor.executeRule(rule)
        assertEquals(1, first.transferred)
        assertEquals(1, first.skipped)
        assertEquals("new", dir.resolve("changed (1).txt").readText())
        assertEquals("old", dir.resolve("changed.txt").readText())
        assertEquals("old", dir.resolve("same.txt").readText())
        assertFalse(dir.resolve("same (1).txt").exists())
        assertNull(store.getCopiedRecord(rule.id, "same.txt"))
        assertNull(store.getCopiedRecord(rule.id, "changed.txt"))
        assertEquals(2, executor.executeRule(rule).skipped)
    }

    @Test
    fun metadataOnlyStoreSkipsEachDistinctSafIdWithoutClaimingItsSiblingsName() = runBlocking {
        val backing = InMemorySafEndpoint("Test SAF", "saf://example.tests/records")
        backing.putFile("A", "aaa".toByteArray())
        backing.putFile("B", "bbb".toByteArray())
        val src = sourceWithDisplayNames(backing, mapOf("A" to "dup", "B" to "dup"))
        val dir = tempFolder.newFolder("metadata-only")
        val delegate = FakeRuleExecutionStore()
        val store = object : RuleExecutionStore by delegate {
            override suspend fun getCopiedRecord(ruleId: Long, sourceKey: String): CopiedRecordEntity? = null
            override suspend fun getCopiedRecordsForRule(ruleId: Long): List<CopiedRecordEntity> = emptyList()
        }
        val executor = RuleExecutor(store, { src to LocalStorageEndpoint(dir) }, { true })
        val rule = RuleEntity(id = 205, name = "Legacy store", sourcePath = "Source", destinationPath = dir.path,
            transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.RENAME)
        assertEquals(2, executor.executeRule(rule).transferred)
        val again = executor.executeRule(rule)
        assertEquals(2, again.skipped)
        assertEquals(0, again.transferred)
        assertEquals(setOf("aaa", "bbb"), dir.listFiles()!!.map { it.readText() }.toSet())
        assertEquals(2, dir.listFiles()!!.size)
    }

    @Test
    fun v5PendingMoveResumesFromTheExistingRenamedBackup() = runBlocking {
        val src = InMemorySafEndpoint("Test SAF", "saf://example.tests/records")
        val dir = tempFolder.newFolder("v5-pending")
        val store = FakeRuleExecutionStore()
        val executor = RuleExecutor(store, { src to LocalStorageEndpoint(dir) }, { true })
        val rule = RuleEntity(id = 202, name = "Pending", sourcePath = "Source", destinationPath = dir.path,
            transferMode = TransferMode.MOVE, conflictPolicy = ConflictPolicy.RENAME)
        src.putFile("doc.txt", "old".toByteArray())
        dir.resolve("doc.txt").writeText("third-party")
        dir.resolve("doc (1).txt").writeText("old")
        store.recordCopied(rule.id, "doc.txt#id=doc.txt", 3, 1000, 1000,
            "doc (1).txt", TransferMode.MOVE, "")

        assertEquals(1, executor.executeRule(rule).transferred)
        assertNull(src.findChild("", "doc.txt"))
        assertEquals("old", dir.resolve("doc (1).txt").readText())
        assertEquals("third-party", dir.resolve("doc.txt").readText())
        assertEquals(2, dir.listFiles()!!.size)
        assertTrue(store.getCopiedRecordsForRule(rule.id).isEmpty())
    }

    private fun sourceWithDisplayNames(backing: StorageEndpoint, names: Map<String, String>): StorageEndpoint =
        object : StorageEndpoint by backing {
            override fun listChildren(relativeDir: String): List<StorageItem> =
                backing.listChildren(relativeDir).mapNotNull { item ->
                    val id = item.nativeRef as? String ?: return@mapNotNull null
                    names[id]?.let { name -> item.copy(name = name, relativePath = name) }
                }
        }

    private class FakeRuleExecutionStore : RuleExecutionStore {
        val logs = mutableListOf<MoveLogEntity>()
        private val copied = mutableMapOf<Pair<Long, String>, CopiedRecordEntity>()
        private val moveDestinations = linkedMapOf<Triple<Long, String, String>, MoveDestination>()

        override suspend fun moveDestination(id: Long, dir: String, name: String): MoveDestination? =
            synchronized(this) { moveDestinations[Triple(id, dir, name)] }

        override suspend fun lastMovedName(id: Long, sourceKey: String): String? =
            synchronized(this) { moveDestinations.values.lastOrNull { it.ruleId == id && it.sourceKey == sourceKey }?.displayName }

        override suspend fun updateMoveDestination(rule: RuleEntity, slot: MoveDestination, replacement: MoveDestination?): Boolean =
            synchronized(this) {
                val key = Triple(rule.id, slot.directoryKey, slot.nameKey)
                moveDestinations.remove(key)
                if (replacement != null) moveDestinations[key] = replacement
                true
            }

        private var nextLogId = 1L

        override suspend fun getCopiedRecord(
            ruleId: Long,
            sourceKey: String
        ): CopiedRecordEntity? = synchronized(this) {
            copied[ruleId to sourceKey]
        }

        override suspend fun getCopiedRecordsForRule(
            ruleId: Long
        ): List<CopiedRecordEntity> = synchronized(this) {
            copied.values.filter { it.ruleId == ruleId }
        }

        override suspend fun hasCopiedRecord(
            ruleId: Long,
            sourceKey: String,
            fileSize: Long,
            lastModified: Long
        ): Boolean = synchronized(this) {
            val rec = copied[ruleId to sourceKey] ?: return false
            rec.fileSize == fileSize && rec.lastModified == lastModified
        }

        override suspend fun recordCopied(
            ruleId: Long,
            sourceKey: String,
            fileSize: Long,
            lastModified: Long,
            copiedAt: Long
        ) {
            recordCopied(ruleId, sourceKey, fileSize, lastModified, copiedAt, destName = null, transferMode = TransferMode.COPY)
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
            recordCopied(ruleId, sourceKey, fileSize, lastModified, copiedAt, destName, transferMode, destDir = null)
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
            synchronized(this) {
                copied[ruleId to sourceKey] = CopiedRecordEntity(
                    ruleId = ruleId,
                    sourceKey = sourceKey,
                    fileSize = fileSize,
                    lastModified = lastModified,
                    copiedAt = copiedAt,
                    destName = destName,
                    transferMode = transferMode,
                    destDir = destDir
                )
            }
        }

        override suspend fun deleteCopiedRecord(ruleId: Long, sourceKey: String) {
            synchronized(this) {
                copied.remove(ruleId to sourceKey)
            }
        }

        override suspend fun getLatestLogForRule(ruleId: Long): MoveLogEntity? = synchronized(this) {
            logs.lastOrNull { it.ruleId == ruleId }
        }

        override suspend fun saveMoveResult(
            rule: RuleEntity,
            sourceFilePath: String,
            destinationFilePath: String,
            status: MoveStatus,
            error: String?,
            transferMode: TransferMode
        ) {
            synchronized(this) {
                logs.add(
                    MoveLogEntity(
                        id = nextLogId++,
                        timestamp = System.currentTimeMillis(),
                        sourcePath = sourceFilePath,
                        destinationPath = destinationFilePath,
                        ruleId = rule.id,
                        status = status,
                        errorMessage = error,
                        transferMode = transferMode
                    )
                )
            }
        }
    }

    private class InMemorySafEndpoint(
        override val displayLabel: String,
        override val canonicalIdentity: String
    ) : StorageEndpoint {

        private data class VirtualFile(
            val bytes: ByteArray,
            val lastModified: Long,
            val mimeType: String?
        )

        private val dirs = linkedSetOf("")
        private val files = linkedMapOf<String, VirtualFile>()

        var existsError: Throwable? = null
        var listError: Throwable? = null
        var failOnWriteAfterBytes: Int? = null
        var failOnClose: Boolean = false
        var failOnDelete: Boolean = false
        var deleteError: Throwable? = null
        var supportsStageRename: Boolean = true
        var onBeforeWrite: (() -> Unit)? = null
        var onAfterWrite: ((String) -> Unit)? = null
        var extraUnsafeChildren: Map<String, List<StorageItem>> = emptyMap()

        override val supportsRealtimeWatch: Boolean = false
        override val localRootDir: File? = null
        override val isSafBacked: Boolean = true

        @Synchronized
        fun putFile(relativePath: String, bytes: ByteArray, lastModified: Long = 1000L, mimeType: String? = null) {
            val normalized = relativePath.trim('/')
            val parent = parentOf(normalized)
            if (parent.isNotEmpty()) {
                ensureDirectory(parent)
            }
            files[normalized] = VirtualFile(bytes.copyOf(), lastModified, mimeType)
        }

        override fun exists(): Boolean {
            existsError?.let { throw it }
            return true
        }

        @Synchronized
        override fun listChildren(relativeDir: String): List<StorageItem> {
            listError?.let { throw it }
            val normalized = relativeDir.trim('/')
            val items = mutableListOf<StorageItem>()
            for (dir in dirs) {
                if (dir.isEmpty()) continue
                if (parentOf(dir) == normalized) {
                    val name = nameOf(dir)
                    items.add(
                        StorageItem(
                            name = name,
                            relativePath = dir,
                            isDirectory = true,
                            size = 0L,
                            lastModified = 0L,
                            mimeType = null,
                            nativeRef = dir
                        )
                    )
                }
            }
            for ((path, vf) in files) {
                if (parentOf(path) == normalized) {
                    val name = nameOf(path)
                    items.add(
                        StorageItem(
                            name = name,
                            relativePath = path,
                            isDirectory = false,
                            size = vf.bytes.size.toLong(),
                            lastModified = vf.lastModified,
                            mimeType = vf.mimeType,
                            nativeRef = path
                        )
                    )
                }
            }
            extraUnsafeChildren[normalized]?.let { items.addAll(it) }
            return items
        }

        @Synchronized
        override fun openInputStream(item: StorageItem): InputStream {
            val path = item.nativeRef as? String ?: item.relativePath
            val vf = files[path] ?: throw FileNotFoundException("Not found: $path")
            return ByteArrayInputStream(vf.bytes)
        }

        @Synchronized
        override fun ensureDirectory(relativeDir: String): String {
            val normalized = relativeDir.trim('/')
            if (normalized.isEmpty()) return ""
            var current = ""
            for (segment in normalized.split('/')) {
                current = if (current.isEmpty()) segment else "$current/$segment"
                if (files.containsKey(current)) {
                    throw IOException("Path exists and is not a directory: $current")
                }
                dirs.add(current)
            }
            return normalized
        }

        @Synchronized
        override fun findChild(relativeDir: String, displayName: String): StorageItem? {
            val normalized = relativeDir.trim('/')
            val path = if (normalized.isEmpty()) displayName else "$normalized/$displayName"
            if (dirs.contains(path)) {
                return StorageItem(
                    name = displayName,
                    relativePath = path,
                    isDirectory = true,
                    size = 0L,
                    lastModified = 0L,
                    mimeType = null,
                    nativeRef = path
                )
            }
            val vf = files[path] ?: return null
            return StorageItem(
                name = displayName,
                relativePath = path,
                isDirectory = false,
                size = vf.bytes.size.toLong(),
                lastModified = vf.lastModified,
                mimeType = vf.mimeType,
                nativeRef = path
            )
        }

        override fun writeFile(
            relativeDir: String,
            displayName: String,
            mimeType: String,
            input: InputStream,
            expectedSize: Long,
            overwriteExisting: Boolean
        ): WrittenFile {
            onBeforeWrite?.invoke()
            val normalizedDir = ensureDirectory(relativeDir)
            val relPath = if (normalizedDir.isEmpty()) displayName else "$normalizedDir/$displayName"

            synchronized(this) {
                if (dirs.contains(relPath)) {
                    throw IOException("Target '$displayName' is a directory")
                }
                if (!overwriteExisting && files.containsKey(relPath)) {
                    throw IOException("Target '$displayName' already exists")
                }
            }

            val sink = ByteArrayOutputStream()
            val failAfter = failOnWriteAfterBytes
            val shouldFailClose = failOnClose
            val out = object : OutputStream() {
                private var writtenCount = 0
                override fun write(b: Int) {
                    if (failAfter != null && writtenCount >= failAfter) {
                        throw IOException("Injected mid-stream write failure")
                    }
                    sink.write(b)
                    writtenCount++
                }

                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (failAfter != null && writtenCount + len > failAfter) {
                        val allowed = (failAfter - writtenCount).coerceAtLeast(0)
                        if (allowed > 0) {
                            sink.write(b, off, allowed)
                            writtenCount += allowed
                        }
                        throw IOException("Injected mid-stream write failure")
                    }
                    sink.write(b, off, len)
                    writtenCount += len
                }

                override fun close() {
                    if (shouldFailClose) {
                        throw IOException("Injected close() upload failure")
                    }
                    super.close()
                }
            }

            var bytesWritten = 0L
            val buffer = ByteArray(8192)
            var closed = false
            try {
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) {
                        out.write(buffer, 0, read)
                        bytesWritten += read
                    }
                }
                out.flush()
                closed = true
                out.close()
            } catch (t: Throwable) {
                if (!closed) {
                    try {
                        out.close()
                    } catch (_: Throwable) {
                    }
                }
                throw t
            }

            if (expectedSize >= 0L && bytesWritten != expectedSize) {
                throw IOException("Byte count mismatch: expected $expectedSize, wrote $bytesWritten")
            }

            synchronized(this) {
                files[relPath] = VirtualFile(sink.toByteArray(), System.currentTimeMillis(), mimeType)
            }
            onAfterWrite?.invoke(displayName)

            return WrittenFile(
                displayName = displayName,
                relativePath = relPath,
                displayPath = displayPathFor(relPath),
                bytesWritten = bytesWritten
            )
        }

        @Synchronized
        override fun statFile(item: StorageItem): StorageItem? {
            val path = item.nativeRef as? String ?: item.relativePath
            if (dirs.contains(path)) {
                return item.copy(isDirectory = true, size = 0L)
            }
            val vf = files[path] ?: return null
            return item.copy(
                isDirectory = false,
                size = vf.bytes.size.toLong(),
                lastModified = vf.lastModified,
                mimeType = vf.mimeType
            )
        }

        @Synchronized
        override fun stageForSafeDelete(item: StorageItem, stagedName: String): com.example.movetasker.storage.DeleteStageResult {
            if (!supportsStageRename) {
                return com.example.movetasker.storage.DeleteStageResult.Unsupported
            }
            val path = item.nativeRef as? String ?: item.relativePath
            val vf = files.remove(path)
                ?: return com.example.movetasker.storage.DeleteStageResult.Failed("Source vanished: $path")
            val parent = parentOf(path)
            val stagedPath = if (parent.isEmpty()) stagedName else "$parent/$stagedName"
            files[stagedPath] = vf
            return com.example.movetasker.storage.DeleteStageResult.Staged(
                item.copy(name = stagedName, relativePath = stagedPath, nativeRef = stagedPath)
            )
        }

        @Synchronized
        override fun restoreStagedDelete(stagedItem: StorageItem, originalItem: StorageItem): Boolean {
            val stagedPath = stagedItem.nativeRef as? String ?: stagedItem.relativePath
            val origPath = originalItem.nativeRef as? String ?: originalItem.relativePath
            if (files.containsKey(origPath)) return false
            val vf = files.remove(stagedPath) ?: return false
            files[origPath] = vf
            return true
        }

        @Synchronized
        override fun deleteFile(item: StorageItem): Boolean {
            deleteError?.let { throw it }
            if (failOnDelete) return false
            val path = item.nativeRef as? String ?: item.relativePath
            return files.remove(path) != null
        }

        override fun tryFastLocalMove(sourceFile: File, relativeDir: String, targetName: String): WrittenFile? = null

        override fun displayPathFor(relativePath: String): String {
            val normalized = relativePath.trim('/')
            val base = displayLabel.trimEnd('/')
            return if (normalized.isEmpty()) base else "$base/$normalized"
        }

        private fun parentOf(path: String): String {
            val idx = path.lastIndexOf('/')
            return if (idx < 0) "" else path.substring(0, idx)
        }

        private fun nameOf(path: String): String {
            val idx = path.lastIndexOf('/')
            return if (idx < 0) path else path.substring(idx + 1)
        }
    }
}
