package com.example.movetasker.storage

import android.util.Log
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.entity.TransferMode
import com.example.movetasker.data.local.AppDatabase
import com.example.movetasker.data.repository.MoveTaskerRepository
import com.example.movetasker.util.RuleExecutor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ObservedFileIoTest {
    private class CountingSource(root: File) : LocalStorageEndpoint(root) {
        var directoriesListed = 0
        var entriesListed = 0
        var bytesRead = 0L
        val opened = mutableListOf<String>()

        override fun listChildren(relativeDir: String): List<StorageItem> {
            directoriesListed++
            return super.listChildren(relativeDir).also { entriesListed += it.size }
        }

        override fun openInputStream(item: StorageItem): InputStream {
            opened += item.relativePath
            return object : FilterInputStream(super.openInputStream(item)) {
                override fun read(): Int = super.read().also { if (it >= 0) bytesRead++ }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                    super.read(buffer, offset, length).also { if (it > 0) bytesRead += it }
            }
        }
    }

    @Test
    fun oneObservedFileDoesNotEnumerateOrReadItsSiblings() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(context.cacheDir, "observed-io-" + UUID.randomUUID())
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val folder = root.resolve("source")
            val payload = ByteArray(1024) { it.toByte() }
            val selected = "inbox/photo.jpg"
            folder.resolve("inbox").mkdirs()
            folder.resolve(selected).writeBytes(payload)
            folder.resolve("other").mkdirs()
            repeat(127) { folder.resolve("other/$it.jpg").writeBytes(payload) }
            val repository = MoveTaskerRepository(db.ruleDao(), db.moveLogDao(), db.copiedRecordDao())

            for (fullScan in listOf(true, false)) {
                val target = root.resolve(if (fullScan) "full" else "event")
                val source = CountingSource(folder)
                val rule = RuleEntity(
                    name = target.name,
                    sourcePath = folder.path,
                    destinationPath = target.path,
                    includeSubfolders = true,
                    transferMode = TransferMode.COPY
                )
                val saved = rule.copy(id = repository.insertRule(rule))
                val executor = RuleExecutor(repository, { source to LocalStorageEndpoint(target) }, { true })
                val result = if (fullScan) {
                    executor.executeRule(saved)
                } else {
                    executor.executeObservedFiles(saved, source.canonicalIdentity, setOf(selected))
                }

                Log.i("ObservedFileIo", "${target.name}: listed=${source.directoriesListed} " +
                    "entries=${source.entriesListed} streams=${source.opened.size} bytes=${source.bytesRead}")
                val expected = if (fullScan) 128 else 1
                assertEquals(0, result.failed)
                assertEquals(expected, result.transferred)
                assertEquals(expected, source.opened.size)
                assertEquals(expected * payload.size.toLong(), source.bytesRead)
                assertTrue(target.resolve(selected).readBytes().contentEquals(payload))
                if (fullScan) {
                    assertEquals(3, source.directoriesListed)
                    assertEquals(130, source.entriesListed)
                } else {
                    assertEquals(listOf(selected), source.opened)
                    assertEquals(0, source.directoriesListed)
                    assertEquals(0, source.entriesListed)
                }
            }
        } finally {
            db.close()
            root.deleteRecursively()
        }
    }
}
