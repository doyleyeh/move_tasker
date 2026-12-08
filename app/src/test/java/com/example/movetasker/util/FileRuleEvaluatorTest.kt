package com.example.movetasker.util

import com.example.movetasker.data.entity.FileTypeFilter
import com.example.movetasker.data.entity.RuleEntity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FileRuleEvaluatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun rule(
        fileTypeFilter: FileTypeFilter = FileTypeFilter.ALL,
        extensionsFilter: String? = null
    ) = RuleEntity(
        name = "Test",
        sourcePath = "/src",
        destinationPath = "/dst",
        fileTypeFilter = fileTypeFilter,
        extensionsFilter = extensionsFilter
    )

    @Test
    fun imageFilterMatchesWebpAndCaseInsensitiveExtensions() {
        val imageRule = rule(fileTypeFilter = FileTypeFilter.IMAGE)
        assertTrue(FileRuleEvaluator.matches(imageRule, "banner.webp", isDirectory = false))
        assertTrue(FileRuleEvaluator.matches(imageRule, "PHOTO.WEBP", isDirectory = false))
        assertTrue(FileRuleEvaluator.matches(imageRule, "pic.JPG", isDirectory = false))
        assertFalse(FileRuleEvaluator.matches(imageRule, "movie.mp4", isDirectory = false))
    }

    @Test
    fun rejectsDirectoriesAndMoveTaskerTempFiles() {
        val allRule = rule(fileTypeFilter = FileTypeFilter.ALL)
        assertFalse(FileRuleEvaluator.matches(allRule, "subdir", isDirectory = true))
        assertFalse(FileRuleEvaluator.matches(allRule, ".movetasker.tmp.1234", isDirectory = false))
        assertFalse(FileRuleEvaluator.matches(allRule, ".movetasker.tmp.photo.jpg", isDirectory = false))

        val imageRule = rule(fileTypeFilter = FileTypeFilter.IMAGE)
        assertFalse(FileRuleEvaluator.matches(imageRule, ".movetasker.tmp.abc.jpg", isDirectory = false))
    }

    @Test
    fun explicitExtensionsFilterOverridesFileTypeFilter() {
        val customRule = rule(
            fileTypeFilter = FileTypeFilter.VIDEO,
            extensionsFilter = "webp, .pdf , JPG"
        )
        assertTrue(FileRuleEvaluator.matches(customRule, "a.webp", isDirectory = false))
        assertTrue(FileRuleEvaluator.matches(customRule, "b.PDF", isDirectory = false))
        assertTrue(FileRuleEvaluator.matches(customRule, "c.jpg", isDirectory = false))
        assertFalse(FileRuleEvaluator.matches(customRule, "clip.mp4", isDirectory = false))
    }

    @Test
    fun otherFilterExcludesImagesIncludingWebpVideosAndDocuments() {
        val otherRule = rule(fileTypeFilter = FileTypeFilter.OTHER)
        assertFalse(FileRuleEvaluator.matches(otherRule, "a.webp", isDirectory = false))
        assertFalse(FileRuleEvaluator.matches(otherRule, "b.mp4", isDirectory = false))
        assertFalse(FileRuleEvaluator.matches(otherRule, "c.pdf", isDirectory = false))
        assertTrue(FileRuleEvaluator.matches(otherRule, "archive.zip", isDirectory = false))
        assertTrue(FileRuleEvaluator.matches(otherRule, "README", isDirectory = false))
    }

    @Test
    fun fileOverloadDelegatesAndChecksExistenceAndTempPrefix() {
        val imageRule = rule(fileTypeFilter = FileTypeFilter.IMAGE)
        val realWebp = tempFolder.newFile("sample.webp")
        val tempFile = tempFolder.newFile(".movetasker.tmp.sample.webp")
        val subDir = tempFolder.newFolder("nested.webp")
        val missingFile = tempFolder.root.resolve("missing.webp")

        assertTrue(FileRuleEvaluator.matches(imageRule, realWebp))
        assertFalse(FileRuleEvaluator.matches(imageRule, tempFile))
        assertFalse(FileRuleEvaluator.matches(imageRule, subDir))
        assertFalse(FileRuleEvaluator.matches(imageRule, missingFile))
    }

    @Test
    fun alwaysSkipsNomediaAndBackupFilesAcrossAllRuleTypes() {
        val allRule = rule(fileTypeFilter = FileTypeFilter.ALL)
        val otherRule = rule(fileTypeFilter = FileTypeFilter.OTHER)
        val customRule = rule(fileTypeFilter = FileTypeFilter.ALL, extensionsFilter = "nomedia, jpg")

        for (r in listOf(allRule, otherRule, customRule)) {
            assertFalse(FileRuleEvaluator.matches(r, ".nomedia", isDirectory = false))
            assertFalse(FileRuleEvaluator.matches(r, ".NOMEDIA", isDirectory = false))
            assertFalse(FileRuleEvaluator.matches(r, ".movetasker.bak.1234_photo.jpg", isDirectory = false))
            assertFalse(FileRuleEvaluator.matches(r, ".movetasker.del.1234_photo.jpg", isDirectory = false))
        }

        val nomediaFile = tempFolder.newFile(".nomedia")
        val backupFile = tempFolder.newFile(".movetasker.bak.uuid_doc.txt")
        val delStageFile = tempFolder.newFile(".movetasker.del.uuid_doc.txt")
        assertFalse(FileRuleEvaluator.matches(allRule, nomediaFile))
        assertFalse(FileRuleEvaluator.matches(allRule, backupFile))
        assertFalse(FileRuleEvaluator.matches(allRule, delStageFile))
    }

    @Test
    fun buildSafeStagedNameCapsUtf8LengthForLongAsciiAndUnicodeNames() {
        val longAscii = "a".repeat(240) + ".txt"
        val longCjk = "長檔名測試".repeat(16) + ".jpg" // 244 UTF-8 bytes

        val stagedAscii = com.example.movetasker.storage.buildSafeStagedName(
            com.example.movetasker.storage.TEMP_FILE_PREFIX,
            longAscii
        )
        val stagedCjk = com.example.movetasker.storage.buildSafeStagedName(
            com.example.movetasker.storage.BACKUP_FILE_PREFIX,
            longCjk
        )

        assertTrue(stagedAscii.startsWith(com.example.movetasker.storage.TEMP_FILE_PREFIX))
        assertTrue(stagedAscii.endsWith(".txt"))
        assertTrue(stagedAscii.toByteArray(Charsets.UTF_8).size <= 96)

        assertTrue(stagedCjk.startsWith(com.example.movetasker.storage.BACKUP_FILE_PREFIX))
        assertTrue(stagedCjk.endsWith(".jpg"))
        assertTrue(stagedCjk.toByteArray(Charsets.UTF_8).size <= 96)
    }
}
