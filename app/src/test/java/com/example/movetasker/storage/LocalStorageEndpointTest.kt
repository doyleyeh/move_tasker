package com.example.movetasker.storage

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

class LocalStorageEndpointTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun writeReadOverwriteAndDeleteWorkWithAtomicTempReplacement() {
        val root = tempFolder.newFolder("root")
        val endpoint = LocalStorageEndpoint(root)

        assertTrue(endpoint.exists())
        assertTrue(endpoint.supportsRealtimeWatch)
        assertFalse(endpoint.isSafBacked)
        assertEquals(root, endpoint.localRootDir)

        val initial = "hello world".toByteArray()
        val written = endpoint.writeFile(
            relativeDir = "a/b",
            displayName = "note.txt",
            mimeType = "text/plain",
            input = ByteArrayInputStream(initial),
            expectedSize = initial.size.toLong(),
            overwriteExisting = false
        )
        assertEquals("note.txt", written.displayName)
        assertEquals("a/b/note.txt", written.relativePath)
        assertEquals(initial.size.toLong(), written.bytesWritten)

        val found = endpoint.findChild("a/b", "note.txt")
        assertNotNull(found)
        val readBack = endpoint.openInputStream(found!!).use { it.readBytes() }
        assertArrayEquals(initial, readBack)

        // Overwrite replaces existing file and leaves no temp files behind
        val updated = "updated payload!".toByteArray()
        val overwritten = endpoint.writeFile(
            relativeDir = "a/b",
            displayName = "note.txt",
            mimeType = "text/plain",
            input = ByteArrayInputStream(updated),
            expectedSize = updated.size.toLong(),
            overwriteExisting = true
        )
        assertEquals(updated.size.toLong(), overwritten.bytesWritten)
        assertArrayEquals(updated, root.resolve("a/b/note.txt").readBytes())
        assertTrue(
            root.resolve("a/b").listFiles().orEmpty().none { it.name.startsWith(TEMP_FILE_PREFIX) }
        )

