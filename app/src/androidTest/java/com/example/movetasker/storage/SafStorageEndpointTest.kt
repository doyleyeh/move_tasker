package com.example.movetasker.storage

import android.content.Context
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.movetasker.data.entity.ConflictPolicy
import com.example.movetasker.data.entity.CopiedRecordEntity
import com.example.movetasker.data.entity.FileTypeFilter
import com.example.movetasker.data.entity.MoveLogEntity
import com.example.movetasker.data.entity.MoveStatus
import com.example.movetasker.data.entity.OverwriteStage
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.entity.TransferMode
import com.example.movetasker.data.local.AppDatabase
import com.example.movetasker.data.repository.MoveTaskerRepository
import com.example.movetasker.util.PermissionHelper
import com.example.movetasker.util.RuleExecutionStore
import com.example.movetasker.util.RuleExecutor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

@RunWith(AndroidJUnit4::class)
class SafStorageEndpointTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = InstrumentationRegistry.getInstrumentation().targetContext
        callProvider(TestDocumentsProvider.METHOD_RESET)
    }

    private fun callProvider(method: String, extras: Bundle? = null): Bundle {
        return context.contentResolver.call(
            TestDocumentsProvider.AUTHORITY_URI,
            method,
            null,
            extras
        ) ?: Bundle()
    }

    private fun seedFile(relativePath: String, content: ByteArray, lastModified: Long? = null) {
        callProvider(
            TestDocumentsProvider.METHOD_SEED_FILE,
            Bundle().apply {
                putString(TestDocumentsProvider.EXTRA_RELATIVE_PATH, relativePath)
                putByteArray(TestDocumentsProvider.EXTRA_BYTES, content)
                if (lastModified != null) {
                    putLong(TestDocumentsProvider.EXTRA_LAST_MODIFIED, lastModified)
                }
            }
        )
    }

    private fun configureProvider(
        failWtWrites: Boolean? = null,
        failWritePipe: Boolean? = null,
        failSecurityOnWt: Boolean? = null,
        failRename: Boolean? = null,
        hideRenameFlag: Boolean? = null,
        failSecondRename: Boolean? = null,
        failRenameAfterFirst: Boolean? = null,
        failSecurityOnRename: Boolean? = null,
        failSecurityOnSecondRename: Boolean? = null,
        simulateConcurrentCreateOnSecondRename: Boolean? = null,
        concurrentContent: ByteArray? = null,
        opaqueIds: Boolean? = null,
        customPrefixOpaqueIds: Boolean? = null,
        permissiveIsChild: Boolean? = null,
        denyIsChild: Boolean? = null,
        supportFindPath: Boolean? = null,
        loadingForever: Boolean? = null,
        loadingOnceThenNotify: Boolean? = null,
        failDeleteDocId: String? = null,
        corruptPublishedBytes: ByteArray? = null,
        failReadbackOnName: String? = null,
        mutateOnDeleteBytes: ByteArray? = null,
        failCreate: Boolean? = null,
        failSecurityOnDelete: Boolean? = null,
        replaceOnReadbackName: String? = null,
        replaceOnReadbackBytes: ByteArray? = null
    ) {
        callProvider(
            TestDocumentsProvider.METHOD_CONFIGURE,
            Bundle().apply {
                if (failWtWrites != null) {
                    putBoolean(TestDocumentsProvider.EXTRA_FAIL_WT_WRITES, failWtWrites)
                }
                if (failWritePipe != null) {
                    putBoolean(TestDocumentsProvider.EXTRA_FAIL_WRITE_PIPE, failWritePipe)
                }
                if (failSecurityOnWt != null) {
                    putBoolean(TestDocumentsProvider.EXTRA_FAIL_SECURITY_ON_WT, failSecurityOnWt)
                }
                if (failRename != null) {
                    putBoolean(TestDocumentsProvider.EXTRA_FAIL_RENAME, failRename)
                }
                if (hideRenameFlag != null) {
                    putBoolean(TestDocumentsProvider.EXTRA_HIDE_RENAME_FLAG, hideRenameFlag)
                }
                if (failSecondRename != null) {
                    putBoolean(TestDocumentsProvider.EXTRA_FAIL_SECOND_RENAME, failSecondRename)
                }
                if (failRenameAfterFirst != null) {
                    putBoolean(TestDocumentsProvider.EXTRA_FAIL_RENAME_AFTER_FIRST, failRenameAfterFirst)
                }
                if (failSecurityOnRename != null) {
                    putBoolean(TestDocumentsProvider.EXTRA_FAIL_SECURITY_ON_RENAME, failSecurityOnRename)
                }
                if (failSecurityOnSecondRename != null) {
                    putBoolean(
                        TestDocumentsProvider.EXTRA_FAIL_SECURITY_ON_SECOND_RENAME,
                        failSecurityOnSecondRename
                    )
                }
                if (simulateConcurrentCreateOnSecondRename != null) {
                    putBoolean(
                        TestDocumentsProvider.EXTRA_SIMULATE_CONCURRENT_CREATE_ON_SECOND_RENAME,
                        simulateConcurrentCreateOnSecondRename
                    )
                }
                if (concurrentContent != null) {
                    putByteArray(TestDocumentsProvider.EXTRA_CONCURRENT_CONTENT, concurrentContent)
                }
                if (opaqueIds != null) {
                    putBoolean(TestDocumentsProvider.EXTRA_OPAQUE_IDS, opaqueIds)
                }
                if (customPrefixOpaqueIds != null) {
                    putBoolean(TestDocumentsProvider.EXTRA_CUSTOM_PREFIX_OPAQUE_IDS, customPrefixOpaqueIds)
                }
                if (permissiveIsChild != null) {
                    putBoolean(TestDocumentsProvider.EXTRA_PERMISSIVE_IS_CHILD, permissiveIsChild)
                }
                if (denyIsChild != null) {
                    putBoolean(TestDocumentsProvider.EXTRA_DENY_IS_CHILD, denyIsChild)
                }
                if (supportFindPath != null) {
                    putBoolean(TestDocumentsProvider.EXTRA_SUPPORT_FIND_PATH, supportFindPath)
                }
                if (loadingForever != null) {
                    putBoolean(TestDocumentsProvider.EXTRA_LOADING_FOREVER, loadingForever)
                }
                if (loadingOnceThenNotify != null) {
                    putBoolean(TestDocumentsProvider.EXTRA_LOADING_ONCE_THEN_NOTIFY, loadingOnceThenNotify)
                }
                if (failDeleteDocId != null) {
                    putString(TestDocumentsProvider.EXTRA_FAIL_DELETE_DOC_ID, failDeleteDocId)
                }
                if (corruptPublishedBytes != null) {
                    putByteArray(TestDocumentsProvider.EXTRA_CORRUPT_PUBLISHED_BYTES, corruptPublishedBytes)
                }
                if (failReadbackOnName != null) {
                    putString(TestDocumentsProvider.EXTRA_FAIL_READBACK_ON_NAME, failReadbackOnName)
                }
                if (mutateOnDeleteBytes != null) {
                    putByteArray(TestDocumentsProvider.EXTRA_MUTATE_ON_DELETE_BYTES, mutateOnDeleteBytes)
                }
                if (failCreate != null) {
                    putBoolean(TestDocumentsProvider.EXTRA_FAIL_CREATE, failCreate)
                }
                if (failSecurityOnDelete != null) {
                    putBoolean(TestDocumentsProvider.EXTRA_FAIL_SECURITY_ON_DELETE, failSecurityOnDelete)
                }
                if (replaceOnReadbackName != null) {
                    putString(TestDocumentsProvider.EXTRA_REPLACE_ON_READBACK_NAME, replaceOnReadbackName)
                }
                if (replaceOnReadbackBytes != null) {
                    putByteArray(TestDocumentsProvider.EXTRA_REPLACE_ON_READBACK_BYTES, replaceOnReadbackBytes)
                }
            }
        )
    }

    private fun addVirtualDoc(
        docId: String,
        displayName: String,
        content: ByteArray,
        lastModified: Long = 1_700_000_000_000L,
        parentDocId: String = TestDocumentsProvider.ROOT_DOC_ID
    ) {
        callProvider(
            TestDocumentsProvider.METHOD_ADD_VIRTUAL_DOC,
            Bundle().apply {
                putString(TestDocumentsProvider.EXTRA_DOC_ID, docId)
                putString(TestDocumentsProvider.EXTRA_PARENT_DOC_ID, parentDocId)
                putString(TestDocumentsProvider.EXTRA_DISPLAY_NAME, displayName)
                putByteArray(TestDocumentsProvider.EXTRA_BYTES, content)
                putLong(TestDocumentsProvider.EXTRA_LAST_MODIFIED, lastModified)
            }
        )
    }

    private fun addVirtualDir(
        docId: String,
        displayName: String,
        parentDocId: String = TestDocumentsProvider.ROOT_DOC_ID
    ) {
        callProvider(
            TestDocumentsProvider.METHOD_ADD_VIRTUAL_DIR,
            Bundle().apply {
                putString(TestDocumentsProvider.EXTRA_DOC_ID, docId)
                putString(TestDocumentsProvider.EXTRA_PARENT_DOC_ID, parentDocId)
                putString(TestDocumentsProvider.EXTRA_DISPLAY_NAME, displayName)
            }
        )
    }

    private fun getDocIdFor(relativePath: String): String {
        val res = callProvider(
            TestDocumentsProvider.METHOD_GET_DOC_ID,
            Bundle().apply { putString(TestDocumentsProvider.EXTRA_RELATIVE_PATH, relativePath) }
        )
        return res.getString(TestDocumentsProvider.EXTRA_DOC_ID)
            ?: throw IllegalStateException("Missing docId for '$relativePath'")
    }

    private fun listBackingNames(relativeDir: String = ""): List<String> {
        val res = callProvider(
            TestDocumentsProvider.METHOD_LIST_NAMES,
            Bundle().apply { putString(TestDocumentsProvider.EXTRA_RELATIVE_PATH, relativeDir) }
        )
        return res.getStringArray(TestDocumentsProvider.EXTRA_NAMES)?.toList().orEmpty()
    }

    private fun getStats(): Bundle = callProvider(TestDocumentsProvider.METHOD_GET_STATS)

    private fun markPartial(docIdPrefix: String?) {
        callProvider(TestDocumentsProvider.METHOD_CONFIGURE, Bundle().apply {
            putString(TestDocumentsProvider.EXTRA_PARTIAL_DOC_ID_PREFIX, docIdPrefix)
        })
    }

    private fun markPartialOnRead(docIdPrefix: String) {
        callProvider(TestDocumentsProvider.METHOD_CONFIGURE, Bundle().apply {
            putString(TestDocumentsProvider.EXTRA_PARTIAL_DOC_ID_PREFIX, null)
            putString(TestDocumentsProvider.EXTRA_PARTIAL_ON_READ_PREFIX, docIdPrefix)
        })
    }

    private fun queryCountFor(stats: Bundle, parentDocId: String): Int {
        return stats.getBundle(TestDocumentsProvider.EXTRA_QUERY_CHILD_BY_PARENT)
            ?.getInt(parentDocId, 0) ?: 0
    }

    private fun backingFileExists(relativePath: String): Boolean {
        val info = callProvider(
            TestDocumentsProvider.METHOD_FILE_INFO,
            Bundle().apply { putString(TestDocumentsProvider.EXTRA_RELATIVE_PATH, relativePath) }
        )
        return info.getBoolean(TestDocumentsProvider.EXTRA_EXISTS, false)
    }

    private fun backingFileBytes(relativePath: String): ByteArray? {
        val info = callProvider(
            TestDocumentsProvider.METHOD_FILE_INFO,
            Bundle().apply { putString(TestDocumentsProvider.EXTRA_RELATIVE_PATH, relativePath) }
        )
        return info.getByteArray(TestDocumentsProvider.EXTRA_BYTES)
    }

    private fun newEndpoint(label: String = "Test SAF"): SafStorageEndpoint {
        return SafStorageEndpoint(
            context = context,
            treeUri = TestDocumentsProvider.ROOT_TREE_URI,
            displayLabel = label
        )
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    fun stableSafMoveRequiresSeparateObservationsAfterChangesAndPartialFlag() = runBlocking {
        val name = "clip.mp4"
        val finalBytes = "finished video".toByteArray()
        val modified = 1_700_000_000_000L
        seedFile(name, byteArrayOf(1), modified)
        seedFile("download.PART", byteArrayOf(2), modified)
        seedFile("download.CRDOWNLOAD", byteArrayOf(3), modified)
        val destDir = context.cacheDir.resolve("stable-move-${System.nanoTime()}").apply { check(mkdir()) }
        val dbName = "stable-move-${System.nanoTime()}.db"
        fun openDb() = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
        var db = openDb()
        var clock = modified
        var opened = 0
        val rule = RuleEntity(id = 1, name = "Video", sourcePath = "Test SAF",
            sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(), destinationPath = destDir.path,
            waitForStableFiles = true)
        suspend fun scan() = RuleExecutor(
            MoveTaskerRepository(db.ruleDao(), db.moveLogDao(), db.copiedRecordDao()),
            {
                val saf = newEndpoint()
                val source = object : StorageEndpoint by saf {
                    override fun openInputStream(item: StorageItem): InputStream {
                        opened++
                        return saf.openInputStream(item)
                    }
                }
                source to LocalStorageEndpoint(destDir)
            }, { true }, elapsedRealtimeMillis = { clock }
        ).executeRule(rule)
        try {
            db.ruleDao().insertRule(rule)
            val first = scan()
            assertNull(first.error)
            assertEquals(3, first.skipped)
            assertEquals(1, first.waitingForStability)
            clock += 60_000
            // Same modification time, different size.
            seedFile(name, finalBytes, modified)
            assertEquals(1, scan().waitingForStability)
            clock += 60_000
            // Same bytes and size, different modification time.
            seedFile(name, finalBytes, modified + 2_000)
            assertEquals(1, scan().waitingForStability)
            clock += 60_000
            markPartial(getDocIdFor(name))
            val partial = scan()
            assertEquals(3, partial.skipped)
            assertEquals(0, partial.waitingForStability)
            assertTrue(db.ruleDao().fileObservations(rule.id).isEmpty())
            markPartial(null)
            assertEquals(1, scan().waitingForStability)
            db.close()
            db = openDb()
            assertEquals(rule, db.ruleDao().getRuleById(rule.id))
            assertEquals(1, db.ruleDao().fileObservations(rule.id).size)
            clock += 59_999
            assertEquals(1, scan().waitingForStability)
            assertEquals(0, opened)
            assertFalse(destDir.resolve(name).exists())
            clock++
            val moved = scan()
            assertNull(moved.error)
            assertEquals(0, moved.failed)
            assertEquals(1, moved.transferred)
            assertArrayEquals(finalBytes, destDir.resolve(name).readBytes())
            assertFalse(backingFileExists(name))
            assertTrue(backingFileExists("download.PART"))
            assertTrue(backingFileExists("download.CRDOWNLOAD"))
            assertTrue(db.ruleDao().fileObservations(rule.id).isEmpty())
        } finally {
            db.close()
            context.deleteDatabase(dbName)
            destDir.deleteRecursively()
        }
    }

    @Test
    fun stableSafCopyRestartsWhenMetadataIsMissingOrDocumentIdentityChanges() = runBlocking {
        val name = "clip.mp4"
        val bytes = "media".toByteArray()
        seedFile(name, bytes, 1_700_000_000_000L)
        val destDir = context.cacheDir.resolve("stable-copy-${System.nanoTime()}").apply { check(mkdir()) }
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val store = MoveTaskerRepository(db.ruleDao(), db.moveLogDao(), db.copiedRecordDao())
        val rule = RuleEntity(id = 1, name = "Media", sourcePath = "Test SAF",
            sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(), destinationPath = destDir.path,
            transferMode = TransferMode.COPY, waitForStableFiles = true)
        var clock = 10_000L
        var opened = 0
        val executor = RuleExecutor(store, {
            val saf = newEndpoint()
            val source = object : StorageEndpoint by saf {
                override fun openInputStream(item: StorageItem): InputStream {
                    opened++
                    return saf.openInputStream(item)
                }
            }
            source to LocalStorageEndpoint(destDir)
        }, { true }, elapsedRealtimeMillis = { clock })
        try {
            store.insertRule(rule)
            assertEquals(1, executor.executeRule(rule).waitingForStability)
            for (fault in listOf("missing-size", "missing-modified")) {
                clock += 60_000
                callProvider(TestDocumentsProvider.METHOD_CONFIGURE, Bundle().apply {
                    putString(TestDocumentsProvider.EXTRA_LISTING_FAULT, fault)
                })
                val missing = newEndpoint().listChildren("").single()
                if (fault == "missing-size") assertEquals(-1L, missing.size)
                else assertEquals(0L, missing.lastModified)
                assertEquals(1, executor.executeRule(rule).waitingForStability)
                assertTrue(db.ruleDao().fileObservations(rule.id).isEmpty())
                callProvider(TestDocumentsProvider.METHOD_CONFIGURE, Bundle().apply {
                    putString(TestDocumentsProvider.EXTRA_LISTING_FAULT, null)
                })
                assertEquals(1, executor.executeRule(rule).waitingForStability)
            }
            val oldId = getDocIdFor(name)
            configureProvider(opaqueIds = true)
            assertTrue(oldId != getDocIdFor(name))
            clock += 60_000
            assertEquals(1, executor.executeRule(rule).waitingForStability)
            assertEquals(1, db.ruleDao().fileObservations(rule.id).size)
            assertEquals(0, opened)
            clock += 60_000
            assertEquals(1, executor.executeRule(rule).transferred)
            assertTrue(backingFileExists(name))
            assertArrayEquals(bytes, destDir.resolve(name).readBytes())
            assertEquals(0, executor.executeRule(rule).transferred)
            assertEquals(1, db.ruleDao().fileObservations(rule.id).size)
        } finally {
            db.close()
            destDir.deleteRecursively()
        }
    }

    @Test
    fun cachesDirectoryListingsAcrossListFindAndWriteCalls() {
        seedFile("alpha.jpg", "alpha".toByteArray())
        seedFile("beta.jpg", "beta".toByteArray())
        seedFile("sub/gamma.jpg", "gamma".toByteArray())

        val endpoint = newEndpoint()
        assertTrue(endpoint.exists())
        assertTrue(endpoint.isSafBacked)
        assertFalse(endpoint.supportsRealtimeWatch)
        assertNull(endpoint.localRootDir)
        assertEquals(
            "saf://${TestDocumentsProvider.AUTHORITY}/${TestDocumentsProvider.ROOT_DOC_ID}",
            endpoint.canonicalIdentity
        )

        val rootChildren = endpoint.listChildren("")
        assertEquals(3, rootChildren.size)

        // Repeated lookups and writes in root should reuse the per-instance cache
        assertNotNull(endpoint.findChild("", "alpha.jpg"))
        assertNotNull(endpoint.findChild("", "beta.jpg"))
        assertNull(endpoint.findChild("", "missing.jpg"))

        val deltaBytes = "delta-payload".toByteArray()
        endpoint.writeFile(
            relativeDir = "",
            displayName = "delta.jpg",
            mimeType = "image/jpeg",
            input = ByteArrayInputStream(deltaBytes),
            expectedSize = deltaBytes.size.toLong(),
            overwriteExisting = false
        )

        // Newly written file must be visible in cache without re-querying
        val deltaItem = endpoint.findChild("", "delta.jpg")
        assertNotNull(deltaItem)
        assertEquals(deltaBytes.size.toLong(), deltaItem!!.size)

        // Same cache guarantee for subfolder
        assertNotNull(endpoint.findChild("sub", "gamma.jpg"))
        assertEquals(1, endpoint.listChildren("sub").size)
        val epsBytes = "epsilon".toByteArray()
        endpoint.writeFile(
            relativeDir = "sub",
            displayName = "epsilon.jpg",
            mimeType = "image/jpeg",
            input = ByteArrayInputStream(epsBytes),
            expectedSize = epsBytes.size.toLong(),
            overwriteExisting = false
        )
        assertNotNull(endpoint.findChild("sub", "epsilon.jpg"))

        val stats = getStats()
        // Each directory is listed once and gets one fresh availability check before publication.
        assertEquals(2, queryCountFor(stats, TestDocumentsProvider.ROOT_DOC_ID))
        assertEquals(2, queryCountFor(stats, "${TestDocumentsProvider.ROOT_DOC_ID}sub"))
    }

    @Test
    fun ensureDirectoryCreatesNestedHierarchyAndAllowsWritingInside() {
        val endpoint = newEndpoint()

        val normalized = endpoint.ensureDirectory("a/b/c")
        assertEquals("a/b/c", normalized)
        assertEquals("a/b/c", endpoint.ensureDirectory("/a/b/c/"))

        val payload = "deep content".toByteArray()
        val written = endpoint.writeFile(
            relativeDir = "a/b/c",
            displayName = "deep.txt",
            mimeType = "text/plain",
            input = ByteArrayInputStream(payload),
            expectedSize = payload.size.toLong(),
            overwriteExisting = false
        )
        assertEquals("deep.txt", written.displayName)
        assertEquals("a/b/c/deep.txt", written.relativePath)
        assertEquals("Test SAF/a/b/c/deep.txt", written.displayPath)
        assertEquals(payload.size.toLong(), written.bytesWritten)

        assertTrue(backingFileExists("a/b/c/deep.txt"))
        assertArrayEquals(payload, backingFileBytes("a/b/c/deep.txt"))
        assertNotNull(endpoint.findChild("a/b/c", "deep.txt"))
    }

    @Test
    fun overwriteStagesTempAndRenamesSafelyWithoutLeavingTempOrBackupFiles() {
        seedFile("existing.txt", "original longer content".toByteArray())
        val endpoint = newEndpoint()

        val replacement = "short".toByteArray()
        val written = endpoint.writeFile(
            relativeDir = "",
            displayName = "existing.txt",
            mimeType = "text/plain",
            input = ByteArrayInputStream(replacement),
            expectedSize = replacement.size.toLong(),
            overwriteExisting = true
        )

        assertEquals("existing.txt", written.displayName)
        assertEquals(replacement.size.toLong(), written.bytesWritten)
        assertArrayEquals(replacement, backingFileBytes("existing.txt"))
        assertEquals(listOf("existing.txt"), listBackingNames(""))

        val stats = getStats()
        assertEquals(0, stats.getInt(TestDocumentsProvider.EXTRA_WT_OPEN_COUNT))
        assertEquals(1, stats.getInt(TestDocumentsProvider.EXTRA_CREATE_COUNT))
        assertEquals(2, stats.getInt(TestDocumentsProvider.EXTRA_RENAME_COUNT))
        assertEquals(1, stats.getInt(TestDocumentsProvider.EXTRA_DELETE_COUNT))

        val cached = endpoint.findChild("", "existing.txt")
        assertNotNull(cached)
        assertEquals(replacement.size.toLong(), cached!!.size)
    }

    @Test
    fun overwritePreservesOriginalFileOnMidStreamSizeMismatchAndPipeFailure() {
        val original = "original-untouched-content".toByteArray()
        seedFile("existing.txt", original)
        val endpoint = newEndpoint()

        // 1. Mid-stream InputStream IOException during overwrite
        val failingInput = object : InputStream() {
            private var count = 0
            override fun read(): Int {
                if (count++ < 10) return 0x42
                throw IOException("Simulated mid-stream read error during overwrite")
            }
        }
        assertThrows(IOException::class.java) {
            endpoint.writeFile(
                relativeDir = "",
                displayName = "existing.txt",
                mimeType = "text/plain",
                input = failingInput,
                expectedSize = 50L,
                overwriteExisting = true
            )
        }
        assertArrayEquals(original, backingFileBytes("existing.txt"))
        assertEquals(listOf("existing.txt"), listBackingNames(""))

        // 2. Expected byte size mismatch during overwrite
        assertThrows(IOException::class.java) {
            endpoint.writeFile(
                relativeDir = "",
                displayName = "existing.txt",
                mimeType = "text/plain",
                input = ByteArrayInputStream("tiny".toByteArray()),
                expectedSize = 100L,
                overwriteExisting = true
            )
        }
        assertArrayEquals(original, backingFileBytes("existing.txt"))
        assertEquals(listOf("existing.txt"), listBackingNames(""))

        // 3. Provider write pipe failure during overwrite
        configureProvider(failWritePipe = true)
        assertThrows(IOException::class.java) {
            endpoint.writeFile(
                relativeDir = "",
                displayName = "existing.txt",
                mimeType = "text/plain",
                input = ByteArrayInputStream(ByteArray(128) { 0x5A }),
                expectedSize = 128L,
                overwriteExisting = true
            )
        }
        assertArrayEquals(original, backingFileBytes("existing.txt"))
        assertEquals(listOf("existing.txt"), listBackingNames(""))
    }

    @Test
    fun overwritePreservesOriginalWhenRenameUnsupportedAndRollsBackWhenPublishRenameFails() {
        val original = "keep-original-safe".toByteArray()
        seedFile("existing.txt", original)
        val endpoint = newEndpoint()

        // 1. Provider does not support renameDocument -> fails cleanly, original untouched, temp deleted
        configureProvider(failRename = true)
        assertThrows(IOException::class.java) {
            endpoint.writeFile(
                relativeDir = "",
                displayName = "existing.txt",
                mimeType = "text/plain",
                input = ByteArrayInputStream("replacement-1".toByteArray()),
                expectedSize = 13L,
                overwriteExisting = true
            )
        }
        assertArrayEquals(original, backingFileBytes("existing.txt"))
        assertEquals(listOf("existing.txt"), listBackingNames(""))

        // 2. Backup rename succeeds (#1), publish rename fails (#2) -> rolls back backup (#3) and deletes temp
        callProvider(TestDocumentsProvider.METHOD_RESET)
        seedFile("existing.txt", original)
        configureProvider(failSecondRename = true)
        val endpoint2 = newEndpoint()
        assertThrows(IOException::class.java) {
            endpoint2.writeFile(
                relativeDir = "",
                displayName = "existing.txt",
                mimeType = "text/plain",
                input = ByteArrayInputStream("replacement-2".toByteArray()),
                expectedSize = 13L,
                overwriteExisting = true
            )
        }
        assertArrayEquals(original, backingFileBytes("existing.txt"))
        assertEquals(listOf("existing.txt"), listBackingNames(""))
        val restoredItem = endpoint2.findChild("", "existing.txt")
        assertNotNull(restoredItem)
        assertArrayEquals(original, endpoint2.openInputStream(restoredItem!!).use { it.readBytes() })
    }

    @Test
    fun freshSafWriteFailureKeepsPeerFileAndCleansPrivateStage() {
        val peer = "peer version".toByteArray()
        val input = object : InputStream() {
            override fun read(): Int {
                assertFalse(backingFileExists("shared.txt"))
                seedFile("shared.txt", peer)
                throw IOException("Source read interrupted")
            }
        }
        assertThrows(IOException::class.java) {
            newEndpoint().writeFile("", "shared.txt", "text/plain", input, -1, false, true)
        }
        assertArrayEquals(peer, backingFileBytes("shared.txt"))
        assertEquals(listOf("shared.txt"), listBackingNames(""))
    }

    @Test
    fun failedDirectSafWriteLeavesReplacementAtPublicNameAndReportsItsLocation() {
        configureProvider(failRename = true, hideRenameFlag = true)
        val peer = "peer version".toByteArray()
        val input = object : InputStream() {
            override fun read(): Int {
                val uri = DocumentsContract.buildDocumentUriUsingTree(
                    TestDocumentsProvider.ROOT_TREE_URI,
                    getDocIdFor("shared.txt")
                )
                assertTrue(DocumentsContract.deleteDocument(context.contentResolver, uri))
                seedFile("shared.txt", peer)
                throw IOException("Source read interrupted")
            }
        }
        val failure = assertThrows(IOException::class.java) {
            newEndpoint("Test SAF").writeFile("", "shared.txt", "text/plain", input, -1, false, true)
        }
        assertTrue(failure.message.orEmpty().contains("Test SAF/shared.txt"))
        assertTrue(failure.message.orEmpty().contains("retained"))
        assertArrayEquals(peer, backingFileBytes("shared.txt"))
        assertEquals(listOf("shared.txt"), listBackingNames(""))
    }

    @Test
    fun rejectedAdvertisedRenamePublishesStagedBytesWithoutReplayingSource() {
        configureProvider(failRename = true)
        val bytes = "one-shot input".toByteArray()
        val input = object : ByteArrayInputStream(bytes) {
            override fun markSupported() = false
            override fun reset() = throw IOException("Source cannot be replayed")
        }
        val result = newEndpoint().writeFile("", "final.txt", "text/plain", input, bytes.size.toLong(), false, true)
        assertTrue(result.contentVerified)
        assertArrayEquals(bytes, backingFileBytes("final.txt"))
        assertEquals(listOf("final.txt"), listBackingNames(""))
    }

    @Test
    fun cleansUpPartialDocumentOnMidStreamErrorSizeMismatchAndWriteError() {
        val endpoint = newEndpoint()

        // 1. Mid-stream InputStream IOException
        val failingInput = object : InputStream() {
            private var count = 0
            override fun read(): Int {
                if (count++ < 16) return 0x41
                throw IOException("Simulated mid-stream read error")
            }
        }
        assertThrows(IOException::class.java) {
            endpoint.writeFile(
                relativeDir = "",
                displayName = "midstream.bin",
                mimeType = "application/octet-stream",
                input = failingInput,
                expectedSize = 100L,
                overwriteExisting = false
            )
        }
        assertFalse(backingFileExists("midstream.bin"))
        assertNull(endpoint.findChild("", "midstream.bin"))

        // 2. Expected byte size mismatch
        assertThrows(IOException::class.java) {
            endpoint.writeFile(
                relativeDir = "",
                displayName = "short.bin",
                mimeType = "application/octet-stream",
                input = ByteArrayInputStream(byteArrayOf(1, 2, 3)),
                expectedSize = 50L,
                overwriteExisting = false
            )
        }
        assertFalse(backingFileExists("short.bin"))
        assertNull(endpoint.findChild("", "short.bin"))

        // 3. Provider-side write/close pipe failure
        configureProvider(failWritePipe = true)
        assertThrows(IOException::class.java) {
            endpoint.writeFile(
                relativeDir = "",
                displayName = "pipefail.bin",
                mimeType = "application/octet-stream",
                input = ByteArrayInputStream(ByteArray(128) { 0x5A }),
                expectedSize = 128L,
                overwriteExisting = false
            )
        }
        assertFalse(backingFileExists("pipefail.bin"))
        assertNull(endpoint.findChild("", "pipefail.bin"))
    }

    @Test
    fun supportsUnicodeFilenamesLargeStreamingAndDeleteFile() {
        val endpoint = newEndpoint()
        // 150 KiB payload exercises multiple 64 KiB buffer chunks
        val payload = ByteArray(150 * 1024) { idx -> (idx % 251).toByte() }
        val unicodeName = "測試 (1).jpg"

        val written = endpoint.writeFile(
            relativeDir = "中文資料夾",
            displayName = unicodeName,
            mimeType = "image/jpeg",
            input = ByteArrayInputStream(payload),
            expectedSize = payload.size.toLong(),
            overwriteExisting = false
        )
        assertEquals(unicodeName, written.displayName)
        assertEquals("中文資料夾/$unicodeName", written.relativePath)
        assertEquals(payload.size.toLong(), written.bytesWritten)

        val item = endpoint.findChild("中文資料夾", unicodeName)
        assertNotNull(item)
        val readBack = endpoint.openInputStream(item!!).use { it.readBytes() }
        assertArrayEquals(payload, readBack)

        assertTrue(endpoint.deleteFile(item))
        assertFalse(backingFileExists("中文資料夾/$unicodeName"))
        assertNull(endpoint.findChild("中文資料夾", unicodeName))
    }

    @Test
    fun existsReturnsFalseForMissingRootAndDisplayNameFormatsCleanly() {
        val missingTreeUri = DocumentsContract.buildTreeDocumentUri(
            TestDocumentsProvider.AUTHORITY,
            "${TestDocumentsProvider.ROOT_DOC_ID}nonexistent"
        )
        val missingEndpoint = SafStorageEndpoint(context, missingTreeUri, "Missing")
        assertFalse(missingEndpoint.exists())

        val formatted = EndpointResolver.formatSafDisplayName(context, TestDocumentsProvider.ROOT_TREE_URI)
        assertTrue(formatted.isNotBlank())
        assertFalse(formatted.startsWith("content://"))
    }

    @Test
    fun overwriteRethrowsSecurityExceptionAndPreservesOriginalWithoutTempLeftovers() {
        val original = "do-not-delete".toByteArray()
        seedFile("protected.txt", original)
        configureProvider(failSecurityOnRename = true)

        val endpoint = newEndpoint()
        assertThrows(SecurityException::class.java) {
            endpoint.writeFile(
                relativeDir = "",
                displayName = "protected.txt",
                mimeType = "text/plain",
                input = ByteArrayInputStream("new".toByteArray()),
                expectedSize = 3L,
                overwriteExisting = true
            )
        }

        assertArrayEquals(original, backingFileBytes("protected.txt"))
        assertEquals(listOf("protected.txt"), listBackingNames(""))
    }

    @Test
    fun statFileQueriesFreshMetadataBypassingDirectoryCache() {
        val initialTime = 1_700_000_000_000L
        val updatedTime = 1_700_000_060_000L
        seedFile("live.txt", "v1".toByteArray(), lastModified = initialTime)

        val endpoint = newEndpoint()
        val cachedBefore = endpoint.findChild("", "live.txt")
        assertNotNull(cachedBefore)
        assertEquals(2L, cachedBefore!!.size)
        assertEquals(initialTime, cachedBefore.lastModified)

        // Mutate backing file externally (simulating another app editing the source during transfer)
        seedFile("live.txt", "v2-updated-payload".toByteArray(), lastModified = updatedTime)

        val fresh = endpoint.statFile(cachedBefore)
        assertNotNull(fresh)
        assertEquals(18L, fresh!!.size)
        assertEquals(updatedTime, fresh.lastModified)
    }

    @Test
    fun endpointResolverSelectsLocalOrSafAccordingToUriAndPermissions() {
        val legacyRule = RuleEntity(
            name = "Legacy",
            sourcePath = "/storage/emulated/0/Download",
            destinationPath = "/storage/emulated/0/Pictures"
        )
        assertFalse(EndpointResolver.resolveSource(context, legacyRule).isSafBacked)
        assertFalse(EndpointResolver.resolveDestination(context, legacyRule).isSafBacked)

        val nonPrimaryRule = RuleEntity(
            name = "SAF Remote",
            sourcePath = "Test SAF",
            destinationPath = "Test SAF",
            sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
            destinationUri = TestDocumentsProvider.ROOT_TREE_URI.toString()
        )
        assertTrue(EndpointResolver.resolveSource(context, nonPrimaryRule).isSafBacked)
        assertTrue(EndpointResolver.resolveDestination(context, nonPrimaryRule).isSafBacked)

        val primaryUri = "content://com.android.externalstorage.documents/tree/primary%3ADownload"
        val primaryRule = RuleEntity(
            name = "Primary SAF",
            sourcePath = "/storage/emulated/0/Download",
            destinationPath = "/storage/emulated/0/Pictures",
            sourceUri = primaryUri,
            destinationUri = primaryUri
        )
        val resolvedPrimary = EndpointResolver.resolveSource(context, primaryRule)
        assertEquals(!PermissionHelper.hasAllFilesAccess(context), resolvedPrimary.isSafBacked)
    }

    @Test
    fun overwriteAbortsAndPreservesBackupWhenProviderAutoRenamesCollision() {
        val original = "old-backup-content".toByteArray()
        val thirdParty = "third-party-raced-file".toByteArray()
        seedFile("existing.txt", original)
        configureProvider(
            simulateConcurrentCreateOnSecondRename = true,
            concurrentContent = thirdParty
        )

        val endpoint = newEndpoint()
        val thrown = assertThrows(IOException::class.java) {
            endpoint.writeFile(
                relativeDir = "",
                displayName = "existing.txt",
                mimeType = "text/plain",
                input = ByteArrayInputStream("new-replacement".toByteArray()),
                expectedSize = 15L,
                overwriteExisting = true
            )
        }

        val msg = thrown.message.orEmpty()
        assertTrue("Expected collision name in error: $msg", msg.contains("existing (1).txt"))
        assertTrue("Expected backup path in error: $msg", msg.contains(BACKUP_FILE_PREFIX))

        // Third-party file at original path is untouched
        assertArrayEquals(thirdParty, backingFileBytes("existing.txt"))
        // A second writer replaced the provider-selected sibling before the URI was returned.
        assertArrayEquals("peer at numbered path".toByteArray(), backingFileBytes("existing (1).txt"))
        // Backup copy holding the old original content MUST still exist
        val names = listBackingNames("")
        val backupFiles = names.filter { it.startsWith(BACKUP_FILE_PREFIX) }
        assertEquals("Expected exactly one preserved backup file, found: $names", 1, backupFiles.size)
        assertArrayEquals(original, backingFileBytes(backupFiles.single()))
        assertTrue("Error message must reference actual backup filename", msg.contains(backupFiles.single()))
    }

    @Test
    fun overwriteReportsExactBackupPathWhenBothPublishAndRestoreFail() {
        val original = "precious-original-data".toByteArray()
        seedFile("sub/existing.txt", original)
        configureProvider(failRenameAfterFirst = true)

        val endpoint = newEndpoint("Test SAF")
        val thrown = assertThrows(IOException::class.java) {
            endpoint.writeFile(
                relativeDir = "sub",
                displayName = "existing.txt",
                mimeType = "text/plain",
                input = ByteArrayInputStream("replacement".toByteArray()),
                expectedSize = 11L,
                overwriteExisting = true
            )
        }

        val msg = thrown.message.orEmpty()
        assertFalse("Must NOT falsely claim original file was restored: $msg", msg.contains("original file restored"))
        assertTrue("Must state restore failed: $msg", msg.contains("failed to restore original file"))

        val names = listBackingNames("sub")
        val backupFiles = names.filter { it.startsWith(BACKUP_FILE_PREFIX) }
        val tempFiles = names.filter { it.startsWith(TEMP_FILE_PREFIX) }
        assertEquals("Expected temp file to be cleaned up, found: $names", 0, tempFiles.size)
        assertEquals("Expected backup file to remain intact, found: $names", 1, backupFiles.size)
        assertFalse(backingFileExists("sub/existing.txt"))
        assertArrayEquals(original, backingFileBytes("sub/${backupFiles.single()}"))

        val expectedBackupDisplayPath = "Test SAF/sub/${backupFiles.single()}"
        assertTrue(
            "Error message must include full backup display path '$expectedBackupDisplayPath', got: $msg",
            msg.contains(expectedBackupDisplayPath)
        )
    }

    @Test
    fun opaqueIdSafOverlapBlocksRecursiveMoveInBothDirectionsAndPreservesFiles() = runBlocking {
        configureProvider(opaqueIds = true)
        seedFile("A/x.txt", "111".toByteArray())
        seedFile("A/sub/x.txt", "222".toByteArray())
        seedFile("B/other.txt", "333".toByteArray())

        val parentDocId = getDocIdFor("A")
        val subDocId = getDocIdFor("A/sub")
        val siblingDocId = getDocIdFor("B")

        // Verify IDs are truly opaque (no path hierarchy encoded)
        assertFalse(parentDocId.contains('/') || parentDocId.contains(':'))
        assertFalse(subDocId.contains('/') || subDocId.contains(':'))
        assertFalse(subDocId.startsWith(parentDocId))

        val parentTreeUri = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, parentDocId)
        val subTreeUri = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, subDocId)
        val siblingTreeUri = DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, siblingDocId)

        val parentEp = SafStorageEndpoint(context, parentTreeUri, "Opaque/A")
        val subEp = SafStorageEndpoint(context, subTreeUri, "Opaque/A/sub")
        val siblingEp = SafStorageEndpoint(context, siblingTreeUri, "Opaque/B")

        // 1. Provider enforces isChildDocument (findDocumentPath unsupported)
        assertNotNull(EndpointResolver.checkOverlapError(subEp, parentEp, includeSubfolders = true))
        assertNotNull(EndpointResolver.checkOverlapError(parentEp, subEp, includeSubfolders = true))
        assertNull(EndpointResolver.checkOverlapError(subEp, parentEp, includeSubfolders = false))
        assertNull(EndpointResolver.checkOverlapError(subEp, siblingEp, includeSubfolders = true))

        // Context-based check used by UI RuleEditorScreen
        assertNotNull(
            EndpointResolver.checkOverlapError(
                context = context,
                sourcePath = "Opaque/A/sub",
                sourceUri = subTreeUri.toString(),
                destPath = "Opaque/A",
                destUri = parentTreeUri.toString(),
                includeSubfolders = true
            )
        )
        assertNull(
            EndpointResolver.checkOverlapError(
                context = context,
                sourcePath = "Opaque/A/sub",
                sourceUri = subTreeUri.toString(),
                destPath = "Opaque/B",
                destUri = siblingTreeUri.toString(),
                includeSubfolders = true
            )
        )

        // Execute real RuleExecutor moving A/sub -> A recursively: must abort and keep 111 and 222 intact
        val noopStore = object : RuleExecutionStore {
            override suspend fun hasCopiedRecord(ruleId: Long, sourceKey: String, fileSize: Long, lastModified: Long) = false
            override suspend fun recordCopied(ruleId: Long, sourceKey: String, fileSize: Long, lastModified: Long, copiedAt: Long) = Unit
            override suspend fun getLatestLogForRule(ruleId: Long): MoveLogEntity? = null
            override suspend fun saveMoveResult(
                rule: RuleEntity,
                sourceFilePath: String,
                destinationFilePath: String,
                status: MoveStatus,
                error: String?,
                transferMode: TransferMode
            ) = Unit
        }
        val executor = RuleExecutor(
            store = noopStore,
            endpointFactory = { subEp to parentEp },
            isWifiConnected = { true }
        )
        val rule = RuleEntity(
            id = 500L,
            name = "Opaque Reverse Overlap",
            sourcePath = "Opaque/A/sub",
            sourceUri = subTreeUri.toString(),
            destinationPath = "Opaque/A",
            destinationUri = parentTreeUri.toString(),
            fileTypeFilter = FileTypeFilter.ALL,
            transferMode = TransferMode.MOVE,
            includeSubfolders = true,
            conflictPolicy = ConflictPolicy.OVERWRITE
        )
        val runResult = executor.executeRule(rule)
        assertNotNull(runResult.error)
        assertEquals(0, runResult.transferred)
        assertArrayEquals("111".toByteArray(), backingFileBytes("A/x.txt"))
        assertArrayEquals("222".toByteArray(), backingFileBytes("A/sub/x.txt"))

        // 2. Permissive isChildDocument (returns true both ways) -> BFS fallback catches overlap without false positives
        configureProvider(permissiveIsChild = true, supportFindPath = false)
        assertNotNull(EndpointResolver.checkOverlapError(subEp, parentEp, includeSubfolders = true))
        assertNotNull(EndpointResolver.checkOverlapError(parentEp, subEp, includeSubfolders = true))
        assertNull(EndpointResolver.checkOverlapError(subEp, siblingEp, includeSubfolders = true))

        // 3. findDocumentPath enabled -> exact path detection catches overlap and allows unrelated sibling
        configureProvider(permissiveIsChild = false, supportFindPath = true)
        assertNotNull(EndpointResolver.checkOverlapError(subEp, parentEp, includeSubfolders = true))
        assertNotNull(EndpointResolver.checkOverlapError(parentEp, subEp, includeSubfolders = true))
        assertNull(EndpointResolver.checkOverlapError(subEp, siblingEp, includeSubfolders = true))
    }

    @Test
    fun opaqueIdSafOverlapBlocksEvenWhenIsChildDocumentAlwaysReturnsFalse() {
        configureProvider(opaqueIds = true, denyIsChild = true, supportFindPath = false)
        seedFile("A/x.txt", "111".toByteArray())
        seedFile("A/sub/x.txt", "222".toByteArray())
        seedFile("A/mid/deep/y.txt", "333".toByteArray())
        seedFile("B/other.txt", "444".toByteArray())

        val parentDocId = getDocIdFor("A")
        val subDocId = getDocIdFor("A/sub")
        val deepDocId = getDocIdFor("A/mid/deep")
        val siblingDocId = getDocIdFor("B")

        val parentEp = SafStorageEndpoint(
            context,
            DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, parentDocId),
            "Opaque/A"
        )
        val subEp = SafStorageEndpoint(
            context,
            DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, subDocId),
            "Opaque/A/sub"
        )
        val deepEp = SafStorageEndpoint(
            context,
            DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, deepDocId),
            "Opaque/A/mid/deep"
        )
        val siblingEp = SafStorageEndpoint(
            context,
            DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, siblingDocId),
            "Opaque/B"
        )

        // Direct child detected via walk even when isChildDocument returns false for both directions
        assertNotNull(EndpointResolver.checkOverlapError(subEp, parentEp, includeSubfolders = true))
        assertNotNull(EndpointResolver.checkOverlapError(parentEp, subEp, includeSubfolders = true))

        // Deep child where walk cannot descend due to denyIsChild -> fails closed instead of allowing
        assertNotNull(EndpointResolver.checkOverlapError(deepEp, parentEp, includeSubfolders = true))
        assertNotNull(EndpointResolver.checkOverlapError(parentEp, deepEp, includeSubfolders = true))

        // Flat unrelated sibling B (no unreadable subdirs) -> allowed cleanly
        assertNull(EndpointResolver.checkOverlapError(subEp, siblingEp, includeSubfolders = true))
    }

    @Test
    fun overwriteSecurityExceptionAfterBackupIncludesPreservedBackupPath() {
        val original = "do-not-lose-on-sec".toByteArray()
        seedFile("sub/protected.txt", original)
        configureProvider(failSecurityOnSecondRename = true)

        val endpoint = newEndpoint("Test SAF")
        val thrown = assertThrows(SecurityException::class.java) {
            endpoint.writeFile(
                relativeDir = "sub",
                displayName = "protected.txt",
                mimeType = "text/plain",
                input = ByteArrayInputStream("replacement".toByteArray()),
                expectedSize = 11L,
                overwriteExisting = true
            )
        }

        val names = listBackingNames("sub")
        val backupFiles = names.filter { it.startsWith(BACKUP_FILE_PREFIX) }
        assertEquals("Expected preserved backup file, found: $names", 1, backupFiles.size)
        assertArrayEquals(original, backingFileBytes("sub/${backupFiles.single()}"))

        val expectedBackupPath = "Test SAF/sub/${backupFiles.single()}"
        val msg = thrown.message.orEmpty()
        assertTrue(
            "SecurityException message must include preserved backup path '$expectedBackupPath', got: $msg",
            msg.contains(expectedBackupPath)
        )
    }

    @Test
    fun overwriteSupportsValidLongAsciiAndUnicodeFilenamesWithoutNameTooLong() {
        val longAsciiName = "a".repeat(236) + ".txt" // 240 UTF-8 bytes
        val longCjkName = "長檔名測試".repeat(15) + ".txt" // 229 UTF-8 bytes
        assertTrue(longAsciiName.toByteArray(Charsets.UTF_8).size in 220..255)
        assertTrue(longCjkName.toByteArray(Charsets.UTF_8).size in 220..255)

        seedFile(longAsciiName, "old-ascii".toByteArray())
        seedFile(longCjkName, "old-cjk".toByteArray())

        val endpoint = newEndpoint()
        val newAscii = "new-ascii-content".toByteArray()
        val newCjk = "new-cjk-content".toByteArray()

        val writtenAscii = endpoint.writeFile(
            relativeDir = "",
            displayName = longAsciiName,
            mimeType = "text/plain",
            input = ByteArrayInputStream(newAscii),
            expectedSize = newAscii.size.toLong(),
            overwriteExisting = true
        )
        val writtenCjk = endpoint.writeFile(
            relativeDir = "",
            displayName = longCjkName,
            mimeType = "text/plain",
            input = ByteArrayInputStream(newCjk),
            expectedSize = newCjk.size.toLong(),
            overwriteExisting = true
        )

        assertEquals(longAsciiName, writtenAscii.displayName)
        assertEquals(longCjkName, writtenCjk.displayName)
        assertArrayEquals(newAscii, backingFileBytes(longAsciiName))
        assertArrayEquals(newCjk, backingFileBytes(longCjkName))

        val names = listBackingNames("")
        assertTrue("No temp leftovers expected: $names", names.none { it.startsWith(TEMP_FILE_PREFIX) })
        assertTrue("No backup leftovers expected: $names", names.none { it.startsWith(BACKUP_FILE_PREFIX) })
    }

    @Test
    fun safDuplicateDisplayNamesWithDistinctDocIdsAreBothCopiedWithoutDropping() = runBlocking {
        addVirtualDoc("vdoc-1", "dup.txt", "content-one".toByteArray(), lastModified = 1_700_000_000_000L)
        addVirtualDoc("vdoc-2", "dup.txt", "content-two".toByteArray(), lastModified = 1_700_000_000_000L)

        val safSrc = newEndpoint("Dup SAF")
        val listed = safSrc.listChildren("")
        assertEquals("Both duplicate-name SAF docs must be returned", 2, listed.size)

        val localDestDir = java.io.File(context.cacheDir, "dup_copy_dest_${System.nanoTime()}").apply { mkdirs() }
        try {
            val copied = mutableMapOf<Pair<Long, String>, Pair<Long, Long>>()
            val store = object : RuleExecutionStore {
                override suspend fun hasCopiedRecord(ruleId: Long, sourceKey: String, fileSize: Long, lastModified: Long): Boolean {
                    return copied[ruleId to sourceKey] == (fileSize to lastModified)
                }
                override suspend fun recordCopied(ruleId: Long, sourceKey: String, fileSize: Long, lastModified: Long, copiedAt: Long) {
                    copied[ruleId to sourceKey] = fileSize to lastModified
                }
                override suspend fun getLatestLogForRule(ruleId: Long): MoveLogEntity? = null
                override suspend fun saveMoveResult(
                    rule: RuleEntity,
                    sourceFilePath: String,
                    destinationFilePath: String,
                    status: MoveStatus,
                    error: String?,
                    transferMode: TransferMode
                ) = Unit
            }

            val executor = RuleExecutor(
                store = store,
                endpointFactory = { newEndpoint("Dup SAF") to LocalStorageEndpoint(localDestDir) },
                isWifiConnected = { true }
            )
            val rule = RuleEntity(
                id = 501L,
                name = "Copy Duplicate Names",
                sourcePath = "Dup SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                destinationPath = localDestDir.absolutePath,
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.COPY,
                conflictPolicy = ConflictPolicy.RENAME
            )

            val run1 = executor.executeRule(rule)
            assertNull(run1.error)
            assertEquals(2, run1.transferred)
            assertEquals(0, run1.failed)
            val destContents = setOf(
                String(localDestDir.resolve("dup.txt").readBytes()),
                String(localDestDir.resolve("dup (1).txt").readBytes())
            )
            assertEquals(setOf("content-one", "content-two"), destContents)

            // Second run skips both independently without creating dup (2).txt
            val run2 = executor.executeRule(rule)
            assertEquals(0, run2.transferred)
            assertEquals(2, run2.skipped)
            assertFalse(localDestDir.resolve("dup (2).txt").exists())
        } finally {
            localDestDir.deleteRecursively()
        }
    }

    @Test
    fun moveDuplicateNamedSafFilesWithOverwritePreservesBothContents() = runBlocking {
        addVirtualDoc("vdoc-move-1", "dup.txt", "one".toByteArray())
        addVirtualDoc("vdoc-move-2", "dup.txt", "two".toByteArray())

        val localDestDir = java.io.File(context.cacheDir, "dup_move_dest_${System.nanoTime()}").apply { mkdirs() }
        try {
            val noopStore = object : RuleExecutionStore {
                override suspend fun hasCopiedRecord(ruleId: Long, sourceKey: String, fileSize: Long, lastModified: Long) = false
                override suspend fun recordCopied(ruleId: Long, sourceKey: String, fileSize: Long, lastModified: Long, copiedAt: Long) = Unit
                override suspend fun getLatestLogForRule(ruleId: Long): MoveLogEntity? = null
                override suspend fun saveMoveResult(
                    rule: RuleEntity,
                    sourceFilePath: String,
                    destinationFilePath: String,
                    status: MoveStatus,
                    error: String?,
                    transferMode: TransferMode
                ) = Unit
            }
            val executor = RuleExecutor(
                store = noopStore,
                endpointFactory = { newEndpoint("Dup Move SAF") to LocalStorageEndpoint(localDestDir) },
                isWifiConnected = { true }
            )
            val rule = RuleEntity(
                id = 502L,
                name = "Move Duplicate Names Overwrite",
                sourcePath = "Dup Move SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                destinationPath = localDestDir.absolutePath,
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.MOVE,
                conflictPolicy = ConflictPolicy.OVERWRITE
            )

            val runResult = executor.executeRule(rule)
            assertNull(runResult.error)
            assertEquals(2, runResult.transferred)
            assertEquals(0, runResult.failed)

            val destFiles = localDestDir.listFiles()?.toList().orEmpty()
            assertEquals("Both duplicate-named source files must survive in destination", 2, destFiles.size)
            val destContents = destFiles.map { String(it.readBytes()) }.toSet()
            assertEquals(setOf("one", "two"), destContents)
            assertTrue("Both source SAF docs should be deleted after safe move", newEndpoint().listChildren("").isEmpty())
        } finally {
            localDestDir.deleteRecursively()
        }
    }

    @Test
    fun moveKeepsSafSourceWhenProviderDoesNotSupportStagedRename() = runBlocking {
        seedFile("doc.txt", "old1".toByteArray())
        configureProvider(failRename = true)

        val localDestDir = java.io.File(context.cacheDir, "norename_dest_${System.nanoTime()}").apply { mkdirs() }
        try {
            val logs = mutableListOf<String?>()
            val store = object : RuleExecutionStore {
                override suspend fun hasCopiedRecord(ruleId: Long, sourceKey: String, fileSize: Long, lastModified: Long) = false
                override suspend fun recordCopied(ruleId: Long, sourceKey: String, fileSize: Long, lastModified: Long, copiedAt: Long) = Unit
                override suspend fun getLatestLogForRule(ruleId: Long): MoveLogEntity? = null
                override suspend fun saveMoveResult(
                    rule: RuleEntity,
                    sourceFilePath: String,
                    destinationFilePath: String,
                    status: MoveStatus,
                    error: String?,
                    transferMode: TransferMode
                ) {
                    logs.add(error)
                }
            }
            val executor = RuleExecutor(
                store = store,
                endpointFactory = { newEndpoint("NoRename SAF") to LocalStorageEndpoint(localDestDir) },
                isWifiConnected = { true }
            )
            val rule = RuleEntity(
                id = 503L,
                name = "SAF Move Without Rename",
                sourcePath = "NoRename SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                destinationPath = localDestDir.absolutePath,
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.MOVE,
                conflictPolicy = ConflictPolicy.OVERWRITE
            )

            val runResult = executor.executeRule(rule)
            assertNull(runResult.error)
            assertEquals(0, runResult.transferred)
            assertEquals(1, runResult.failed)
            assertArrayEquals("old1".toByteArray(), localDestDir.resolve("doc.txt").readBytes())
            assertTrue("SAF source must NOT be deleted when rename is unsupported", backingFileExists("doc.txt"))
            assertEquals(0, getStats().getInt(TestDocumentsProvider.EXTRA_DELETE_COUNT))
            assertTrue(logs.any { it.orEmpty().contains("does not support safe staged deletion") })
        } finally {
            localDestDir.deleteRecursively()
        }
    }

    @Test
    fun moveLocalOpenFdWriterOnAndroidNeverLosesNewContent() = runBlocking {
        val localSrcDir = java.io.File(context.cacheDir, "openfd_src_${System.nanoTime()}").apply { mkdirs() }
        val srcFile = java.io.File(localSrcDir, "doc.txt").apply {
            writeBytes("old1".toByteArray())
            setLastModified(1_700_000_000_000L)
        }
        val writer = java.io.RandomAccessFile(srcFile, "rw")
        try {
            val delegate = LocalStorageEndpoint(localSrcDir)
            val openCount = java.util.concurrent.atomic.AtomicInteger(0)
            val wrappedSource = object : StorageEndpoint by delegate {
                override fun openInputStream(item: StorageItem): InputStream {
                    val stream = delegate.openInputStream(item)
                    if (openCount.incrementAndGet() == 2) {
                        return object : InputStream() {
                            override fun read(): Int = stream.read()
                            override fun read(b: ByteArray, off: Int, len: Int): Int = stream.read(b, off, len)
                            override fun close() {
                                stream.close()
                                writer.seek(0L)
                                writer.write("new2".toByteArray())
                                writer.setLength(4L)
                                writer.fd.sync()
                            }
                        }
                    }
                    return stream
                }
            }
            val noopStore = object : RuleExecutionStore {
                override suspend fun hasCopiedRecord(ruleId: Long, sourceKey: String, fileSize: Long, lastModified: Long) = false
                override suspend fun recordCopied(ruleId: Long, sourceKey: String, fileSize: Long, lastModified: Long, copiedAt: Long) = Unit
                override suspend fun getLatestLogForRule(ruleId: Long): MoveLogEntity? = null
                override suspend fun saveMoveResult(
                    rule: RuleEntity,
                    sourceFilePath: String,
                    destinationFilePath: String,
                    status: MoveStatus,
                    error: String?,
                    transferMode: TransferMode
                ) = Unit
            }
            val executor = RuleExecutor(
                store = noopStore,
                endpointFactory = { wrappedSource to newEndpoint("Dest SAF") },
                isWifiConnected = { true }
            )
            val rule = RuleEntity(
                id = 504L,
                name = "Android Open FD Guard",
                sourcePath = localSrcDir.absolutePath,
                destinationPath = "Dest SAF",
                destinationUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.MOVE,
                conflictPolicy = ConflictPolicy.OVERWRITE
            )

            val runResult = executor.executeRule(rule)
            assertNull(runResult.error)
            assertEquals(0, runResult.transferred)
            assertEquals(1, runResult.failed)
            assertArrayEquals("old1".toByteArray(), backingFileBytes("doc.txt"))

            writer.close()
            val surviving = localSrcDir.listFiles()?.toList().orEmpty()
            assertTrue(
                "new2 written via open fd must be preserved on disk, found: $surviving",
                surviving.any { it.isFile && it.readBytes().contentEquals("new2".toByteArray()) }
            )

            // Sub-case B: External app holds an open writable fd to doc2.txt BEFORE MOVE starts
            // and writes "later2" only AFTER MOVE attempts to delete it (verifying F_SETLEASE EAGAIN
            // on Android API 30+ rejects deletion while any external fd holds the inode open!).
            val srcFile2 = java.io.File(localSrcDir, "doc2.txt").apply {
                writeBytes("old1".toByteArray())
                setLastModified(1_700_000_000_000L)
            }
            val idleWriter = java.io.RandomAccessFile(srcFile2, "rw")
            try {
                val ep2 = LocalStorageEndpoint(localSrcDir)
                val item2 = ep2.findChild("", "doc2.txt")!!
                val staged2 = (ep2.stageForSafeDelete(item2) as DeleteStageResult.Staged).stagedItem
                val digestOld1 = java.security.MessageDigest.getInstance("SHA-256").digest("old1".toByteArray())
                val outcome2 = ep2.deleteStagedIfUnchanged(staged2, item2, 4L, digestOld1)
                assertTrue(
                    "Expected open external fd to trigger ModifiedOrBusy via F_SETLEASE, got: $outcome2",
                    outcome2 is SafeDeleteResult.ModifiedOrBusy
                )
                idleWriter.seek(0L)
                idleWriter.write("new2".toByteArray())
                idleWriter.fd.sync()
                idleWriter.close()
                assertArrayEquals("new2".toByteArray(), srcFile2.readBytes())
            } finally {
                try {
                    idleWriter.close()
                } catch (_: Exception) {
                }
            }
        } finally {
            try {
                writer.close()
            } catch (_: Exception) {
            }
            localSrcDir.deleteRecursively()
        }
    }

    @Test
    fun safOverlapWalkDetectsParentChildEvenWithDifferentColonPrefixes() {
        configureProvider(customPrefixOpaqueIds = true, denyIsChild = true, supportFindPath = false)
        seedFile("A/x.txt", "111".toByteArray())
        seedFile("A/sub/x.txt", "222".toByteArray())

        val parentDocId = getDocIdFor("A")
        val subDocId = getDocIdFor("A/sub")
        assertTrue("Expected colon prefix in parentDocId: $parentDocId", parentDocId.contains(':'))
        assertTrue("Expected colon prefix in subDocId: $subDocId", subDocId.contains(':'))
        assertFalse(
            "Expected distinct colon prefixes: $parentDocId vs $subDocId",
            parentDocId.substringBefore(':') == subDocId.substringBefore(':')
        )

        val parentEp = SafStorageEndpoint(
            context,
            DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, parentDocId),
            "Prefixed/A"
        )
        val subEp = SafStorageEndpoint(
            context,
            DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, subDocId),
            "Prefixed/A/sub"
        )

        assertNotNull(EndpointResolver.checkOverlapError(subEp, parentEp, includeSubfolders = true))
        assertNotNull(EndpointResolver.checkOverlapError(parentEp, subEp, includeSubfolders = true))
    }

    @Test
    fun safOverlapFailsClosedOnExtraLoadingAndDetectsAfterLoadingCompletes() {
        configureProvider(opaqueIds = true, denyIsChild = true, supportFindPath = false)
        seedFile("A/x.txt", "111".toByteArray())
        seedFile("A/sub/x.txt", "222".toByteArray())
        val parentDocId = getDocIdFor("A")
        val subDocId = getDocIdFor("A/sub")

        // 1. Provider keeps reporting EXTRA_LOADING=true -> never caches empty list and fails closed
        configureProvider(loadingForever = true)
        val parentLoadingEp = SafStorageEndpoint(
            context,
            DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, parentDocId),
            "Loading/A"
        )
        val subLoadingEp = SafStorageEndpoint(
            context,
            DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, subDocId),
            "Loading/A/sub"
        )
        assertNotNull(EndpointResolver.checkOverlapError(subLoadingEp, parentLoadingEp, includeSubfolders = true))
        assertThrows(SafStorageEndpoint.DirectoryLoadingException::class.java) {
            parentLoadingEp.listChildren("")
        }

        // 2. Provider finishes loading via notifyChange -> observer wakes up and detects actual overlap
        configureProvider(loadingForever = false, loadingOnceThenNotify = true)
        val parentNotifyEp = SafStorageEndpoint(
            context,
            DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, parentDocId),
            "Notify/A"
        )
        val subNotifyEp = SafStorageEndpoint(
            context,
            DocumentsContract.buildTreeDocumentUri(TestDocumentsProvider.AUTHORITY, subDocId),
            "Notify/A/sub"
        )
        val overlapError = EndpointResolver.checkOverlapError(subNotifyEp, parentNotifyEp, includeSubfolders = true)
        assertNotNull(overlapError)
        assertTrue(
            "Expected actual overlap detection after loading finished, got: $overlapError",
            overlapError.orEmpty().contains("inside the destination folder")
        )
    }

    @Test
    fun recursiveCopyPreservesAllFilesAcrossDuplicateNamedSafSubfolders() = runBlocking {
        addVirtualDir("vdir-album-1", "Album")
        addVirtualDir("vdir-album-2", "Album")
        addVirtualDoc("vdoc-in-1", "first.txt", "from-album-1".toByteArray(), parentDocId = "vdir-album-1")
        addVirtualDoc("vdoc-in-2", "second.txt", "from-album-2".toByteArray(), parentDocId = "vdir-album-2")

        val localDestDir = java.io.File(context.cacheDir, "dup_dir_copy_${System.nanoTime()}").apply { mkdirs() }
        try {
            val copied = mutableMapOf<Pair<Long, String>, Pair<Long, Long>>()
            val store = object : RuleExecutionStore {
                override suspend fun hasCopiedRecord(ruleId: Long, sourceKey: String, fileSize: Long, lastModified: Long): Boolean {
                    return copied[ruleId to sourceKey] == (fileSize to lastModified)
                }
                override suspend fun recordCopied(ruleId: Long, sourceKey: String, fileSize: Long, lastModified: Long, copiedAt: Long) {
                    copied[ruleId to sourceKey] = fileSize to lastModified
                }
                override suspend fun getLatestLogForRule(ruleId: Long): MoveLogEntity? = null
                override suspend fun saveMoveResult(
                    rule: RuleEntity,
                    sourceFilePath: String,
                    destinationFilePath: String,
                    status: MoveStatus,
                    error: String?,
                    transferMode: TransferMode
                ) = Unit
            }
            val executor = RuleExecutor(
                store = store,
                endpointFactory = { newEndpoint("Dup Dir SAF") to LocalStorageEndpoint(localDestDir) },
                isWifiConnected = { true }
            )
            val rule = RuleEntity(
                id = 505L,
                name = "Copy Duplicate Albums",
                sourcePath = "Dup Dir SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                destinationPath = localDestDir.absolutePath,
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.COPY,
                includeSubfolders = true,
                conflictPolicy = ConflictPolicy.RENAME
            )

            val runResult = executor.executeRule(rule)
            assertNull(runResult.error)
            assertEquals(2, runResult.transferred)
            assertEquals(0, runResult.failed)
            assertArrayEquals("from-album-1".toByteArray(), localDestDir.resolve("Album/first.txt").readBytes())
            assertArrayEquals("from-album-2".toByteArray(), localDestDir.resolve("Album/second.txt").readBytes())
        } finally {
            localDestDir.deleteRecursively()
        }
    }

    private fun newMemoryStore(recordedErrors: MutableList<String?>? = null): RuleExecutionStore =
        object : RuleExecutionStore {
            private val records = mutableMapOf<Pair<Long, String>, CopiedRecordEntity>()
            override suspend fun getCopiedRecord(ruleId: Long, sourceKey: String): CopiedRecordEntity? =
                records[ruleId to sourceKey]

            override suspend fun getCopiedRecordsForRule(ruleId: Long): List<CopiedRecordEntity> =
                records.values.filter { it.ruleId == ruleId }

            override suspend fun hasCopiedRecord(ruleId: Long, sourceKey: String, fileSize: Long, lastModified: Long): Boolean {
                val r = records[ruleId to sourceKey] ?: return false
                return r.fileSize == fileSize && r.lastModified == lastModified
            }

            override suspend fun recordCopied(ruleId: Long, sourceKey: String, fileSize: Long, lastModified: Long, copiedAt: Long) {
                recordCopied(ruleId, sourceKey, fileSize, lastModified, copiedAt, null, TransferMode.COPY)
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
                records[ruleId to sourceKey] = CopiedRecordEntity(
                    ruleId,
                    sourceKey,
                    fileSize,
                    lastModified,
                    copiedAt,
                    destName,
                    transferMode,
                    destDir
                )
            }

            override suspend fun deleteCopiedRecord(ruleId: Long, sourceKey: String) {
                records.remove(ruleId to sourceKey)
            }

            override suspend fun getLatestLogForRule(ruleId: Long): MoveLogEntity? = null
            override suspend fun saveMoveResult(
                rule: RuleEntity,
                sourceFilePath: String,
                destinationFilePath: String,
                status: MoveStatus,
                error: String?,
                transferMode: TransferMode
            ) {
                if (status == MoveStatus.FAILED) {
                    recordedErrors?.add(error)
                }
            }
        }

    @Test
    fun retryMoveAndCopyDuplicateNamedFilesNeverOverwritesEarlierFile() = runBlocking {
        // Part A: MOVE + OVERWRITE where second duplicate-named file temporarily fails delete on Run 1
        addVirtualDoc("vdoc-retry-A", "dup.txt", "content-A".toByteArray())
        addVirtualDoc("vdoc-retry-B", "dup.txt", "content-B".toByteArray())
        configureProvider(failDeleteDocId = "vdoc-retry-B")

        val moveDestDir = java.io.File(context.cacheDir, "retry_move_dup_${System.nanoTime()}").apply { mkdirs() }
        val copyDestDir = java.io.File(context.cacheDir, "retry_copy_dup_${System.nanoTime()}").apply { mkdirs() }
        try {
            val moveStore = newMemoryStore()
            val moveExecutor = RuleExecutor(
                store = moveStore,
                endpointFactory = { newEndpoint("Retry SAF") to LocalStorageEndpoint(moveDestDir) },
                isWifiConnected = { true }
            )
            val moveRule = RuleEntity(
                id = 510L,
                name = "Retry Move Dup Overwrite",
                sourcePath = "Retry SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                destinationPath = moveDestDir.absolutePath,
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.MOVE,
                conflictPolicy = ConflictPolicy.OVERWRITE
            )

            val run1 = moveExecutor.executeRule(moveRule)
            assertEquals(1, run1.transferred)
            assertEquals(1, run1.failed)
            assertEquals(
                setOf("content-A", "content-B"),
                moveDestDir.listFiles()?.map { String(it.readBytes()) }?.toSet()
            )

            // Retry after transient delete failure clears: must NOT overwrite content-A!
            configureProvider(failDeleteDocId = "")
            val run2 = moveExecutor.executeRule(moveRule)
            assertNull(run2.error)
            assertEquals(1, run2.transferred)
            assertEquals(0, run2.failed)
            assertTrue("Source should be empty after retry succeeds", newEndpoint().listChildren("").isEmpty())
            assertEquals(
                setOf("content-A", "content-B"),
                moveDestDir.listFiles()?.map { String(it.readBytes()) }?.toSet()
            )

            // Part B: COPY + OVERWRITE where only B updates before Run 2
            callProvider(TestDocumentsProvider.METHOD_RESET)
            addVirtualDoc("vdoc-copy-A", "dup.txt", "content-A".toByteArray(), lastModified = 1_700_000_000_000L)
            addVirtualDoc("vdoc-copy-B", "dup.txt", "content-B".toByteArray(), lastModified = 1_700_000_000_000L)

            val copyStore = newMemoryStore()
            val copyExecutor = RuleExecutor(
                store = copyStore,
                endpointFactory = { newEndpoint("Copy Retry SAF") to LocalStorageEndpoint(copyDestDir) },
                isWifiConnected = { true }
            )
            val copyRule = RuleEntity(
                id = 511L,
                name = "Retry Copy Dup Overwrite",
                sourcePath = "Copy Retry SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                destinationPath = copyDestDir.absolutePath,
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.COPY,
                conflictPolicy = ConflictPolicy.OVERWRITE
            )

            val copyRun1 = copyExecutor.executeRule(copyRule)
            assertEquals(2, copyRun1.transferred)
            assertEquals(
                setOf("content-A", "content-B"),
                copyDestDir.listFiles()?.map { String(it.readBytes()) }?.toSet()
            )

            // Update ONLY B, leave A untouched
            addVirtualDoc("vdoc-copy-B", "dup.txt", "content-B-v2".toByteArray(), lastModified = 1_700_000_050_000L)
            val copyRun2 = copyExecutor.executeRule(copyRule)
            assertEquals(1, copyRun2.transferred)
            assertEquals(1, copyRun2.skipped)
            assertEquals(
                "content-A must remain intact while content-B updates in its own slot",
                setOf("content-A", "content-B-v2"),
                copyDestDir.listFiles()?.map { String(it.readBytes()) }?.toSet()
            )
        } finally {
            moveDestDir.deleteRecursively()
            copyDestDir.deleteRecursively()
        }
    }

    @Test
    fun moveOverwriteThreeFilesWithPhotoAndPhoto1PreservesAllThree() = runBlocking {
        addVirtualDoc("vdoc-p1", "photo", "first".toByteArray())
        addVirtualDoc("vdoc-p2", "photo", "second".toByteArray())
        addVirtualDoc("vdoc-p3", "photo (1)", "third".toByteArray())

        val destDir = java.io.File(context.cacheDir, "three_photo_dest_${System.nanoTime()}").apply { mkdirs() }
        try {
            val executor = RuleExecutor(
                store = newMemoryStore(),
                endpointFactory = { newEndpoint("Three Photos SAF") to LocalStorageEndpoint(destDir) },
                isWifiConnected = { true }
            )
            val rule = RuleEntity(
                id = 512L,
                name = "Three Photos Overwrite",
                sourcePath = "Three Photos SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                destinationPath = destDir.absolutePath,
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.MOVE,
                conflictPolicy = ConflictPolicy.OVERWRITE
            )

            val result = executor.executeRule(rule)
            assertNull(result.error)
            assertEquals(3, result.transferred)
            assertEquals(0, result.failed)
            assertTrue(newEndpoint().listChildren("").isEmpty())
            val contents = destDir.listFiles()?.map { String(it.readBytes()) }?.toSet().orEmpty()
            assertEquals(setOf("first", "second", "third"), contents)
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    fun partialDocumentIsDeferredUntilProviderClearsFlagForCopyAndMove() = runBlocking {
        val name = "download.txt"
        val bytes = "readable but unfinished".toByteArray()
        seedFile(name, bytes)
        val docId = getDocIdFor(name)
        val docUri = DocumentsContract.buildDocumentUriUsingTree(TestDocumentsProvider.ROOT_TREE_URI, docId)
        val destDir = java.io.File(context.cacheDir, "partial_${System.nanoTime()}").apply { mkdirs() }
        try {
            for (mode in listOf(TransferMode.COPY, TransferMode.MOVE)) {
                markPartial(docId)
                val existing = destDir.resolve(name).apply { writeText("previous destination") }
                assertArrayEquals(bytes, context.contentResolver.openInputStream(docUri)!!.use { it.readBytes() })
                assertNotNull(newEndpoint().findUniqueChild("", name))
                val executor = RuleExecutor(newMemoryStore(), { newEndpoint() to LocalStorageEndpoint(destDir) }, { true })
                val rule = RuleEntity(name = "Download", sourcePath = "Test SAF",
                    sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(), destinationPath = destDir.absolutePath,
                    transferMode = mode, conflictPolicy = ConflictPolicy.OVERWRITE)

                val waiting = executor.executeRule(rule)
                assertNull(waiting.error)
                assertEquals(1, waiting.skipped)
                assertEquals(0, waiting.transferred)
                assertEquals(0, waiting.failed)
                assertArrayEquals(bytes, backingFileBytes(name))
                assertEquals("previous destination", existing.readText())

                markPartial(null)
                assertEquals(1, executor.executeRule(rule).transferred)
                assertArrayEquals(bytes, existing.readBytes())
                assertEquals(mode == TransferMode.COPY, backingFileExists(name))
            }
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    fun moveKeepsSourceWhenProviderMarksItPartialDuringRead() = runBlocking {
        val name = "changing.txt"
        val bytes = "unchanged bytes".toByteArray()
        seedFile(name, bytes)
        val docId = getDocIdFor(name)
        val destDir = java.io.File(context.cacheDir, "becomes_partial_${System.nanoTime()}").apply { mkdirs() }
        try {
            val rule = RuleEntity(name = "Download", sourcePath = "Test SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(), destinationPath = destDir.absolutePath,
                conflictPolicy = ConflictPolicy.OVERWRITE)
            for (partialId in listOf(docId, TestDocumentsProvider.ROOT_DOC_ID + DELETE_STAGING_PREFIX)) {
                markPartial(null)
                val delegate = newEndpoint()
                val source = object : StorageEndpoint by delegate {
                    override fun openInputStream(item: StorageItem): InputStream =
                        delegate.openInputStream(item).also { markPartial(partialId) }
                }
                val executor = RuleExecutor(newMemoryStore(), { source to LocalStorageEndpoint(destDir) }, { true })
                val result = executor.executeRule(rule)
                assertNull(result.error)
                assertEquals(0, result.transferred)
                assertEquals(1, result.failed)
                assertArrayEquals(bytes, backingFileBytes(name))
                assertArrayEquals(bytes, destDir.resolve(name).readBytes())
                assertEquals(listOf(name), listBackingNames())
            }
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    fun partialPublicationsRemainVisibleInTheDestinationCache() {
        val dest = newEndpoint()
        val bytes = "content".toByteArray()
        markPartial(TestDocumentsProvider.ROOT_DOC_ID)
        assertThrows(IOException::class.java) {
            dest.writeFile("", "verified.txt", "text/plain", bytes.inputStream(), bytes.size.toLong(), false, true)
        }
        assertEquals(true, dest.findChild("", "verified.txt")?.isPartial)

        dest.writeFile("", "copied.txt", "text/plain", bytes.inputStream(), bytes.size.toLong())
        assertEquals(true, dest.findChild("", "copied.txt")?.isPartial)
        dest.writeFile("", "copied.txt", "text/plain", bytes.inputStream(), bytes.size.toLong(), true)
        assertEquals(true, dest.findChild("", "copied.txt")?.isPartial)
    }

    @Test
    fun journalFailureBeforeEitherRenamePreservesOriginalAndCleansUp() = runBlocking {
        val name = "original.txt"
        val original = "old".toByteArray()
        seedFile(name, original)
        val source = context.cacheDir.resolve("journal-failure-" + System.nanoTime()).apply { check(mkdir()) }
        source.resolve(name).writeText("new")
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val repo = MoveTaskerRepository(db.ruleDao(), db.moveLogDao(), db.copiedRecordDao())
        val rule = RuleEntity(id = 1, name = "Backup", sourcePath = source.path, destinationPath = "Cloud",
            destinationUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
            transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.OVERWRITE)
        try {
            repo.insertRule(rule)
            for (failAt in 1..2) {
                var calls = 0
                val store = object : RuleExecutionStore by repo {
                    override fun saveOverwriteStage(stage: OverwriteStage) {
                        if (++calls == failAt) throw IOException("Cannot store recovery record")
                        repo.saveOverwriteStage(stage)
                    }
                }
                val executor = RuleExecutor(store, { LocalStorageEndpoint(source) to newEndpoint() }, { true })
                assertEquals(1, executor.executeRule(rule).failed)
                assertEquals(failAt, calls)
                assertEquals(if (failAt == 1) 0 else 2, getStats().getInt(TestDocumentsProvider.EXTRA_RENAME_COUNT))
                assertEquals(listOf(name), listBackingNames())
                assertArrayEquals(original, backingFileBytes(name))
                assertTrue(repo.overwriteStages(rule.id).isEmpty())
            }
        } finally {
            db.close()
            source.deleteRecursively()
        }
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    fun interruptedCopyBackupRemainsDiscoverableAfterRuleDeletion() = checkInterruptedCopy(deleteRule = true)

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    fun interruptedPartialOverwriteLeavesNoUntrackedBackup() = checkInterruptedCopy()

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    fun interruptedOverwriteTracksAdjustedProviderName() {
        callProvider(TestDocumentsProvider.METHOD_CONFIGURE, Bundle().apply {
            putBoolean(TestDocumentsProvider.EXTRA_ADJUST_BACKUP, true)
        })
        checkInterruptedCopy(adjustedName = true)
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    fun interruptedOverwriteStillBlocksAfterGainingLocalAccess() = checkInterruptedCopy(changeAccess = true)

    private fun checkInterruptedCopy(
        deleteRule: Boolean = false, adjustedName: Boolean = false, changeAccess: Boolean = false
    ) = runBlocking {
        val name = "shared.txt"
        val original = "previous version".toByteArray()
        val replacement = "new version".toByteArray()
        seedFile("album/$name", original)
        val docId = getDocIdFor("album/$name")
        val source = context.cacheDir.resolve("journal-source-" + System.nanoTime())
        val album = source.resolve("album").apply { check(mkdirs()) }
        album.resolve(name).writeBytes(replacement)
        val dbName = "interrupted-copy-" + System.nanoTime() + ".db"
        fun openDb() = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
        var db = openDb()
        val rule = RuleEntity(id = 1, name = "Backup", sourcePath = source.path, destinationPath = "Cloud",
            destinationUri = TestDocumentsProvider.ROOT_TREE_URI.toString(), includeSubfolders = true,
            transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.OVERWRITE)
        fun repository() = MoveTaskerRepository(db.ruleDao(), db.moveLogDao(), db.copiedRecordDao())
        try {
            repository().insertRule(rule)
            markPartial(docId)
            val dest = newEndpoint()
            val stopAfterWrite = object : StorageEndpoint by dest {
                override val canonicalIdentity = if (changeAccess)
                    "saf://com.android.externalstorage.documents/primary:Pictures/Out" else dest.canonicalIdentity

                override fun writeFile(relativeDir: String, displayName: String, mimeType: String,
                    input: InputStream, expectedSize: Long, overwriteExisting: Boolean, verifyAfterWrite: Boolean): WrittenFile {
                    val result = dest.writeFile(relativeDir, displayName, mimeType, input, expectedSize, overwriteExisting, verifyAfterWrite)
                    assertNotNull(result.retainedBackup)
                    throw kotlinx.coroutines.CancellationException("Stopped before committing the pending record")
                }
            }
            try {
                RuleExecutor(repository(), { LocalStorageEndpoint(source) to stopAfterWrite }, { true }).executeRule(rule)
                throw AssertionError("The interruption was not reached")
            } catch (e: kotlinx.coroutines.CancellationException) {
                assertEquals("Stopped before committing the pending record", e.message)
            }
            val backup = listBackingNames("album").single { it.startsWith(BACKUP_FILE_PREFIX) }
            if (adjustedName) assertTrue(backup.endsWith(".provider"))
            if (deleteRule) repository().deleteRule(rule)
            db.close()
            db = openDb()
            markPartial(null)
            val resumed = if (changeAccess) object : StorageEndpoint by newEndpoint() {
                override val canonicalIdentity = "/storage/emulated/0/Pictures/Out"
                override val isSafBacked = false
            } else newEndpoint()
            val executor = RuleExecutor(repository(), { LocalStorageEndpoint(source) to resumed }, { true })
            executor.recoverInterruptedMoves { LocalStorageEndpoint(source) }
            if (!deleteRule) {
                val retry = executor.executeRule(rule)
                assertEquals(retry.toString(), 1, retry.failed)
                assertEquals(0, retry.transferred)
                assertEquals(2, getStats().getInt(TestDocumentsProvider.EXTRA_RENAME_COUNT))
                val stage = db.copiedRecordDao().overwriteStages(rule.id).single()
                assertEquals(backup, stage.backupName)
                assertEquals(getDocIdFor("album/$backup"), stage.backupDocumentId)
            }
            assertArrayEquals(original, backingFileBytes("album/$backup"))
            assertArrayEquals(replacement, backingFileBytes("album/$name"))
            assertArrayEquals(replacement, album.resolve(name).readBytes())
            val warning = db.moveLogDao().getLatestLogForRule(rule.id)
            assertTrue("The recovery log must include the backup subfolder and filename: $warning",
                warning?.status == MoveStatus.FAILED && warning.destinationPath.endsWith("album/$backup"))
            if (!deleteRule) {
                // Simulate the user rescuing the backup. Only then can the rule run again.
                val endpoint = newEndpoint()
                val item = endpoint.findUniqueChild("album", backup)!!
                val uri = DocumentsContract.buildDocumentUriUsingTree(TestDocumentsProvider.ROOT_TREE_URI, item.nativeRef as String)
                assertNotNull(DocumentsContract.renameDocument(context.contentResolver, uri, "rescued.txt"))
                assertEquals(0, executor.executeRule(rule).failed)
                assertArrayEquals(original, backingFileBytes("album/rescued.txt"))
            }
            assertTrue(db.copiedRecordDao().overwriteStages(rule.id).isEmpty())
        } finally {
            db.close()
            context.deleteDatabase(dbName)
            source.deleteRecursively()
        }
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    fun partialCopyKeepsPreviousBackupUntilThePublishedBytesAreConfirmed() = runBlocking {
        val name = "cloud.txt"
        val before = "first backup".toByteArray()
        val after = "updated backup".toByteArray()
        seedFile(name, before)
        val publicId = getDocIdFor(name)
        val source = context.cacheDir.resolve("pending-upload-${System.nanoTime()}").apply { check(mkdir()) }
        source.resolve(name).writeBytes(after)
        val dbName = "pending-upload-${System.nanoTime()}.db"
        fun openDb() = Room.databaseBuilder(context, AppDatabase::class.java, dbName).build()
        var db = openDb()
        val rule = RuleEntity(id = 1, name = "Backup", sourcePath = source.path, destinationPath = "Cloud",
            destinationUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
            transferMode = TransferMode.COPY, conflictPolicy = ConflictPolicy.OVERWRITE)
        suspend fun scan() = RuleExecutor(
            MoveTaskerRepository(db.ruleDao(), db.moveLogDao(), db.copiedRecordDao()),
            { LocalStorageEndpoint(source) to newEndpoint() }, { true }
        ).executeRule(rule)
        try {
            db.ruleDao().insertRule(rule)
            markPartial(publicId)
            val first = scan()
            assertEquals(1, first.waitingForDestination)
            assertEquals(0, first.transferred)
            assertTrue(db.copiedRecordDao().overwriteStages(rule.id).isEmpty())
            val backup = listBackingNames().single { it.startsWith(BACKUP_FILE_PREFIX) }
            assertArrayEquals(before, backingFileBytes(backup))
            db.close()
            db = openDb()
            assertEquals(1, scan().waitingForDestination)
            assertEquals(setOf(name, backup), listBackingNames().toSet())
            assertTrue(source.resolve(name).delete())
            markPartial(null)
            assertEquals(1, scan().transferred)
            assertArrayEquals(after, backingFileBytes(name))
            assertEquals(listOf(name), listBackingNames())
            assertEquals(0, scan().transferred)
        } finally {
            db.close()
            context.deleteDatabase(dbName)
            source.deleteRecursively()
        }
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    fun moveRestoresStagedSourceMarkedPartialDuringFinalRead() = runBlocking {
        val name = "source.txt"
        val bytes = "still downloading".toByteArray()
        seedFile(name, bytes)
        markPartialOnRead(TestDocumentsProvider.ROOT_DOC_ID + DELETE_STAGING_PREFIX)
        val destDir = java.io.File(context.cacheDir, "staged_partial_${System.nanoTime()}").apply { mkdirs() }
        try {
            val executor = RuleExecutor(newMemoryStore(), { newEndpoint() to LocalStorageEndpoint(destDir) }, { true })
            val rule = RuleEntity(name = "Download", sourcePath = "Test SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(), destinationPath = destDir.absolutePath)
            assertEquals(1, executor.executeRule(rule).failed)
            assertEquals(listOf(name), listBackingNames())
            assertArrayEquals(bytes, backingFileBytes(name))
            assertArrayEquals(bytes, destDir.resolve(name).readBytes())
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    fun failedFinalStatusQueryRestoresSourceWithAndWithoutVerificationDescriptor() = runBlocking {
        val name = "active.txt"
        val bytes = "changing file".toByteArray()
        seedFile(name, bytes)
        val destDir = java.io.File(context.cacheDir, "failed_status_${System.nanoTime()}").apply { mkdirs() }
        try {
            val rule = RuleEntity(name = "Status", sourcePath = "Test SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(), destinationPath = destDir.absolutePath,
                conflictPolicy = ConflictPolicy.OVERWRITE)
            for (failOpen in listOf(false, true)) {
                val delegate = newEndpoint()
                val source = object : StorageEndpoint by delegate {
                    override fun deleteStagedIfUnchanged(
                        stagedItem: StorageItem, originalItem: StorageItem, expectedSize: Long, expectedSha256: ByteArray
                    ): SafeDeleteResult {
                        callProvider(TestDocumentsProvider.METHOD_CONFIGURE, Bundle().apply {
                            putString(TestDocumentsProvider.EXTRA_FAIL_NEXT_QUERY_ID, stagedItem.nativeRef as String)
                            if (failOpen) putString(TestDocumentsProvider.EXTRA_FAIL_READBACK_ON_NAME, stagedItem.name)
                        })
                        return delegate.deleteStagedIfUnchanged(stagedItem, originalItem, expectedSize, expectedSha256)
                    }
                }
                val executor = RuleExecutor(newMemoryStore(), { source to LocalStorageEndpoint(destDir) }, { true })
                assertEquals(1, executor.executeRule(rule).failed)
                assertEquals(listOf(name), listBackingNames())
                assertArrayEquals(bytes, backingFileBytes(name))
                assertArrayEquals(bytes, destDir.resolve(name).readBytes())
            }
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    fun overwriteDefersSourceMarkedPartialSinceListing() = runBlocking {
        val name = "source.txt"
        val bytes = "downloading".toByteArray()
        seedFile(name, bytes)
        val docId = getDocIdFor(name)
        val destDir = java.io.File(context.cacheDir, "overwrite_partial_${System.nanoTime()}").apply { mkdirs() }
        try {
            val existing = destDir.resolve(name).apply { writeText("earlier backup") }
            val delegate = LocalStorageEndpoint(destDir)
            val dest = object : StorageEndpoint by delegate {
                override fun findChild(relativeDir: String, displayName: String): StorageItem? =
                    delegate.findChild(relativeDir, displayName).also { markPartial(docId) }
            }
            val executor = RuleExecutor(newMemoryStore(), { newEndpoint() to dest }, { true })
            val rule = RuleEntity(name = "Download", sourcePath = "Test SAF", transferMode = TransferMode.COPY,
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(), destinationPath = destDir.absolutePath,
                conflictPolicy = ConflictPolicy.OVERWRITE)
            assertEquals(1, executor.executeRule(rule).skipped)
            assertEquals("earlier backup", existing.readText())
            assertArrayEquals(bytes, backingFileBytes(name))
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    fun moveCannotUseReadablePartialDestinationAsVerifiedBackup() = runBlocking {
        val name = "target.txt"
        val bytes = "original".toByteArray()
        val srcDir = java.io.File(context.cacheDir, "partial_target_${System.nanoTime()}").apply { mkdirs() }
        try {
            val original = srcDir.resolve(name).apply { writeBytes(bytes) }
            val errors = mutableListOf<String?>()
            val store = newMemoryStore(errors)
            val executor = RuleExecutor(store, { LocalStorageEndpoint(srcDir) to newEndpoint() }, { true })
            val rule = RuleEntity(
                name = "Verify backup", sourcePath = srcDir.absolutePath, destinationPath = "Test SAF",
                destinationUri = TestDocumentsProvider.ROOT_TREE_URI.toString(), conflictPolicy = ConflictPolicy.OVERWRITE
            )
            val docId = getDocIdFor(name)

            // Fresh publication, overwrite, and retrying a previously recorded MOVE must all keep the source.
            repeat(2) {
                markPartialOnRead(docId)
                assertEquals(1, executor.executeRule(rule).failed)
                assertTrue(errors.last().orEmpty().contains("incomplete"))
                assertArrayEquals(bytes, original.readBytes())
                assertArrayEquals(bytes, backingFileBytes(name))
            }
            store.recordCopied(rule.id, name, original.length(), original.lastModified(), 1L, name, TransferMode.MOVE, "")
            markPartialOnRead(docId)
            assertEquals(1, executor.executeRule(rule).failed)
            assertTrue(errors.last().orEmpty().contains("incomplete"))
            assertArrayEquals(bytes, original.readBytes())

            markPartial(null)
            assertEquals(1, executor.executeRule(rule).transferred)
            assertFalse(original.exists())
            assertArrayEquals(bytes, backingFileBytes(name))
        } finally {
            srcDir.deleteRecursively()
        }
    }

    @Test
    fun moveSafSourceOpenFdWriteBeforeDeleteIsDetectedAndPreserved() = runBlocking {
        // Note on Android/Linux SAF boundary: external SAF DocumentsProviders run under a different
        // UID from MoveTasker, so Linux generic_setlease returns EACCES for cross-UID open fds and
        // DocumentsContract offers no API to query external open writers. For writes that occur
        // BEFORE deleteDocument executes, SafStorageEndpoint's pre/post-delete open-fd SHA-256
        // verification detects the change and preserves the updated content without deleting it.
        seedFile("live.txt", "old1".toByteArray())
        val docUri = DocumentsContract.buildDocumentUriUsingTree(
            TestDocumentsProvider.ROOT_TREE_URI,
            "${TestDocumentsProvider.ROOT_DOC_ID}live.txt"
        )
        val writerPfd = context.contentResolver.openFileDescriptor(docUri, "rw")
        assertNotNull(writerPfd)

        val destDir = java.io.File(context.cacheDir, "saf_openfd_dest_${System.nanoTime()}").apply { mkdirs() }
        try {
            val delegate = newEndpoint("OpenFd SAF")
            val openCount = java.util.concurrent.atomic.AtomicInteger(0)
            val wrappedSource = object : StorageEndpoint by delegate {
                override fun openInputStream(item: StorageItem): InputStream {
                    val stream = delegate.openInputStream(item)
                    if (openCount.incrementAndGet() == 2) {
                        // Simulate external open-fd writer updating to "new2" right after
                        // RuleExecutor's SHA-256 pass and right before deleteStagedIfUnchanged.
                        return object : InputStream() {
                            override fun read(): Int = stream.read()
                            override fun read(b: ByteArray, off: Int, len: Int): Int = stream.read(b, off, len)
                            override fun close() {
                                stream.close()
                                java.io.FileOutputStream(writerPfd!!.fileDescriptor).let { fos ->
                                    fos.channel.position(0L)
                                    fos.write("new2".toByteArray())
                                    fos.flush()
                                    fos.fd.sync()
                                }
                            }
                        }
                    }
                    return stream
                }
            }
            val executor = RuleExecutor(
                store = newMemoryStore(),
                endpointFactory = { wrappedSource to LocalStorageEndpoint(destDir) },
                isWifiConnected = { true }
            )
            val rule = RuleEntity(
                id = 513L,
                name = "SAF Open Writable FD Move",
                sourcePath = "OpenFd SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                destinationPath = destDir.absolutePath,
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.MOVE,
                conflictPolicy = ConflictPolicy.OVERWRITE
            )

            val result = executor.executeRule(rule)
            assertNull(result.error)
            assertEquals(0, result.transferred)
            assertEquals(1, result.failed)
            assertArrayEquals("old1".toByteArray(), destDir.resolve("live.txt").readBytes())

            writerPfd!!.close()
            assertTrue("SAF source must be restored when modified before delete", backingFileExists("live.txt"))
            assertArrayEquals("new2".toByteArray(), backingFileBytes("live.txt"))
        } finally {
            try {
                writerPfd?.close()
            } catch (_: Exception) {
            }
            destDir.deleteRecursively()
        }
    }

    @Test
    fun moveSkipPolicyOnDuplicateNamedFilesMovesFirstAndKeepsSecondInSource() = runBlocking {
        addVirtualDoc("vdoc-skip-1", "photo.txt", "first".toByteArray())
        addVirtualDoc("vdoc-skip-2", "photo.txt", "second".toByteArray())

        val destDir = java.io.File(context.cacheDir, "dup_skip_dest_${System.nanoTime()}").apply { mkdirs() }
        try {
            val executor = RuleExecutor(
                store = newMemoryStore(),
                endpointFactory = { newEndpoint("Skip Dup SAF") to LocalStorageEndpoint(destDir) },
                isWifiConnected = { true }
            )
            val rule = RuleEntity(
                id = 514L,
                name = "Skip Duplicate Names",
                sourcePath = "Skip Dup SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                destinationPath = destDir.absolutePath,
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.MOVE,
                conflictPolicy = ConflictPolicy.SKIP
            )

            val result = executor.executeRule(rule)
            assertNull(result.error)
            assertEquals(1, result.transferred)
            assertEquals(1, result.skipped)
            assertEquals(0, result.failed)
            assertEquals(listOf("photo.txt"), destDir.list()?.toList().orEmpty())
            assertArrayEquals("first".toByteArray(), destDir.resolve("photo.txt").readBytes())

            val remainingSource = newEndpoint().listChildren("")
            assertEquals("Second duplicate file must remain untouched in source", 1, remainingSource.size)
            assertEquals("vdoc-skip-2", remainingSource.single().nativeRef)
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test
    fun moveRetryOnNonRenameableSafDoesNotCreateDuplicateCopies() = runBlocking {
        seedFile("record.txt", "same-content".toByteArray())
        configureProvider(failRename = true)

        val destDir = java.io.File(context.cacheDir, "norename_retry_dest_${System.nanoTime()}").apply { mkdirs() }
        try {
            val store = newMemoryStore()
            val executor = RuleExecutor(
                store = store,
                endpointFactory = { newEndpoint("NoRename Retry SAF") to LocalStorageEndpoint(destDir) },
                isWifiConnected = { true }
            )
            val rule = RuleEntity(
                id = 515L,
                name = "NoRename Scheduled Retry",
                sourcePath = "NoRename Retry SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                destinationPath = destDir.absolutePath,
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.MOVE,
                conflictPolicy = ConflictPolicy.RENAME
            )

            val run1 = executor.executeRule(rule)
            assertEquals(0, run1.transferred)
            assertEquals(1, run1.failed)
            assertEquals(listOf("record.txt"), destDir.list()?.toList().orEmpty())
            assertTrue(backingFileExists("record.txt"))

            // Second scheduled run with unchanged source: MUST NOT create record (1).txt!
            val run2 = executor.executeRule(rule)
            assertEquals(0, run2.transferred)
            assertEquals(1, run2.skipped)
            assertEquals(0, run2.failed)
            assertEquals(listOf("record.txt"), destDir.list()?.toList().orEmpty())
            assertTrue(backingFileExists("record.txt"))
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test
    fun firstMoveReadsBackPublishedSafDestAndRestoresOldBackupOnCorruptionOrUnreadable() = runBlocking {
        // Case A: Source=GOOD, Old Dest=PRIO, provider corrupts published bytes to BAD! (same 4 bytes)
        val localSrcDir = java.io.File(context.cacheDir, "verify_dest_src_${System.nanoTime()}").apply { mkdirs() }
        try {
            val srcFile = java.io.File(localSrcDir, "target.txt").apply {
                writeBytes("GOOD".toByteArray())
            }
            seedFile("target.txt", "PRIO".toByteArray())
            configureProvider(corruptPublishedBytes = "BAD!".toByteArray())

            val executor = RuleExecutor(
                store = newMemoryStore(),
                endpointFactory = { LocalStorageEndpoint(localSrcDir) to newEndpoint("Verify SAF") },
                isWifiConnected = { true }
            )
            val rule = RuleEntity(
                id = 520L,
                name = "First Move Corrupt Verify",
                sourcePath = localSrcDir.absolutePath,
                destinationPath = "Verify SAF",
                destinationUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.MOVE,
                conflictPolicy = ConflictPolicy.OVERWRITE
            )

            val resA = executor.executeRule(rule)
            assertEquals(0, resA.transferred)
            assertEquals(1, resA.failed)
            // Source GOOD must NOT be deleted, old destination PRIO must NOT be deleted (kept in
            // backup), and current live target.txt must not be blindly deleted on post-publish mismatch.
            assertTrue("Source GOOD must remain intact on corrupted destination", srcFile.exists())
            assertArrayEquals("GOOD".toByteArray(), srcFile.readBytes())
            val backupNames = listBackingNames("").filter { it.startsWith(BACKUP_FILE_PREFIX) }
            assertEquals("Old destination PRIO must be preserved in backup", 1, backupNames.size)
            assertArrayEquals("PRIO".toByteArray(), backingFileBytes(backupNames.single()))

            // Case B: New destination file becomes unreadable right after write
            callProvider(TestDocumentsProvider.METHOD_RESET)
            srcFile.delete()
            val freshSrc = java.io.File(localSrcDir, "fresh.txt").apply {
                writeBytes("GOOD".toByteArray())
            }
            configureProvider(failReadbackOnName = "fresh.txt")

            val resB = executor.executeRule(rule.copy(id = 521L))
            assertEquals(0, resB.transferred)
            assertEquals(1, resB.failed)
            assertTrue("Source GOOD must remain intact when published destination is unreadable", freshSrc.exists())
            assertArrayEquals("GOOD".toByteArray(), freshSrc.readBytes())
            // Published target is preserved rather than deleted because ownership cannot be confirmed.
            assertTrue("Published destination must not be deleted when read-back cannot verify ownership", backingFileExists("fresh.txt"))
        } finally {
            localSrcDir.deleteRecursively()
        }
    }

    @Test
    fun addingEarlierSortingDuplicateNamedFileDoesNotOverwriteExistingBackup() = runBlocking {
        // Run 1: Only Z (same.txt) exists -> backed up to dest/same.txt
        addVirtualDoc("vdoc-Z", "same.txt", "content-Z".toByteArray(), lastModified = 1_700_000_000_000L)
        val destDir = java.io.File(context.cacheDir, "claimed_dest_${System.nanoTime()}").apply { mkdirs() }
        try {
            val store = newMemoryStore()
            val executor = RuleExecutor(
                store = store,
                endpointFactory = { newEndpoint("Claimed SAF") to LocalStorageEndpoint(destDir) },
                isWifiConnected = { true }
            )
            val rule = RuleEntity(
                id = 522L,
                name = "Copy Claimed Reservation",
                sourcePath = "Claimed SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                destinationPath = destDir.absolutePath,
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.COPY,
                conflictPolicy = ConflictPolicy.OVERWRITE
            )

            val run1 = executor.executeRule(rule)
            assertEquals(1, run1.transferred)
            assertArrayEquals("content-Z".toByteArray(), destDir.resolve("same.txt").readBytes())

            // Now add A (also named same.txt) whose docId sorts BEFORE Z ("vdoc-A" < "vdoc-Z")
            addVirtualDoc("vdoc-A", "same.txt", "content-A".toByteArray(), lastModified = 1_700_000_010_000L)
            val run2 = executor.executeRule(rule)
            assertEquals(1, run2.transferred)
            assertEquals(1, run2.skipped)
            assertEquals(0, run2.failed)

            // Z's backup at same.txt MUST be preserved; A lands in same (1).txt!
            assertArrayEquals("content-Z".toByteArray(), destDir.resolve("same.txt").readBytes())
            assertArrayEquals("content-A".toByteArray(), destDir.resolve("same (1).txt").readBytes())
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test
    fun safRescueFailureDoesNotFalselyClaimModifiedSourceWasSaved() = runBlocking {
        seedFile("live.txt", "old1".toByteArray())
        configureProvider(
            mutateOnDeleteBytes = "new2".toByteArray(),
            failCreate = true
        )

        val destDir = java.io.File(context.cacheDir, "rescue_fail_dest_${System.nanoTime()}").apply { mkdirs() }
        try {
            val errors = mutableListOf<String?>()
            val executor = RuleExecutor(
                store = newMemoryStore(recordedErrors = errors),
                endpointFactory = { newEndpoint("RescueFail SAF") to LocalStorageEndpoint(destDir) },
                isWifiConnected = { true }
            )
            val rule = RuleEntity(
                id = 523L,
                name = "SAF Rescue Failure Reporting",
                sourcePath = "RescueFail SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                destinationPath = destDir.absolutePath,
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.MOVE,
                conflictPolicy = ConflictPolicy.OVERWRITE
            )

            val result = executor.executeRule(rule)
            assertEquals(0, result.transferred)
            assertEquals(1, result.failed)
            assertTrue("Source directory is empty because rescue create failed", listBackingNames("").isEmpty())
            assertArrayEquals("old1".toByteArray(), destDir.resolve("live.txt").readBytes())

            val err = errors.lastOrNull().orEmpty()
            assertFalse("Must NOT falsely claim modified source was kept at original path: $err", err.contains("kept modified source at"))
            assertTrue("Must honestly report rescue failed: $err", err.contains("rescue failed"))
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test
    fun moveSafDeleteSecurityExceptionAfterStagingReportsStagedPathWhenRestoreFails() = runBlocking {
        seedFile("secret.txt", "keep-me".toByteArray())
        configureProvider(
            failSecurityOnDelete = true,
            failSecurityOnSecondRename = true
        )

        val destDir = java.io.File(context.cacheDir, "saf_del_sec_${System.nanoTime()}").apply { mkdirs() }
        try {
            val executor = RuleExecutor(
                store = newMemoryStore(),
                endpointFactory = { newEndpoint("SecDel SAF") to LocalStorageEndpoint(destDir) },
                isWifiConnected = { true }
            )
            val rule = RuleEntity(
                id = 524L,
                name = "SAF Delete Security Staged",
                sourcePath = "SecDel SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                destinationPath = destDir.absolutePath,
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.MOVE,
                conflictPolicy = ConflictPolicy.OVERWRITE
            )

            val result = executor.executeRule(rule)
            assertNotNull(result.error)
            val stagedNames = listBackingNames("").filter { it.startsWith(DELETE_STAGING_PREFIX) }
            assertEquals("Expected staged source file to remain preserved", 1, stagedNames.size)
            assertArrayEquals("keep-me".toByteArray(), backingFileBytes(stagedNames.single()))
            assertTrue(
                "Error message must report preserved staged path '${stagedNames.single()}', got: ${result.error}",
                result.error.orEmpty().contains("SecDel SAF/${stagedNames.single()}")
            )
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test
    fun moveCaseDifferingPhotoNamesToAndroidSharedStoragePreservesBoth() = runBlocking {
        addVirtualDoc("vdoc-photo-upper", "Photo.jpg", "upper-photo-bytes".toByteArray())
        addVirtualDoc("vdoc-photo-lower", "photo.jpg", "lower-photo-bytes".toByteArray())

        val sharedBase = context.getExternalFilesDir(null)
            ?: throw AssertionError("External shared storage dir unavailable on emulator")
        val sharedDest = java.io.File(sharedBase, "case_collision_${System.nanoTime()}").apply { mkdirs() }
        try {
            // Confirm this Android shared storage directory is genuinely case-insensitive.
            val probeUpper = java.io.File(sharedDest, "CaseProbeA")
            val probeLower = java.io.File(sharedDest, "CaseProbea")
            assertTrue(probeUpper.createNewFile())
            val actuallyCaseInsensitive = probeLower.exists()
            probeUpper.delete()
            assertTrue("Expected Android shared storage to be case-insensitive", actuallyCaseInsensitive)

            val executor = RuleExecutor(
                store = newMemoryStore(),
                endpointFactory = { newEndpoint("Case SAF") to LocalStorageEndpoint(sharedDest) },
                isWifiConnected = { true }
            )
            val rule = RuleEntity(
                id = 525L,
                name = "Case Colliding Photos Shared Storage",
                sourcePath = "Case SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                destinationPath = sharedDest.absolutePath,
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.MOVE,
                conflictPolicy = ConflictPolicy.OVERWRITE
            )

            val result = executor.executeRule(rule)
            assertNull(result.error)
            assertEquals(2, result.transferred)
            assertEquals(0, result.failed)
            assertTrue("Both source SAF docs must be deleted after verified move", newEndpoint().listChildren("").isEmpty())

            val destFiles = sharedDest.listFiles()?.toList().orEmpty()
            assertEquals("Both Photo.jpg and photo.jpg must survive on case-insensitive shared storage", 2, destFiles.size)
            assertEquals(
                setOf("upper-photo-bytes", "lower-photo-bytes"),
                destFiles.map { String(it.readBytes()) }.toSet()
            )
        } finally {
            sharedDest.deleteRecursively()
        }
    }

    @Test
    fun safReadbackConflictPreservesThirdPartyFileOnBothFirstWriteAndOverwrite() = runBlocking {
        val localSrcDir = java.io.File(context.cacheDir, "saf_thirdparty_src_${System.nanoTime()}").apply { mkdirs() }
        try {
            // Part A: First-write path (overwriteExisting = false)
            val firstSrc = java.io.File(localSrcDir, "first.txt").apply {
                writeBytes("GOOD".toByteArray())
            }
            configureProvider(
                replaceOnReadbackName = "first.txt",
                replaceOnReadbackBytes = "THIRD-PARTY-1".toByteArray()
            )
            val errorsA = mutableListOf<String?>()
            val executorA = RuleExecutor(
                store = newMemoryStore(recordedErrors = errorsA),
                endpointFactory = { LocalStorageEndpoint(localSrcDir) to newEndpoint("Path SAF") },
                isWifiConnected = { true }
            )
            val ruleA = RuleEntity(
                id = 526L,
                name = "First Write Third-Party Guard",
                sourcePath = localSrcDir.absolutePath,
                destinationPath = "Path SAF",
                destinationUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.MOVE,
                conflictPolicy = ConflictPolicy.OVERWRITE
            )

            val resA = executorA.executeRule(ruleA)
            assertEquals(0, resA.transferred)
            assertEquals(1, resA.failed)
            assertTrue("Source must remain intact", firstSrc.exists())
            assertArrayEquals("GOOD".toByteArray(), firstSrc.readBytes())
            assertTrue("Third-party file at first.txt MUST NOT be deleted", backingFileExists("first.txt"))
            assertArrayEquals("THIRD-PARTY-1".toByteArray(), backingFileBytes("first.txt"))

            // Part B: Overwrite path (overwriteExisting = true)
            callProvider(TestDocumentsProvider.METHOD_RESET)
            firstSrc.delete()
            val overSrc = java.io.File(localSrcDir, "over.txt").apply {
                writeBytes("GOOD".toByteArray())
            }
            seedFile("over.txt", "PRIO".toByteArray())
            configureProvider(
                replaceOnReadbackName = "over.txt",
                replaceOnReadbackBytes = "THIRD-PARTY-2".toByteArray()
            )
            val errorsB = mutableListOf<String?>()
            val executorB = RuleExecutor(
                store = newMemoryStore(recordedErrors = errorsB),
                endpointFactory = { LocalStorageEndpoint(localSrcDir) to newEndpoint("Path SAF") },
                isWifiConnected = { true }
            )

            val resB = executorB.executeRule(ruleA.copy(id = 527L))
            assertEquals(0, resB.transferred)
            assertEquals(1, resB.failed)
            assertTrue("Source must remain intact", overSrc.exists())
            assertArrayEquals("GOOD".toByteArray(), overSrc.readBytes())
            assertTrue("Third-party file at over.txt MUST NOT be deleted", backingFileExists("over.txt"))
            assertArrayEquals("THIRD-PARTY-2".toByteArray(), backingFileBytes("over.txt"))
            val backups = listBackingNames("").filter { it.startsWith(BACKUP_FILE_PREFIX) }
            assertEquals("Previous PRIO version must remain preserved in backup", 1, backups.size)
            assertArrayEquals("PRIO".toByteArray(), backingFileBytes(backups.single()))
            assertTrue(
                "Error message must report preserved backup path",
                errorsB.lastOrNull().orEmpty().contains(backups.single())
            )
        } finally {
            localSrcDir.deleteRecursively()
        }
    }

    @Test
    fun localOverwritePreservesInPlaceEditsAndReplacementsAlongsidePreviousVersion() = runBlocking {
        val srcDir = java.io.File(context.cacheDir, "local_ver_src_${System.nanoTime()}").apply { mkdirs() }
        val dstDir = java.io.File(context.cacheDir, "local_ver_dst_${System.nanoTime()}").apply { mkdirs() }
        try {
            // An editor can change the published bytes while keeping the same inode.
            val srcFile = java.io.File(srcDir, "target.txt").apply { writeBytes("GOOD".toByteArray()) }
            val dstFile = java.io.File(dstDir, "target.txt").apply { writeBytes("PRIO".toByteArray()) }
            val inPlaceMutatingDest = object : LocalStorageEndpoint(dstDir) {
                override fun onBeforeVerifyPublishedTarget(targetFile: java.io.File) {
                    targetFile.writeBytes("BAD!".toByteArray())
                }
            }
            val executorA = RuleExecutor(
                store = newMemoryStore(),
                endpointFactory = { LocalStorageEndpoint(srcDir) to inPlaceMutatingDest },
                isWifiConnected = { true }
            )
            val rule = RuleEntity(
                id = 528L,
                name = "Local Overwrite Verify Rollback",
                sourcePath = srcDir.absolutePath,
                destinationPath = dstDir.absolutePath,
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.MOVE,
                conflictPolicy = ConflictPolicy.OVERWRITE
            )

            val resA = executorA.executeRule(rule)
            assertEquals(0, resA.transferred)
            assertEquals(1, resA.failed)
            assertTrue("Source GOOD must remain intact", srcFile.exists())
            assertArrayEquals("GOOD".toByteArray(), srcFile.readBytes())
            assertArrayEquals("BAD!".toByteArray(), dstFile.readBytes())
            val originalBackup = dstDir.listFiles().orEmpty().single { it.name.startsWith(BACKUP_FILE_PREFIX) }
            assertArrayEquals("PRIO".toByteArray(), originalBackup.readBytes())

            // Set up the independent atomic-replacement case with its own original destination.
            assertTrue(originalBackup.delete())
            dstFile.writeText("PRIO")

            // Part B: Third-party atomic replacement (different inode) after publish -> keeps third-party AND backup!
            val errorsB = mutableListOf<String?>()
            val replacingDest = object : LocalStorageEndpoint(dstDir) {
                override fun onBeforeVerifyPublishedTarget(targetFile: java.io.File) {
                    val thirdParty = java.io.File(dstDir, ".thirdparty.${System.nanoTime()}")
                    thirdParty.writeBytes("THIRD-PARTY".toByteArray())
                    java.nio.file.Files.move(
                        thirdParty.toPath(),
                        targetFile.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING
                    )
                }
            }
            val executorB = RuleExecutor(
                store = newMemoryStore(recordedErrors = errorsB),
                endpointFactory = { LocalStorageEndpoint(srcDir) to replacingDest },
                isWifiConnected = { true }
            )

            val resB = executorB.executeRule(rule.copy(id = 529L))
            assertEquals(0, resB.transferred)
            assertEquals(1, resB.failed)
            assertArrayEquals("GOOD".toByteArray(), srcFile.readBytes())
            assertArrayEquals("Third-party replacement MUST NOT be deleted", "THIRD-PARTY".toByteArray(), dstFile.readBytes())
            val backups = dstDir.listFiles().orEmpty().filter { it.name.startsWith(BACKUP_FILE_PREFIX) }
            assertEquals("Previous PRIO version must be preserved in backup", 1, backups.size)
            assertArrayEquals("PRIO".toByteArray(), backups.single().readBytes())
            assertTrue(errorsB.lastOrNull().orEmpty().contains(backups.single().name))
        } finally {
            srcDir.deleteRecursively()
            dstDir.deleteRecursively()
        }
    }

    @Test
    fun folderContainingHashIdPreservesExistingBackupWhenEarlierDuplicateAdded() = runBlocking {
        addVirtualDir("vdir-hash-1", "album#id=1")
        addVirtualDoc(
            docId = "vdoc-Z",
            displayName = "same.txt",
            content = "content-Z".toByteArray(),
            parentDocId = "vdir-hash-1",
            lastModified = 1_700_000_000_000L
        )
        val destDir = java.io.File(context.cacheDir, "hashid_dir_dest_${System.nanoTime()}").apply { mkdirs() }
        try {
            // Also verify legacy stores that do NOT persist destDir (leaving destDir = null)!
            val legacyRecords = mutableMapOf<Pair<Long, String>, CopiedRecordEntity>()
            val legacyStore = object : RuleExecutionStore {
                override suspend fun getCopiedRecord(ruleId: Long, sourceKey: String) = legacyRecords[ruleId to sourceKey]
                override suspend fun getCopiedRecordsForRule(ruleId: Long) = legacyRecords.values.filter { it.ruleId == ruleId }
                override suspend fun hasCopiedRecord(ruleId: Long, sourceKey: String, fileSize: Long, lastModified: Long): Boolean {
                    val r = legacyRecords[ruleId to sourceKey] ?: return false
                    return r.fileSize == fileSize && r.lastModified == lastModified
                }
                override suspend fun recordCopied(ruleId: Long, sourceKey: String, fileSize: Long, lastModified: Long, copiedAt: Long) {
                    recordCopied(ruleId, sourceKey, fileSize, lastModified, copiedAt, null, TransferMode.COPY)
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
                    legacyRecords[ruleId to sourceKey] = CopiedRecordEntity(
                        ruleId, sourceKey, fileSize, lastModified, copiedAt, destName, transferMode, destDir = null
                    )
                }
                override suspend fun getLatestLogForRule(ruleId: Long): MoveLogEntity? = null
                override suspend fun saveMoveResult(
                    rule: RuleEntity,
                    sourceFilePath: String,
                    destinationFilePath: String,
                    status: MoveStatus,
                    error: String?,
                    transferMode: TransferMode
                ) = Unit
            }

            val executor = RuleExecutor(
                store = legacyStore,
                endpointFactory = { newEndpoint("HashId SAF") to LocalStorageEndpoint(destDir) },
                isWifiConnected = { true }
            )
            val rule = RuleEntity(
                id = 530L,
                name = "HashId Subfolder Claim",
                sourcePath = "HashId SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                destinationPath = destDir.absolutePath,
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.COPY,
                includeSubfolders = true,
                conflictPolicy = ConflictPolicy.OVERWRITE
            )

            val run1 = executor.executeRule(rule)
            assertEquals(1, run1.transferred)
            assertArrayEquals("content-Z".toByteArray(), destDir.resolve("album#id=1/same.txt").readBytes())

            // Add earlier-sorting duplicate A inside album#id=1
            addVirtualDoc(
                docId = "vdoc-A",
                displayName = "same.txt",
                content = "content-A".toByteArray(),
                parentDocId = "vdir-hash-1",
                lastModified = 1_700_000_010_000L
            )
            val run2 = executor.executeRule(rule)
            assertEquals(1, run2.transferred)
            assertEquals(1, run2.skipped)
            assertEquals(0, run2.failed)
            assertArrayEquals("content-Z".toByteArray(), destDir.resolve("album#id=1/same.txt").readBytes())
            assertArrayEquals("content-A".toByteArray(), destDir.resolve("album#id=1/same (1).txt").readBytes())
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test
    fun copySkipCopiesNewDuplicateNamedFileWhenOldBackupAndSourceRemoved() = runBlocking {
        addVirtualDoc("vdoc-old-Z", "same.txt", "old-content".toByteArray(), lastModified = 1_700_000_000_000L)
        val destDir = java.io.File(context.cacheDir, "skip_empty_dest_${System.nanoTime()}").apply { mkdirs() }
        try {
            val store = newMemoryStore()
            val executor = RuleExecutor(
                store = store,
                endpointFactory = { newEndpoint("SkipEmpty SAF") to LocalStorageEndpoint(destDir) },
                isWifiConnected = { true }
            )
            val rule = RuleEntity(
                id = 531L,
                name = "Copy Skip After Backup Moved",
                sourcePath = "SkipEmpty SAF",
                sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
                destinationPath = destDir.absolutePath,
                fileTypeFilter = FileTypeFilter.ALL,
                transferMode = TransferMode.COPY,
                conflictPolicy = ConflictPolicy.SKIP
            )

            val run1 = executor.executeRule(rule)
            assertEquals(1, run1.transferred)
            assertArrayEquals("old-content".toByteArray(), destDir.resolve("same.txt").readBytes())

            // Move away destination backup, delete original source doc, add brand-new doc with same name
            assertTrue(destDir.resolve("same.txt").delete())
            val oldUri = DocumentsContract.buildDocumentUriUsingTree(TestDocumentsProvider.ROOT_TREE_URI, "vdoc-old-Z")
            assertTrue(DocumentsContract.deleteDocument(context.contentResolver, oldUri))
            addVirtualDoc("vdoc-new-X", "same.txt", "new-content".toByteArray(), lastModified = 1_700_000_020_000L)

            val run2 = executor.executeRule(rule)
            assertEquals("New file must be copied when destination directory is empty", 1, run2.transferred)
            assertEquals(0, run2.skipped)
            assertEquals(0, run2.failed)
            assertArrayEquals("new-content".toByteArray(), destDir.resolve("same.txt").readBytes())
        } finally {
            destDir.deleteRecursively()
        }
    }

    @Test
    fun incompleteSafListingsCannotAuthorizeDestinationWrites() {
        seedFile("photo.txt", "existing".toByteArray())
        for (fault in listOf("error", "missing-id")) {
            callProvider(TestDocumentsProvider.METHOD_CONFIGURE, Bundle().apply {
                putString(TestDocumentsProvider.EXTRA_LISTING_FAULT, fault)
            })
            val target = newEndpoint()
            assertThrows(IOException::class.java) { target.listChildren("") }
            assertThrows(IOException::class.java) {
                target.writeFile("", "photo.txt", "text/plain", "new".byteInputStream(), 3, true)
            }
            assertArrayEquals("existing".toByteArray(), backingFileBytes("photo.txt"))
        }
    }

    @Test
    fun ambiguousSafDestinationCannotResumeSourceDeletion() = runBlocking {
        val sourceDir = java.io.File(context.cacheDir, "resume-ambiguity-" + System.nanoTime()).apply { mkdirs() }
        try {
            val original = sourceDir.resolve("photo.txt").apply { writeText("GOOD") }
            addVirtualDoc("doc-a", "photo.txt", "GOOD".toByteArray())
            addVirtualDoc("doc-b", "photo.txt", "PEER".toByteArray())
            val store = newMemoryStore()
            val rule = RuleEntity(id = 615L, name = "Retry with ambiguous destination",
                sourcePath = sourceDir.absolutePath, destinationPath = "Test SAF",
                fileTypeFilter = FileTypeFilter.ALL, transferMode = TransferMode.MOVE,
                conflictPolicy = ConflictPolicy.SKIP)
            store.recordCopied(rule.id, "photo.txt", original.length(), original.lastModified(),
                1L, "photo.txt", TransferMode.MOVE, "")
            val executor = RuleExecutor(store, { LocalStorageEndpoint(sourceDir) to newEndpoint() }, { true })
            val result = executor.executeRule(rule)
            assertEquals(0, result.transferred)
            assertEquals(1, result.failed)
            assertEquals("GOOD", original.readText())
        } finally {
            sourceDir.deleteRecursively()
        }
    }

    @Test
    fun interruptedSafRenameRecoversFromPlannedNameBeforeProviderIdWasSaved() {
        seedFile("original.txt", "original".toByteArray())
        val source = newEndpoint()
        val original = requireNotNull(source.findChild("", "original.txt"))
        val stage = com.example.movetasker.data.entity.MoveSourceStage(1,
            buildSafeStagedName(DELETE_STAGING_PREFIX, original.name), "Test SAF",
            TestDocumentsProvider.ROOT_TREE_URI.toString(), source.canonicalIdentity, "key", original.relativePath,
            original.parentDocumentId, "destination")
        val staged = source.stageForSafeDelete(original, stage.requestedName) as DeleteStageResult.Staged
        seedFile("original.txt", "newer".toByteArray())
        val recovered = com.example.movetasker.util.restoreInterruptedStage(stage, newEndpoint())
        assertTrue(recovered.orEmpty().endsWith("original (1).txt"))
        assertArrayEquals("original".toByteArray(), backingFileBytes("original (1).txt"))
        assertArrayEquals("newer".toByteArray(), backingFileBytes("original.txt"))
        assertNull(newEndpoint().findChild("", staged.stagedItem.name))
    }

    @Test
    fun duplicateSafDirectoriesCannotSelectAnArbitraryDestination() {
        addVirtualDir("dir-a", "Album")
        addVirtualDir("dir-b", "Album")
        assertThrows(IOException::class.java) { newEndpoint().ensureDirectory("Album") }
    }

    @Test
    fun stagedSourceRecoveryReportsTheProviderReturnedSibling() {
        seedFile("original.txt", "original".toByteArray())
        configureProvider(simulateConcurrentCreateOnSecondRename = true, concurrentContent = "peer".toByteArray())
        val endpoint = newEndpoint("Test SAF")
        val original = requireNotNull(endpoint.findChild("", "original.txt"))
        val staged = endpoint.stageForSafeDelete(original) as DeleteStageResult.Staged
        val recovery = endpoint.restoreStagedDeleteWithLocation(staged.stagedItem, original)
        assertFalse(recovery.restored)
        assertEquals("Test SAF/original (1).txt", recovery.preservedLocation)
        assertArrayEquals("peer".toByteArray(), backingFileBytes("original.txt"))
        assertArrayEquals("original".toByteArray(), backingFileBytes("original (1).txt"))
        assertFalse(backingFileExists(staged.stagedItem.name))
    }

    @Test
    fun incompleteListingDuringRecoveryKeepsStagedSourceAndOccupiedName() {
        seedFile("original.txt", "original".toByteArray())
        val endpoint = newEndpoint()
        val original = requireNotNull(endpoint.findChild("", "original.txt"))
        val staged = endpoint.stageForSafeDelete(original) as DeleteStageResult.Staged
        seedFile("original.txt", "peer".toByteArray())
        callProvider(TestDocumentsProvider.METHOD_CONFIGURE, Bundle().apply {
            putString(TestDocumentsProvider.EXTRA_LISTING_FAULT, "error")
        })
        val recovery = endpoint.restoreStagedDeleteWithLocation(staged.stagedItem, original)
        assertFalse(recovery.restored)
        assertArrayEquals("peer".toByteArray(), backingFileBytes("original.txt"))
        assertArrayEquals("original".toByteArray(), backingFileBytes(staged.stagedItem.name))
    }

    @Test
    fun returningSafSourceKeepsTheNewOwnersBackupAfterDatabaseReopen() = runBlocking {
        val destination = java.io.File(context.cacheDir, "ownership-" + java.util.UUID.randomUUID()).apply { mkdirs() }
        val dbName = "ownership-" + java.util.UUID.randomUUID() + ".db"
        val rule = RuleEntity(id = 617L, name = "File ownership", sourcePath = "Test SAF",
            destinationPath = destination.path, sourceUri = TestDocumentsProvider.ROOT_TREE_URI.toString(),
            fileTypeFilter = FileTypeFilter.ALL, transferMode = TransferMode.COPY,
            conflictPolicy = ConflictPolicy.OVERWRITE)

        suspend fun copy(): Int {
            val database = androidx.room.Room.databaseBuilder(context,
                com.example.movetasker.data.local.AppDatabase::class.java, dbName).build()
            try {
                val store = com.example.movetasker.data.repository.MoveTaskerRepository(
                    database.ruleDao(), database.moveLogDao(), database.copiedRecordDao())
                if (store.getRuleById(rule.id) == null) store.insertRule(rule)
                return RuleExecutor(store, { newEndpoint() to LocalStorageEndpoint(destination) },
                    { true }).executeRule(rule).transferred
            } finally {
                database.close()
            }
        }

        try {
            addVirtualDoc("a", "same.txt", "old".toByteArray())
            assertEquals(1, copy())
            callProvider(TestDocumentsProvider.METHOD_RESET)
            assertTrue(destination.resolve("same.txt").delete())
            addVirtualDoc("b", "same.txt", "new owner".toByteArray())
            assertEquals(1, copy())
            addVirtualDoc("a", "same.txt", "returning".toByteArray())
            assertEquals(1, copy())
            assertEquals(setOf("new owner", "returning"), destination.listFiles().orEmpty().map { it.readText() }.toSet())
        } finally {
            context.deleteDatabase(dbName)
            destination.deleteRecursively()
        }
    }

    @Suppress("DEPRECATION")
    @Test
    fun destinationCaseProbeIsIgnoredByTheFileWatcher() {
        val destination = java.io.File(context.cacheDir, "probe-" + java.util.UUID.randomUUID()).apply { mkdirs() }
        val observed = java.util.concurrent.LinkedBlockingQueue<String>()
        val watcher = object : android.os.FileObserver(destination.path, android.os.FileObserver.CLOSE_WRITE) {
            override fun onEvent(event: Int, path: String?) {
                if (path != null && !path.startsWith(TEMP_FILE_PREFIX) &&
                    com.example.movetasker.service.FileWatchEventHelper.shouldTriggerTransfer(event)) {
                    observed.offer(path)
                }
            }
        }
        watcher.startWatching()
        try {
            LocalStorageEndpoint(destination).isCaseInsensitive()
            // The control event verifies the observer is active and is delivered after the probe.
            destination.resolve("control.txt").writeText("control")
            assertEquals("control.txt", observed.poll(3, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            watcher.stopWatching()
            destination.deleteRecursively()
        }
    }


    @Test
    fun localPublicationKeepsAFileCreatedAfterTheInitialExistenceCheck() {
        val dir = java.io.File(context.cacheDir, "publish-" + java.util.UUID.randomUUID()).apply { mkdirs() }
        try {
            val staged = dir.resolve("temp").apply { writeText("transfer") }
            val peer = dir.resolve("photo.txt")
            val target = object : java.io.File(peer.path) {
                override fun exists(): Boolean {
                    val present = super.exists()
                    if (!present) peer.writeText("other writer")
                    return present
                }
            }
            val endpoint = object : LocalStorageEndpoint(dir) {
                fun publish() = moveWithoutOverwrite(staged, target)
            }
            assertThrows(java.nio.file.FileAlreadyExistsException::class.java) { endpoint.publish() }
            assertEquals("other writer", peer.readText())
            assertEquals("transfer", staged.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

}
