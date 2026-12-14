package com.example.movetasker.storage

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.UUID

const val TEMP_FILE_PREFIX = ".movetasker.tmp."
const val BACKUP_FILE_PREFIX = ".movetasker.bak."
const val DELETE_STAGING_PREFIX = ".movetasker.del."
internal const val COPY_BUFFER_SIZE = 64 * 1024
internal const val MAX_STAGED_FILENAME_UTF8_BYTES = 96

sealed interface DeleteStageResult {
    data class Staged(val stagedItem: StorageItem) : DeleteStageResult
    data object Unsupported : DeleteStageResult
    data class Failed(val reason: String, val cause: Throwable? = null) : DeleteStageResult
}

sealed interface SafeDeleteResult {
    data object Deleted : SafeDeleteResult
    data class ModifiedOrBusy(
        val restored: Boolean,
        val preservedDisplayPath: String?,
        val lastKnownLocation: String? = null
    ) : SafeDeleteResult
    data class Failed(
        val reason: String, val restored: Boolean, val preservedDisplayPath: String?, val lastKnownLocation: String? = null
    ) : SafeDeleteResult
}

data class StorageItem(
    val name: String,
    val relativePath: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long,
    val mimeType: String?,
    val nativeRef: Any,
    val parentDocumentId: String? = null,
    val isPartial: Boolean = false
) {
    fun requireComplete() {
        if (isPartial) throw IOException("Document provider marked '$name' incomplete")
    }
}

internal fun StorageEndpoint.requireCurrentItem(item: StorageItem): StorageItem =
    statFile(item) ?: throw IOException("Could not recheck document '${item.name}'")

data class WrittenFile(
    val displayName: String,
    val relativePath: String,
    val displayPath: String,
    val bytesWritten: Long,
    val contentVerified: Boolean = false,
    val isPartial: Boolean? = null,
    val retainedBackup: StorageItem? = null
)

data class StagedRestoreResult(val restored: Boolean, val preservedLocation: String?, val lastKnownLocation: String? = null)

/** Synchronous because no provider rename may run ahead of its recovery record. */
interface OverwriteJournal {
    fun record(requestedName: String, backupName: String, documentId: String?)
    fun clear(requestedName: String)
}

interface StorageEndpoint {
    fun withOverwriteJournal(journal: OverwriteJournal, write: () -> WrittenFile): WrittenFile = write()

    val displayLabel: String
    val canonicalIdentity: String
    val supportsRealtimeWatch: Boolean
    val localRootDir: File?
    val isSafBacked: Boolean

    fun exists(): Boolean
    fun listChildren(relativeDir: String): List<StorageItem>
    fun listChildren(directory: StorageItem): List<StorageItem> = listChildren(directory.relativePath)
    fun openInputStream(item: StorageItem): InputStream
    fun ensureDirectory(relativeDir: String): String
    fun findChild(relativeDir: String, displayName: String): StorageItem?
    fun findUniqueChild(relativeDir: String, displayName: String): StorageItem? = findChild(relativeDir, displayName)
    fun statFile(item: StorageItem): StorageItem? = findChild(parentRelativePath(item.relativePath), item.name)
    fun stageForSafeDelete(item: StorageItem, stagedName: String = buildSafeStagedName(DELETE_STAGING_PREFIX, item.name)): DeleteStageResult = DeleteStageResult.Unsupported
    fun restoreStagedDelete(stagedItem: StorageItem, originalItem: StorageItem): Boolean = false
    fun restoreStagedDeleteWithLocation(stagedItem: StorageItem, originalItem: StorageItem): StagedRestoreResult {
        if (restoreStagedDelete(stagedItem, originalItem)) {
            return StagedRestoreResult(true, displayPathFor(originalItem.relativePath))
        }
        val remaining = try {
            statFile(stagedItem)
        } catch (_: Exception) {
            null
        }
        return StagedRestoreResult(false, remaining?.let { displayPathFor(it.relativePath) }, displayPathFor(stagedItem.relativePath))
    }
    fun deleteStagedIfUnchanged(
        stagedItem: StorageItem,
        originalItem: StorageItem,
        expectedSize: Long,
        expectedSha256: ByteArray
    ): SafeDeleteResult {
        val deleted = deleteFile(stagedItem)
        if (deleted) return SafeDeleteResult.Deleted
        val result = restoreStagedDeleteWithLocation(stagedItem, originalItem)
        return SafeDeleteResult.Failed("Failed to delete staged source", result.restored, result.preservedLocation, result.lastKnownLocation)
    }
    fun writeFile(
        relativeDir: String,
        displayName: String,
        mimeType: String,
        input: InputStream,
        expectedSize: Long,
        overwriteExisting: Boolean = false
    ): WrittenFile