        assertTrue(endpoint.deleteFile(found))
        assertNull(endpoint.findChild("a/b", "note.txt"))
    }

    @Test
    fun cleansUpTempFileOnMidStreamFailureAndSizeMismatch() {
        val root = tempFolder.newFolder("root")
        val endpoint = LocalStorageEndpoint(root)

        val failingInput = object : InputStream() {
            private var count = 0
            override fun read(): Int {
                if (count++ < 4) return 'A'.code
                throw IOException("Simulated stream failure")
            }
        }

        assertThrows(IOException::class.java) {
            endpoint.writeFile(
                relativeDir = "sub",
                displayName = "broken.bin",
                mimeType = "application/octet-stream",
                input = failingInput,
                expectedSize = 100L,
                overwriteExisting = false
            )
        }
        assertFalse(root.resolve("sub/broken.bin").exists())
        assertTrue(
            root.resolve("sub").listFiles().orEmpty().none { it.name.startsWith(TEMP_FILE_PREFIX) }
        )

        // Size mismatch also cleans up temp file and preserves untouched target
        assertThrows(IOException::class.java) {
            endpoint.writeFile(
                relativeDir = "sub",
                displayName = "short.bin",
                mimeType = "application/octet-stream",
                input = ByteArrayInputStream(byteArrayOf(1, 2, 3)),
                expectedSize = 10L,
                overwriteExisting = false
            )
        }
        assertFalse(root.resolve("sub/short.bin").exists())
        assertTrue(
            root.resolve("sub").listFiles().orEmpty().none { it.name.startsWith(TEMP_FILE_PREFIX) }
        )
    }

    @Test
    fun tryFastLocalMoveRenamesWhenTargetAbsentAndReturnsNullWhenTargetExists() {
        val srcRoot = tempFolder.newFolder("src")
        val dstRoot = tempFolder.newFolder("dst")
        val srcFile = srcRoot.resolve("photo.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val dstEndpoint = LocalStorageEndpoint(dstRoot)

        val moved = dstEndpoint.tryFastLocalMove(srcFile, "2026", "photo.jpg")
        assertNotNull(moved)
        assertEquals("2026/photo.jpg", moved!!.relativePath)
        assertEquals(4L, moved.bytesWritten)
        assertFalse(srcFile.exists())
        assertTrue(dstRoot.resolve("2026/photo.jpg").exists())

        // Second file with same target name should return null (not clobber)
        val secondSrc = srcRoot.resolve("photo2.jpg").apply { writeBytes(byteArrayOf(9, 9)) }
        val blocked = dstEndpoint.tryFastLocalMove(secondSrc, "2026", "photo.jpg")
        assertNull(blocked)
        assertTrue(secondSrc.exists())
    }

    @Test
    fun rejectsPathTraversalAndInvalidEntryNamesAcrossOperations() {
        val parent = tempFolder.newFolder("sandbox_parent")
        val root = parent.resolve("root").apply { mkdirs() }
        val srcDir = tempFolder.newFolder("move_src")
        val srcFile = srcDir.resolve("sample.txt").apply { writeBytes("data".toByteArray()) }
        val endpoint = LocalStorageEndpoint(root)

        val invalidNames = listOf(
            "../evil.txt",
            "sub/file.txt",
            "a\\b.txt",
            ".",
            "..",
            "",
            "   ",
            "bad\u0000name.txt"
        )

        for (invalidName in invalidNames) {
            assertThrows("findChild should reject '$invalidName'", IllegalArgumentException::class.java) {
                endpoint.findChild("", invalidName)
            }
            assertThrows("writeFile should reject '$invalidName'", IllegalArgumentException::class.java) {
                endpoint.writeFile(
                    relativeDir = "",
                    displayName = invalidName,
                    mimeType = "text/plain",
                    input = ByteArrayInputStream("payload".toByteArray()),
                    expectedSize = 7L,
                    overwriteExisting = false
                )
            }
            assertThrows("tryFastLocalMove should reject '$invalidName'", IllegalArgumentException::class.java) {
                endpoint.tryFastLocalMove(srcFile, "", invalidName)
            }
        }

        assertTrue(srcFile.exists())
        assertFalse(parent.resolve("evil.txt").exists())
    }

    @Test
    fun writeFileRethrowsSecurityAndCancellationExceptionsDirectlyAfterCleanup() {
        val root = tempFolder.newFolder("rethrow_root")
        val endpoint = LocalStorageEndpoint(root)

        val securityStream = object : InputStream() {
            override fun read(): Int = throw SecurityException("Permission revoked mid-stream")
        }
        assertThrows(SecurityException::class.java) {
            endpoint.writeFile(
                relativeDir = "sub",
                displayName = "sec.bin",
                mimeType = "application/octet-stream",
                input = securityStream,
                expectedSize = 10L,
                overwriteExisting = false
            )
        }
        assertTrue(root.resolve("sub").listFiles().orEmpty().none { it.name.startsWith(TEMP_FILE_PREFIX) })

        val cancelStream = object : InputStream() {
            override fun read(): Int = throw CancellationException("Cancelled mid-stream")
        }
        assertThrows(CancellationException::class.java) {
            endpoint.writeFile(
                relativeDir = "sub",
                displayName = "cancel.bin",
                mimeType = "application/octet-stream",
                input = cancelStream,
                expectedSize = 10L,
                overwriteExisting = false
            )
        }
        assertTrue(root.resolve("sub").listFiles().orEmpty().none { it.name.startsWith(TEMP_FILE_PREFIX) })
    }

    @Test
    fun verifiedOverwritePreservesInPlaceEditAndPreviousFileWhenReadbackFails() {
        val root = tempFolder.newFolder("verify_overwrite_root")
        val target = root.resolve("doc.txt").apply { writeBytes("PRIO".toByteArray()) }
        val endpoint = object : LocalStorageEndpoint(root) {
            override fun onBeforeVerifyPublishedTarget(targetFile: java.io.File) {
                targetFile.writeBytes("BAD!".toByteArray())
            }
        }

        val err = assertThrows(IOException::class.java) {
            endpoint.writeFile(
                relativeDir = "",
                displayName = "doc.txt",
                mimeType = "text/plain",
                input = ByteArrayInputStream("GOOD".toByteArray()),
                expectedSize = 4L,
                overwriteExisting = true,
                verifyAfterWrite = true
            )
        }
        val backup = root.listFiles().orEmpty().single { it.name.startsWith(BACKUP_FILE_PREFIX) }
        assertTrue(err.message.orEmpty().contains(backup.absolutePath))
        assertArrayEquals("BAD!".toByteArray(), target.readBytes())
        assertArrayEquals("PRIO".toByteArray(), backup.readBytes())
        assertTrue(root.listFiles().orEmpty().none { it.name.startsWith(TEMP_FILE_PREFIX) })
    }

    @Test
    fun verifiedOverwriteRestoresOriginalWhenPublishedNameDisappears() {
        val root = tempFolder.newFolder("vanished")
        val target = root.resolve("doc.txt").apply { writeText("PRIO") }
        val endpoint = object : LocalStorageEndpoint(root) {
            override fun onBeforeVerifyPublishedTarget(targetFile: java.io.File) {
                assertTrue(targetFile.delete())
            }
        }
        val error = assertThrows(IOException::class.java) {
            endpoint.writeFile("", "doc.txt", "text/plain", "GOOD".byteInputStream(), 4, true, true)
        }
        assertTrue(error.message.orEmpty().contains("original destination restored"))
        assertEquals("PRIO", target.readText())
        assertEquals(listOf("doc.txt"), root.list().orEmpty().toList())
    }

    @Test
    fun peerCreatingInitiallyAbsentOverwriteTargetDuringCopyKeepsItsFile() {
        val root = tempFolder.newFolder("peer-create")
        val target = root.resolve("doc.txt")
        val payload = object : ByteArrayInputStream("GOOD".toByteArray()) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (!target.exists()) target.writeText("PEER")
                return super.read(buffer, offset, length)
            }
        }
        assertThrows(IOException::class.java) {
            LocalStorageEndpoint(root).writeFile("", "doc.txt", "text/plain", payload, 4, true, true)
        }
        assertEquals("PEER", target.readText())
        assertEquals(listOf("doc.txt"), root.list().orEmpty().toList())
    }

    @Test
    fun verifiedFirstWriteDoesNotDeletePublishedFileOnVerificationMismatch() {
        val root = tempFolder.newFolder("verify_first_root")
        val endpoint = object : LocalStorageEndpoint(root) {
            override fun onBeforeVerifyPublishedTarget(targetFile: java.io.File) {
                targetFile.writeBytes("THIRD-PARTY".toByteArray())
            }
        }

        val err = assertThrows(IOException::class.java) {
            endpoint.writeFile(
                relativeDir = "",
                displayName = "fresh.txt",
                mimeType = "text/plain",
                input = ByteArrayInputStream("GOOD".toByteArray()),
                expectedSize = 4L,
                overwriteExisting = false,
                verifyAfterWrite = true
            )
        }
        assertTrue(err.message.orEmpty().contains("kept current destination file"))
        val target = root.resolve("fresh.txt")
        assertTrue("Current destination file must not be deleted on verification conflict", target.exists())
        assertArrayEquals("THIRD-PARTY".toByteArray(), target.readBytes())
    }

    @Test
    fun exclusiveCopyFallbackPublishesVerifiedBytesAndRejectsLatePeer() {
        val root = tempFolder.newFolder("exclusive-copy")
        val target = root.resolve("result.bin")
        var injectPeer = false
        val endpoint = object : LocalStorageEndpoint(root) {
            override fun moveWithoutOverwrite(sourceFile: java.io.File, destFile: java.io.File) {
                if (injectPeer) destFile.writeText("PEER")
                throw java.nio.file.AtomicMoveNotSupportedException(sourceFile.path, destFile.path, "Test mount")
            }
        }
        val payload = ByteArray(3 * COPY_BUFFER_SIZE + 7) { it.toByte() }
        val written = endpoint.writeFile("", target.name, "", payload.inputStream(), payload.size.toLong(), false, true)
        assertTrue(written.contentVerified)
        assertArrayEquals(payload, target.readBytes())
        assertTrue(target.delete())
        injectPeer = true
        assertThrows(IOException::class.java) {
            endpoint.writeFile("", target.name, "", payload.inputStream(), payload.size.toLong(), false, true)
        }
        assertEquals("PEER", target.readText())
        assertEquals(listOf(target.name), root.list().orEmpty().toList())
    }
}
