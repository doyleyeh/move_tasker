package com.example.movetasker.ui

import com.example.movetasker.data.entity.ConflictPolicy
import com.example.movetasker.data.entity.MoveLogEntity
import com.example.movetasker.data.entity.MoveStatus
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.entity.TransferMode
import com.example.movetasker.ui.screens.formatLogStatusLabel
import com.example.movetasker.ui.screens.formatRunResultMessage
import com.example.movetasker.ui.screens.formatTransferSummary
import com.example.movetasker.ui.screens.folderChecks
import com.example.movetasker.ui.screens.folderGrantError
import com.example.movetasker.ui.screens.FolderChecks
import com.example.movetasker.util.RuleRunResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiFormattingAndViewModelHelperTest {

    @Test
    fun unchangedRuleNeedsNoProviderQueryButChangingTreeOrEnablingRecursionDoes() {
        val saved = baseRule(sourceUri = "s", destinationUri = "d", transferMode = TransferMode.COPY, includeSubfolders = true)
        assertEquals(FolderChecks(), folderChecks(saved, "s", "d", TransferMode.COPY, true, false))
        assertEquals(FolderChecks(destination = true, overlap = true), folderChecks(saved, "s", "other", TransferMode.COPY, true, false))
        assertEquals(FolderChecks(overlap = true), folderChecks(saved.copy(includeSubfolders = false), "s", "d", TransferMode.COPY, true, false))
        assertEquals(FolderChecks(source = true), folderChecks(saved, "s", "d", TransferMode.MOVE, true, false))
    }

    @Test
    fun persistentGrantsAllowReadOnlyCopySourceAndRequireWritableDestination() {
        val read = setOf("s", "d")
        assertEquals(null, folderGrantError("s", "d", TransferMode.COPY, read, setOf("d")))
        assertTrue(folderGrantError("s", "d", TransferMode.MOVE, read, setOf("d"))!!.contains("source"))
        assertTrue(folderGrantError("s", "d", TransferMode.COPY, read, emptySet())!!.contains("destination"))
        assertTrue(folderGrantError("s", "d", TransferMode.COPY, setOf("d"), setOf("d"))!!.contains("source"))
    }

    private fun baseRule(
        transferMode: TransferMode = TransferMode.MOVE,
        includeSubfolders: Boolean = false,
        conflictPolicy: ConflictPolicy = ConflictPolicy.RENAME,
        wifiOnly: Boolean = false,
        sourcePath: String = "/storage/emulated/0/Download",
        sourceUri: String? = null,
        destinationPath: String = "/storage/emulated/0/Pictures",
        destinationUri: String? = null
    ) = RuleEntity(
        id = 1L,
        name = "Test",
        sourcePath = sourcePath,
        destinationPath = destinationPath,
        sourceUri = sourceUri,
        destinationUri = destinationUri,
        transferMode = transferMode,
        includeSubfolders = includeSubfolders,
        conflictPolicy = conflictPolicy,
        wifiOnly = wifiOnly
    )

    @Test
    fun formatTransferSummary_moveDefaults() {
        assertEquals(
            "Move · Top-level · Rename",
            formatTransferSummary(baseRule())
        )
    }

    @Test
    fun formatTransferSummary_copyRecursiveSkipWifi() {
        assertEquals(
            "Copy · Subfolders · Skip · Wi-Fi",
            formatTransferSummary(
                baseRule(
                    transferMode = TransferMode.COPY,
                    includeSubfolders = true,
                    conflictPolicy = ConflictPolicy.SKIP,
                    wifiOnly = true
                )
            )
        )
    }

    @Test
    fun formatTransferSummary_overwrite() {
        assertEquals(
            "Move · Top-level · Overwrite",
            formatTransferSummary(baseRule(conflictPolicy = ConflictPolicy.OVERWRITE))
        )
    }

    @Test
    fun formatRunResultMessage_noMatches() {
        assertEquals(
            "No matching files found.",
            formatRunResultMessage(baseRule(), RuleRunResult(0, 0, 0))
        )
    }

    @Test
    fun formatRunResultMessage_moveAndCopyVerbs() {
        assertEquals(
            "Moved 3 file(s).",
            formatRunResultMessage(baseRule(transferMode = TransferMode.MOVE), RuleRunResult(3, 0, 0))
        )
        assertEquals(
            "Copied 2 file(s), skipped 4, failed 1.",
            formatRunResultMessage(baseRule(transferMode = TransferMode.COPY), RuleRunResult(2, 4, 1))
        )
        assertEquals(
            "Skipped 5.",
            formatRunResultMessage(baseRule(transferMode = TransferMode.COPY), RuleRunResult(0, 5, 0))
        )
    }

    @Test
    fun formatRunResultMessage_errorAndPartialProgress() {
        assertEquals(
            "Error: Permission denied",
            formatRunResultMessage(
                baseRule(),
                RuleRunResult(0, 0, 0, error = "Permission denied")
            )
        )
        assertEquals(
            "Copied 1, failed 1. Error: Storage access permission denied",
            formatRunResultMessage(
                baseRule(transferMode = TransferMode.COPY),
                RuleRunResult(1, 0, 1, error = "Storage access permission denied")
            )
        )
    }

    @Test
    fun formatLogStatusLabel_mapsFailedCopiedMoved() {
        val movedLog = MoveLogEntity(
            timestamp = 1L,
            sourcePath = "/a",
            destinationPath = "/b",
            ruleId = 1L,
            status = MoveStatus.SUCCESS,
            transferMode = TransferMode.MOVE
        )
        val copiedLog = movedLog.copy(transferMode = TransferMode.COPY)
        val failedCopyLog = copiedLog.copy(status = MoveStatus.FAILED)

        assertEquals("MOVED", formatLogStatusLabel(movedLog))
        assertEquals("COPIED", formatLogStatusLabel(copiedLog))
        assertEquals("FAILED", formatLogStatusLabel(failedCopyLog))
    }

    @Test
    fun folderComparisonDetectsAnyPathOrUriChangeOnly() {
        val existing = baseRule(
            sourceUri = "content://auth/tree/a",
            destinationUri = "content://auth/tree/b"
        )
        assertTrue(
            existing.hasSameFoldersAs(
                existing.copy(
                    name = "Renamed",
                    transferMode = TransferMode.COPY,
                    includeSubfolders = true,
                    conflictPolicy = ConflictPolicy.OVERWRITE,
                    wifiOnly = true
                )
            )
        )
        assertFalse(existing.hasSameFoldersAs(existing.copy(sourcePath = "/other")))
        assertFalse(existing.hasSameFoldersAs(existing.copy(sourceUri = "content://auth/tree/c")))
        assertFalse(existing.hasSameFoldersAs(existing.copy(destinationPath = "/other")))
        assertFalse(existing.hasSameFoldersAs(existing.copy(destinationUri = null)))
    }
}
