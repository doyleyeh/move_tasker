package com.example.movetasker.storage

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.accessibility.AccessibilityNodeInfo
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.movetasker.MainActivity
import com.example.movetasker.data.entity.ConflictPolicy
import com.example.movetasker.data.entity.FileTypeFilter
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.entity.TransferMode
import com.example.movetasker.data.local.AppDatabase
import com.example.movetasker.data.repository.MoveTaskerRepository
import com.example.movetasker.util.RuleExecutor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SystemSafTransferTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test
    fun moveWithOverwritePreservesBothGreekSigmaNames() = withSystemTree { tree, _, source ->
        source.resolve("σ.txt").writeText("sigma")
        source.resolve("ς.txt").writeText("final sigma")
        val result = move(source, tree, ConflictPolicy.OVERWRITE)
        val endpoint = SafStorageEndpoint(context, tree, "System SAF")
        val contents = endpoint.listChildren("").map { file ->
            endpoint.openInputStream(file).bufferedReader().use { it.readText() }
        }
        assertEquals(2, result.transferred)
        assertEquals(0, result.failed)
        assertTrue(source.listFiles().orEmpty().isEmpty())
        assertEquals(setOf("sigma", "final sigma"), contents.toSet())
    }

    @Test
    fun separateObservedMovesPreserveCaseCollisionsAndOverwriteEachSourcesOwnFile() =
        withSystemTree { tree, _, source ->
            val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
            try {
                val store = MoveTaskerRepository(database.ruleDao(), database.moveLogDao(), database.copiedRecordDao())
                val rule = RuleEntity(id = 1, name = "Observed photos", sourcePath = source.path,
                    destinationPath = "System SAF", destinationUri = tree.toString(),
                    transferMode = TransferMode.MOVE, conflictPolicy = ConflictPolicy.OVERWRITE)
                runBlocking { store.insertRule(rule) }
                fun moveOne(name: String, contents: String) {
                    source.resolve(name).writeText(contents)
                    val local = LocalStorageEndpoint(source)
                    val executor = RuleExecutor(store, { local to SafStorageEndpoint(context, tree, "System SAF") }, { true })
                    val result = runBlocking { executor.executeObservedFiles(rule, local.canonicalIdentity, setOf(name)) }
                    assertEquals(0, result.failed)
                    assertEquals(1, result.transferred)
                    assertTrue("MOVE must remove the source", !source.resolve(name).exists())
                }
                fun contentsByName(): Map<String, String> {
                    val destination = SafStorageEndpoint(context, tree, "System SAF")
                    return destination.listChildren("").associate { item ->
                        item.name to destination.openInputStream(item).bufferedReader().use { it.readText() }
                    }
                }

                moveOne("Photo.txt", "upper")
                moveOne("photo.txt", "lower")
                val originals = contentsByName()
                assertEquals(setOf("upper", "lower"), originals.values.toSet())
                assertEquals(2, originals.size)

                moveOne("Photo.txt", "upper updated")
                moveOne("photo.txt", "lower updated")
                assertEquals(originals.mapValues { (_, value) -> "$value updated" }, contentsByName())
            } finally {
                database.close()
            }
        }

    @Test
    fun skipKeepsSourceWhenExistingDirectorySpellingDiffers() = withSystemTree { tree, root, source ->
        val resolver = context.contentResolver
        val album = requireNotNull(DocumentsContract.createDocument(
            resolver, root, DocumentsContract.Document.MIME_TYPE_DIR, "Album"
        ))
        val existing = requireNotNull(DocumentsContract.createDocument(resolver, album, "text/plain", "photo.txt"))
        requireNotNull(resolver.openOutputStream(existing)).use { it.write("original".toByteArray()) }
        val photo = source.resolve("album/photo.txt")
        check(photo.parentFile!!.mkdirs())
        photo.writeText("new")
        val result = move(source, tree, ConflictPolicy.SKIP)
        assertEquals(0, result.transferred)
        assertEquals(1, result.skipped)
        assertEquals("new", photo.readText())
        assertEquals("original", requireNotNull(resolver.openInputStream(existing)).bufferedReader().use { it.readText() })
        assertEquals(listOf("Album"), SafStorageEndpoint(context, tree, "System SAF").listChildren("").map { it.name })
    }

    private fun move(source: File, tree: Uri, policy: ConflictPolicy) = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val store = MoveTaskerRepository(database.ruleDao(), database.moveLogDao(), database.copiedRecordDao())
            val rule = RuleEntity(id = 1, name = "System SAF", sourcePath = source.path, destinationPath = "System SAF",
                destinationUri = tree.toString(), fileTypeFilter = FileTypeFilter.ALL, transferMode = TransferMode.MOVE,
                conflictPolicy = policy, includeSubfolders = true)
            store.insertRule(rule)
            RuleExecutor(store, { LocalStorageEndpoint(source) to SafStorageEndpoint(context, tree, "System SAF") },
                { true }).executeRule(rule)
        } finally {
            database.close()
        }
    }

    private fun withSystemTree(block: (tree: Uri, root: Uri, source: File) -> Unit) {
        assumeTrue("Uses the system picker on a dedicated emulator",
            Build.MODEL.contains("sdk", ignoreCase = true) || Build.FINGERPRINT.contains("generic"))
        val name = "MoveTaskerTest-" + UUID.randomUUID()
        val folder = "/sdcard/Download/$name"
        val authority = "com.android.externalstorage.documents"
        val id = "primary:Download/$name"
        val tree = DocumentsContract.buildTreeDocumentUri(authority, id)
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, id)
        val source = File(context.cacheDir, name).apply { check(mkdirs()) }
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            shell("mkdir $folder")
            val picker = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri(authority, id))
            instrumentation.runOnMainSync { activity.startActivityForResult(picker, 9871) }
            clickPickerButton(name, false, "com.google.android.documentsui:id/action_menu_select",
                "com.android.documentsui:id/action_menu_select", "android:id/button1")
            clickPickerButton(name, true, "android:id/button1", "com.google.android.documentsui:id/allow",
                "com.android.documentsui:id/allow")
            waitUntil("the selected test folder's write grant") {
                context.checkUriPermission(root, android.os.Process.myPid(), android.os.Process.myUid(),
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
            }
            block(tree, root, source)
        } finally {
            instrumentation.runOnMainSync {
                activity.finishActivity(9871)
                activity.finish()
            }
            source.deleteRecursively()
            shell("rm -r $folder")
        }
    }

    private fun clickPickerButton(folder: String, confirm: Boolean, vararg ids: String) = waitUntil(ids.joinToString(" or ")) {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return@waitUntil false
        val owner = root.packageName?.toString()
        if (owner != "com.android.documentsui" && owner != "com.google.android.documentsui") return@waitUntil false
        if (root.findAccessibilityNodeInfosByText(folder).isEmpty()) return@waitUntil false
        ids.any { id ->
            // Android 14 uses button1 for both screens. Only the confirmation has a Cancel button.
            if (confirm && id == "android:id/button1" &&
                root.findAccessibilityNodeInfosByViewId("android:id/button2").isEmpty()) return@any false
            root.findAccessibilityNodeInfosByViewId(id).any { node ->
                node.isEnabled && node.isVisibleToUser && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
        }
    }

    private fun waitUntil(expected: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 15000
        while (!condition()) {
            check(SystemClock.uptimeMillis() < deadline) {
                "Timed out waiting for $expected. Active window: ${instrumentation.uiAutomation.rootInActiveWindow?.packageName}"
            }
            SystemClock.sleep(100)
        }
    }

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use {
            check(it.readBytes().isEmpty()) { "Could not prepare or clean up the test directory" }
        }
    }
}