    fun writeFile(
        relativeDir: String,
        displayName: String,
        mimeType: String,
        input: InputStream,
        expectedSize: Long,
        overwriteExisting: Boolean,
        verifyAfterWrite: Boolean
    ): WrittenFile = writeFile(relativeDir, displayName, mimeType, input, expectedSize, overwriteExisting)

    fun deleteFile(item: StorageItem): Boolean
    fun tryFastLocalMove(sourceFile: File, relativeDir: String, targetName: String): WrittenFile?
    fun displayPathFor(relativePath: String): String

    /**
     * Returns true when the destination treats case variants as colliding entries in [relativeDir].
     */
    fun isCaseInsensitive(relativeDir: String = ""): Boolean = false

    fun collisionKey(name: String, relativeDir: String = ""): String =
        if (isCaseInsensitive(relativeDir)) caseFoldStorageName(name) else name
}

// Use one simple case fold for lookups and reservations, including σ/ς and supplementary
// characters. Lowercasing the whole string is context-sensitive.
internal fun caseFoldStorageName(name: String): String = buildString(name.length) {
    var offset = 0
    while (offset < name.length) {
        val codePoint = name.codePointAt(offset)
        appendCodePoint(Character.toLowerCase(Character.toUpperCase(codePoint)))
        offset += Character.charCount(codePoint)
    }
}

internal fun buildSafeStagedName(
    prefix: String,
    displayName: String,
    maxUtf8Bytes: Int = MAX_STAGED_FILENAME_UTF8_BYTES
): String {
    val token = UUID.randomUUID().toString().replace("-", "").take(24)
    val sanitized = displayName
        .replace('/', '_')
        .replace('\\', '_')
        .replace('\u0000', '_')
        .trim()
    val header = "$prefix$token"
    val headerBytes = header.toByteArray(Charsets.UTF_8).size
    if (sanitized.isEmpty() || headerBytes + 2 >= maxUtf8Bytes) {
        return header
    }

    val dotIdx = sanitized.lastIndexOf('.')
    val rawExt = if (dotIdx > 0 && dotIdx < sanitized.lastIndex) {
        sanitized.substring(dotIdx)
    } else {
        ""
    }
    val ext = if (rawExt.toByteArray(Charsets.UTF_8).size <= 16) rawExt else ""
    val stem = if (ext.isNotEmpty()) sanitized.substring(0, dotIdx) else sanitized

    val extBytes = ext.toByteArray(Charsets.UTF_8).size
    val stemBudget = (maxUtf8Bytes - headerBytes - 1 - extBytes).coerceAtLeast(0)
    val truncatedStem = truncateToUtf8Bytes(stem, stemBudget)
    val suffix = truncatedStem + ext
    return if (suffix.isEmpty()) header else "${header}_$suffix"
}

private fun truncateToUtf8Bytes(text: String, maxBytes: Int): String {
    if (maxBytes <= 0 || text.isEmpty()) return ""
    val sb = StringBuilder()
    var usedBytes = 0
    var i = 0
    while (i < text.length) {
        val codePoint = text.codePointAt(i)
        val charCount = Character.charCount(codePoint)
        val chunk = text.substring(i, i + charCount)
        val chunkBytes = chunk.toByteArray(Charsets.UTF_8).size
        if (usedBytes + chunkBytes > maxBytes) break
        sb.append(chunk)
        usedBytes += chunkBytes
        i += charCount
    }
    return sb.toString()
}

internal fun normalizeRelativePath(relativePath: String): String {
    if (relativePath.isBlank()) return ""
    val segments = relativePath
        .replace('\\', '/')
        .split('/')
        .filter { it.isNotEmpty() && it != "." }
    for (segment in segments) {
        require(segment != "..") { "Relative path must not contain '..': $relativePath" }
    }
    return segments.joinToString("/")
}

internal fun joinRelativePath(relativeDir: String, name: String): String {
    val normalizedDir = normalizeRelativePath(relativeDir)
    return if (normalizedDir.isEmpty()) name else "$normalizedDir/$name"
}

internal fun parentRelativePath(relativePath: String): String {
    val normalized = normalizeRelativePath(relativePath)
    val lastSlash = normalized.lastIndexOf('/')
    return if (lastSlash < 0) "" else normalized.substring(0, lastSlash)
}
