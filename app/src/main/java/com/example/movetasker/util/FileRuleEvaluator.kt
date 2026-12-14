package com.example.movetasker.util

import com.example.movetasker.data.entity.FileTypeFilter
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.storage.BACKUP_FILE_PREFIX
import com.example.movetasker.storage.DELETE_STAGING_PREFIX
import com.example.movetasker.storage.TEMP_FILE_PREFIX
import java.io.File
import java.util.Locale

object FileRuleEvaluator {
    private val imageExtensions = setOf("jpg", "jpeg", "png", "gif", "heic", "heif", "bmp", "webp")
    private val videoExtensions = setOf("mp4", "mov", "avi", "mkv", "webm")
    private val documentExtensions = setOf("pdf", "txt", "doc", "docx")

    fun matches(rule: RuleEntity, file: File): Boolean {
        if (!file.exists() || !file.isFile) return false
        return matches(rule, file.name, isDirectory = false)
    }

    fun matches(rule: RuleEntity, name: String, isDirectory: Boolean): Boolean {
        if (isDirectory || name.isBlank()) return false
        if (name.startsWith(TEMP_FILE_PREFIX) ||
            name.startsWith(BACKUP_FILE_PREFIX) ||
            name.startsWith(DELETE_STAGING_PREFIX)
        ) {
            return false
        }
        if (name.equals(".nomedia", ignoreCase = true)) return false

        val dotIndex = name.lastIndexOf('.')
        val extension = if (dotIndex > 0 && dotIndex < name.lastIndex) {
            name.substring(dotIndex + 1).lowercase(Locale.US)
        } else {
            ""
        }

        val extensionFilters = customExtensions(rule)
        if (extensionFilters.isNotEmpty()) {
            return extensionFilters.contains(extension)
        }
        return when (rule.fileTypeFilter) {
            FileTypeFilter.ALL -> true
            FileTypeFilter.IMAGE -> imageExtensions.contains(extension)
            FileTypeFilter.VIDEO -> videoExtensions.contains(extension)
            FileTypeFilter.OTHER -> !(imageExtensions + videoExtensions + documentExtensions).contains(extension)
        }
    }

    internal fun customExtensions(rule: RuleEntity): Set<String> =
        rule.extensionsFilter?.split(',')?.map { it.trim().removePrefix(".").lowercase(Locale.US) }
            ?.filter { it.isNotEmpty() }?.toSet().orEmpty()
}
