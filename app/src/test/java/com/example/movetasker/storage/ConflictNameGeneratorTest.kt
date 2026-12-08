package com.example.movetasker.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class ConflictNameGeneratorTest {

    @Test
    fun returnsOriginalNameWhenNoConflict() {
        val result = ConflictNameGenerator.nextAvailableName(
            desiredName = "photo.jpg",
            exists = { false }
        )
        assertEquals("photo.jpg", result)
    }

    @Test
    fun appendsIncrementedSuffixBeforeLastExtension() {
        val existing = setOf("photo.jpg", "photo (1).jpg", "photo (2).jpg")
        val result = ConflictNameGenerator.nextAvailableName(
            desiredName = "photo.jpg",
            exists = { it in existing }
        )
        assertEquals("photo (3).jpg", result)
    }

    @Test
    fun splitsCompoundExtensionAtLastDot() {
        val existing = setOf("archive.tar.gz")
        val result = ConflictNameGenerator.nextAvailableName(
            desiredName = "archive.tar.gz",
            exists = { it in existing }
        )
        assertEquals("archive.tar (1).gz", result)
    }

    @Test
    fun handlesFilesWithoutExtension() {
        val existing = setOf("README", "README (1)")
        val result = ConflictNameGenerator.nextAvailableName(
            desiredName = "README",
            exists = { it in existing }
        )
        assertEquals("README (2)", result)
    }

    @Test
    fun doesNotSplitLeadingDotHiddenFilesWithoutExtraDot() {
        val existing = setOf(".nomedia")
        val result = ConflictNameGenerator.nextAvailableName(
            desiredName = ".nomedia",
            exists = { it in existing }
        )
        assertEquals(".nomedia (1)", result)
    }

    @Test
    fun splitsHiddenFilesThatHaveRealExtension() {
        val existing = setOf(".env.local")
        val result = ConflictNameGenerator.nextAvailableName(
            desiredName = ".env.local",
            exists = { it in existing }
        )
        assertEquals(".env (1).local", result)
    }

    @Test
    fun preservesUnicodeNames() {
        val existing = setOf("測試.jpg")
        val result = ConflictNameGenerator.nextAvailableName(
            desiredName = "測試.jpg",
            exists = { it in existing }
        )
        assertEquals("測試 (1).jpg", result)
    }

    @Test
    fun throwsWhenMaxAttemptsExhausted() {
        assertThrows(IOException::class.java) {
            ConflictNameGenerator.nextAvailableName(
                desiredName = "photo.jpg",
                exists = { true },
                maxAttempts = 3
            )
        }
    }
}
