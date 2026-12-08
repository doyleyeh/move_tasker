package com.example.movetasker.storage

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class LocalStorageBoundaryTest {
    @Test
    fun linkedDirectoryIsNeverUsedAsTheDestinationOfATransfer() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = Files.createTempDirectory(cache.toPath(), "rule-root").toFile()
        val shared = Files.createTempDirectory(cache.toPath(), "separate-folder").toFile()
        val link = root.resolve("Album")
        try {
            Files.createSymbolicLink(link.toPath(), shared.toPath())
            val endpoint = LocalStorageEndpoint(root)
            val source = root.resolve("source.txt").apply { writeText("source") }

            assertThrows(IOException::class.java) { endpoint.ensureDirectory("Album/nested") }
            assertThrows(IOException::class.java) { endpoint.findChild("Album", "photo.txt") }
            assertThrows(IOException::class.java) { endpoint.tryFastLocalMove(source, "Album", "photo.txt") }
            assertThrows(IOException::class.java) {
                endpoint.writeFile("Album", "photo.txt", "text/plain", "source".byteInputStream(), 6L, true, true)
            }
            assertEquals("source", source.readText())
            assertTrue(shared.listFiles()!!.isEmpty())
        } finally {
            Files.deleteIfExists(link.toPath())
            root.deleteRecursively()
            shared.deleteRecursively()
        }
    }

    @Test
    fun finalLinkReservesItsNameWithoutReadingOrOverwritingTheReferencedFile() {
        val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val root = Files.createTempDirectory(cache.toPath(), "rule-root").toFile()
        val referred = File.createTempFile("other-document", ".txt", cache).apply { writeText("existing") }
        val link = root.resolve("photo.txt")
        try {
            Files.createSymbolicLink(link.toPath(), referred.toPath())
            val endpoint = LocalStorageEndpoint(root)
            val entry = endpoint.findChild("", "photo.txt")!!
            assertTrue(endpoint.listChildren("").isEmpty())
            assertThrows(IOException::class.java) { endpoint.findUniqueChild("", "photo.txt") }
            assertThrows(IOException::class.java) { endpoint.openInputStream(entry).use { it.read() } }
            assertThrows(IOException::class.java) {
                endpoint.writeFile("", "photo.txt", "text/plain", "source".byteInputStream(), 6L, true, true)
            }
            assertEquals("existing", referred.readText())
            assertTrue(Files.isSymbolicLink(link.toPath()))
            assertTrue(referred.delete())
            assertFalse(link.exists())
            assertNotNull(endpoint.findChild("", "photo.txt"))
        } finally {
            Files.deleteIfExists(link.toPath())
            root.deleteRecursively()
            referred.delete()
        }
    }
}
