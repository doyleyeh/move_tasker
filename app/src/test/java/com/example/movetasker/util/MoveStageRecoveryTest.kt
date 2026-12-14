package com.example.movetasker.util

import com.example.movetasker.data.entity.MoveSourceStage
import com.example.movetasker.storage.LocalStorageEndpoint
import com.example.movetasker.storage.StorageEndpoint
import com.example.movetasker.storage.StorageItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class MoveStageRecoveryTest {
    @get:Rule val folders = TemporaryFolder()

    @Test fun missingPlannedSafRenameCannotBeAssumedDeleted() {
        val dir = folders.newFolder()
        val unknown = dir.resolve("provider-chosen-name").apply { writeText("old bytes") }
        val local = LocalStorageEndpoint(dir)
        val source = object : StorageEndpoint by local {
            override val isSafBacked = true
            override fun listChildren(relativeDir: String): List<StorageItem> =
                local.listChildren(relativeDir).map { it.copy(nativeRef = "new-id") }
        }
        val stage = MoveSourceStage(1, ".movetasker.del.0123456789abcdef01234567_original", "test", null,
            source.canonicalIdentity, "source-key", "original", null, "target", stagedDocumentId = "old-id")

        assertThrows(IOException::class.java) { restoreInterruptedStage(stage, source) }
        assertEquals("old bytes", unknown.readText())

        val recorded = stage.copy(actualName = unknown.name, stagedDocumentId = "new-id")
        check(unknown.delete())
        assertNull(restoreInterruptedStage(recorded, source))
    }
}
