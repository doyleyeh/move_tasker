package com.example.movetasker.storage

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import kotlinx.coroutines.CancellationException
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.SyncFailedException
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

open class LocalStorageEndpoint(
    private val rootDir: File
) : StorageEndpoint {

    private val caseInsensitiveCache = ConcurrentHashMap<String, Boolean>()

    override val displayLabel: String = rootDir.path

    override val canonicalIdentity: String = try {
        rootDir.canonicalPath
    } catch (_: IOException) {
        rootDir.absolutePath
    }
    // Resolve the user-selected root once so an Android alias such as /sdcard remains usable.
    // Links below that root are entries, never directories or files to follow.
    private val selectedRoot = File(canonicalIdentity)

    override val supportsRealtimeWatch: Boolean = true
    override val localRootDir: File? = rootDir
    override val isSafBacked: Boolean = false

    override fun exists(): Boolean = resolveDir("").isDirectory

    override fun listChildren(relativeDir: String): List<StorageItem> {
        val normalizedDir = normalizeRelativePath(relativeDir)
        val dir = resolveDir(normalizedDir)
        val files = dir.listFiles()
        if (files == null) {
            if (dir.exists() && dir.isDirectory) {
                throw IOException("Unable to read directory: ${dir.absolutePath}")
            }
            return emptyList()
        }
        return files.mapNotNull { file ->
            if (Files.isSymbolicLink(file.toPath())) return@mapNotNull null
            val isDir = file.isDirectory
            StorageItem(
                name = file.name,
                relativePath = joinRelativePath(normalizedDir, file.name),
                isDirectory = isDir,
                size = if (isDir) 0L else file.length(),
                lastModified = file.lastModified(),
                mimeType = null,
                nativeRef = file
            )
        }
    }

    override fun openInputStream(item: StorageItem): InputStream {
        val file = resolveItem(item)
        if (!file.exists() || !file.isFile) {
            throw FileNotFoundException("File not found: ${file.absolutePath}")
        }
        return Files.newInputStream(file.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
    }

    override fun ensureDirectory(relativeDir: String): String {
        val normalized = normalizeRelativePath(relativeDir)
        val dir = resolveDir(normalized)
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("Failed to create directory: ${dir.absolutePath}")
        }
        if (!dir.isDirectory) {
            throw IOException("Path exists and is not a directory: ${dir.absolutePath}")
        }
        return normalized
    }

    override fun findChild(relativeDir: String, displayName: String): StorageItem? {
        requireSafeEntryName(displayName)
        val normalizedDir = normalizeRelativePath(relativeDir)
        val child = File(resolveDir(normalizedDir), displayName)
        if (Files.isSymbolicLink(child.toPath())) {
            // An existing (even dangling) link reserves its name for SKIP/RENAME.
            return StorageItem(displayName, joinRelativePath(normalizedDir, displayName), false, -1L, 0L, null, child)
        }
        if (!child.exists()) return null
        val isDir = child.isDirectory
        return StorageItem(
            name = child.name,
            relativePath = joinRelativePath(normalizedDir, child.name),
            isDirectory = isDir,
            size = if (isDir) 0L else child.length(),
            lastModified = child.lastModified(),
            mimeType = null,
            nativeRef = child
        )
    }

    override fun findUniqueChild(relativeDir: String, displayName: String): StorageItem? {
        val child = findChild(relativeDir, displayName) ?: return null
        requireNotLink(child.nativeRef as File)
        return child
    }

    override fun statFile(item: StorageItem): StorageItem? {
        val file = resolveItem(item)
        if (!file.exists()) return null
        val isDir = file.isDirectory
        return StorageItem(
            name = file.name,
            relativePath = item.relativePath,
            isDirectory = isDir,
            size = if (isDir) 0L else file.length(),
            lastModified = file.lastModified(),
            mimeType = null,
            nativeRef = file
        )
    }

    override fun stageForSafeDelete(item: StorageItem, stagedName: String): DeleteStageResult {
        require(stagedName.startsWith(DELETE_STAGING_PREFIX) && '/' !in stagedName && '\\' !in stagedName &&
            '\u0000' !in stagedName) { "Invalid staged name" }
        val sourceFile = resolveItem(item)
        if (!sourceFile.exists() || !sourceFile.isFile) {
            return DeleteStageResult.Failed("Source file no longer exists: ${sourceFile.absolutePath}")
        }
        val parentDir = sourceFile.parentFile
            ?: return DeleteStageResult.Failed("Missing parent directory for ${sourceFile.absolutePath}")
        val stagedFile = File(parentDir, stagedName)
        try {
            moveWithoutOverwrite(sourceFile, stagedFile)
        } catch (e: IOException) {
            return DeleteStageResult.Failed("Could not safely isolate source '${item.name}' before deletion", e)
        }
        val parentRel = parentRelativePath(item.relativePath)
        val stagedRel = joinRelativePath(parentRel, stagedName)
        return DeleteStageResult.Staged(
            StorageItem(
                name = stagedName,
                relativePath = stagedRel,
                isDirectory = false,
                size = stagedFile.length(),
                lastModified = stagedFile.lastModified(),
                mimeType = item.mimeType,
                nativeRef = stagedFile
            )
        )
    }

    override fun restoreStagedDelete(stagedItem: StorageItem, originalItem: StorageItem): Boolean {
        return try {
            val stagedFile = resolveItem(stagedItem)
            val targetFile = resolveItemPath(originalItem)
            moveWithoutOverwrite(stagedFile, targetFile)
            true
        } catch (_: IOException) {
            false
        }
    }

    override fun deleteStagedIfUnchanged(
        stagedItem: StorageItem,
        originalItem: StorageItem,
        expectedSize: Long,
        expectedSha256: ByteArray
    ): SafeDeleteResult {
        val stagedFile = resolveItem(stagedItem)
        val targetFile = resolveItemPath(originalItem)
        if (!stagedFile.exists()) {
            return SafeDeleteResult.ModifiedOrBusy(
                restored = false,
                preservedDisplayPath = null,
                lastKnownLocation = displayPathFor(stagedItem.relativePath)
            )
        }

        // Layer 1 (Linux/Android): Open ONE read-only fd to the staged inode and try to acquire
        // an exclusive kernel write lease (F_SETLEASE / F_WRLCK). Fails with EAGAIN if ANY other
        // open fd holds this inode (catching already-open external writers before they even write).
        // We reuse this exact same fd's FileChannel for hashing so we never open a second fd that
        // would break our own lease!
        val leaseHolder = tryOpenReadOnlyLeaseHolder(stagedFile)
        try {
            val leaseStatus = if (leaseHolder != null) {
                tryAcquireWriteLease(leaseHolder.fileDescriptor)
            } else {
                LeaseStatus.UNSUPPORTED
            }
            if (leaseStatus == LeaseStatus.BUSY) {
                leaseHolder?.closeQuietly()
                val restored = restoreStagedDelete(stagedItem, originalItem)
                val preserved = if (restored) {
                    displayPathFor(originalItem.relativePath)
                } else {
                    displayPathFor(stagedItem.relativePath)
                }
                return SafeDeleteResult.ModifiedOrBusy(restored = restored, preservedDisplayPath = preserved)
            }

            // Layer 2: Verify exact bytes on the open channel to the staged inode. On POSIX
            // (Android/Linux), keep the channel open across unlink so if a writer wrote through an
            // already-open fd right before unlink (on filesystems without F_SETLEASE), we detect
            // the modified inode contents after unlink and rescue them without data loss.
            val isWindows = System.getProperty("os.name").orEmpty()
                .lowercase(Locale.US)
                .contains("win")

            val fallbackChannel = if (leaseHolder == null) {
                FileChannel.open(stagedFile.toPath(), StandardOpenOption.READ)
            } else {
                null
            }
            val channel = if (leaseHolder != null) {
                FileInputStream(leaseHolder.fileDescriptor).channel
            } else {
                fallbackChannel!!
            }

            try {
                val (preBytes, preDigest) = hashChannel(channel)
                val preMatches = preBytes == expectedSize && preDigest.contentEquals(expectedSha256)
                val leaseIntact = leaseStatus != LeaseStatus.ACQUIRED ||
                    (leaseHolder != null && isWriteLeaseStillHeld(leaseHolder.fileDescriptor))

                if (!preMatches || !leaseIntact) {
                    fallbackChannel?.close()
                    leaseHolder?.closeQuietly()
                    val restored = restoreStagedDelete(stagedItem, originalItem)
                    val preserved = if (restored) {
                        displayPathFor(originalItem.relativePath)
                    } else {
                        displayPathFor(stagedItem.relativePath)
                    }
                    return SafeDeleteResult.ModifiedOrBusy(restored = restored, preservedDisplayPath = preserved)
                }

                if (isWindows) {
                    fallbackChannel?.close()
                    leaseHolder?.closeQuietly()
                    if (stagedFile.delete()) {
                        return SafeDeleteResult.Deleted
                    }
                    val restored = restoreStagedDelete(stagedItem, originalItem)
                    val preserved = if (restored) {
                        displayPathFor(originalItem.relativePath)
                    } else {
                        displayPathFor(stagedItem.relativePath)
                    }
                    return SafeDeleteResult.Failed(
                        reason = "Failed to delete staged source file",
                        restored = restored,
                        preservedDisplayPath = preserved
                    )
                }

                // POSIX (Android/Linux): unlink while channel (and optional lease) stay open on inode
                if (!stagedFile.delete()) {
                    fallbackChannel?.close()
                    leaseHolder?.closeQuietly()
                    val restored = restoreStagedDelete(stagedItem, originalItem)
                    val preserved = if (restored) {
                        displayPathFor(originalItem.relativePath)
                    } else {
                        displayPathFor(stagedItem.relativePath)
                    }
                    return SafeDeleteResult.Failed(
                        reason = "Failed to delete staged source file",
                        restored = restored,
                        preservedDisplayPath = preserved
                    )
                }

                // Post-unlink check on the still-open inode: if an existing writer wrote new bytes
                // right before unlink, rescue those bytes from our open channel immediately.
                val (postBytes, postDigest) = hashChannel(channel)
                val postMatches = postBytes == expectedSize && postDigest.contentEquals(expectedSha256)
                if (postMatches) {
                    return SafeDeleteResult.Deleted
                }

                val (restored, preservedPath) = rescueUnlinkedChannel(channel, targetFile, originalItem)
                return SafeDeleteResult.ModifiedOrBusy(
                    restored = restored,
                    preservedDisplayPath = preservedPath
                )
            } finally {
                try {
                    fallbackChannel?.close()
                } catch (_: Throwable) {
                }
            }
        } finally {
            leaseHolder?.closeQuietly()
        }
    }

    private enum class LeaseStatus {
        ACQUIRED,
        BUSY,
        UNSUPPORTED
    }

    private fun tryOpenReadOnlyLeaseHolder(file: File): ParcelFileDescriptor? {
        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        } catch (_: Throwable) {
            null
        }
    }

    private fun tryAcquireWriteLease(fd: FileDescriptor): LeaseStatus {
        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return LeaseStatus.UNSUPPORTED
            Os.fcntlInt(fd, LINUX_F_SETLEASE, LINUX_F_WRLCK)
            LeaseStatus.ACQUIRED
        } catch (ee: ErrnoException) {
            if (ee.errno == OsConstants.EAGAIN) {
                LeaseStatus.BUSY
            } else {
                LeaseStatus.UNSUPPORTED
            }
        } catch (_: Throwable) {
            LeaseStatus.UNSUPPORTED
        }
    }

    private fun isWriteLeaseStillHeld(fd: FileDescriptor): Boolean {
        return try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true
            Os.fcntlInt(fd, LINUX_F_GETLEASE, 0) == LINUX_F_WRLCK
        } catch (_: Throwable) {
            true
        }
    }

    private fun ParcelFileDescriptor.closeQuietly() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    Os.fcntlInt(fileDescriptor, LINUX_F_SETLEASE, LINUX_F_UNLCK)
                } catch (_: Throwable) {
                }
            }
            close()
        } catch (_: Throwable) {
        }
    }

    private fun hashChannel(channel: FileChannel): Pair<Long, ByteArray> {
        channel.position(0L)
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteBuffer.allocate(COPY_BUFFER_SIZE)
        var total = 0L
        while (true) {
            buffer.clear()
            val read = channel.read(buffer)
            if (read < 0) break
            if (read > 0) {
                buffer.flip()
                digest.update(buffer)
                total += read
            }
        }
        return total to digest.digest()
    }

    private fun rescueUnlinkedChannel(
        channel: FileChannel,
        targetFile: File,
        originalItem: StorageItem
    ): Pair<Boolean, String?> {
        val parentDir = targetFile.parentFile ?: rootDir
        val rescueName = buildSafeStagedName(BACKUP_FILE_PREFIX, originalItem.name)
        val rescueFile = File(parentDir, rescueName)
        return try {
            channel.position(0L)
            FileOutputStream(rescueFile).use { fos ->
                val buf = ByteBuffer.allocate(COPY_BUFFER_SIZE)
                while (true) {
                    buf.clear()
                    val read = channel.read(buf)
                    if (read < 0) break
                    if (read > 0) {
                        fos.write(buf.array(), 0, read)
                    }
                }
                fos.flush()
                try {
                    fos.fd.sync()
                } catch (_: SyncFailedException) {
                }
            }
            val parentRel = parentRelativePath(originalItem.relativePath)
            val rescueItem = StorageItem(
                name = rescueName,
                relativePath = joinRelativePath(parentRel, rescueName),
                isDirectory = false,
                size = rescueFile.length(),
                lastModified = rescueFile.lastModified(),
                mimeType = originalItem.mimeType,
                nativeRef = rescueFile
            )
            val restored = restoreStagedDelete(rescueItem, originalItem)
            if (restored && targetFile.exists()) {
                true to displayPathFor(originalItem.relativePath)
            } else if (rescueFile.exists()) {
                false to displayPathFor(rescueItem.relativePath)
            } else {
                false to null
            }
        } catch (_: Exception) {
            rescueFile.delete()
            false to null
        }
    }

    companion object {
        private const val LINUX_F_SETLEASE = 1024
        private const val LINUX_F_GETLEASE = 1025
        private const val LINUX_F_WRLCK = 1
        private const val LINUX_F_UNLCK = 2
    }

    override fun writeFile(
        relativeDir: String,
        displayName: String,
        mimeType: String,
        input: InputStream,
        expectedSize: Long,
        overwriteExisting: Boolean
    ): WrittenFile = writeFile(
        relativeDir = relativeDir,
        displayName = displayName,
        mimeType = mimeType,
        input = input,
        expectedSize = expectedSize,
        overwriteExisting = overwriteExisting,
        verifyAfterWrite = false
    )

    protected open fun onBeforeVerifyPublishedTarget(targetFile: File) = Unit

    override fun isCaseInsensitive(relativeDir: String): Boolean {
        val normalized = normalizeRelativePath(relativeDir)
        val probeDir = try {
            findNearestExistingDir(resolveDir(normalized)) ?: selectedRoot
        } catch (_: IOException) {
            // Conflict detection and writes will report the invalid directory. Never probe through a link.
            return false
        }
        val cacheKey = try {
            probeDir.canonicalPath
        } catch (_: IOException) {
            probeDir.absolutePath
        }
        return caseInsensitiveCache.computeIfAbsent(cacheKey) {
            probeCaseInsensitive(probeDir)
        }
    }

    private fun findNearestExistingDir(dir: File): File? {
        var current: File? = dir
        while (current != null) {
            if (current.exists() && current.isDirectory) return current
            if (current == selectedRoot) break
            current = current.parentFile
        }
        return null
    }

    private fun probeCaseInsensitive(dir: File): Boolean {
        if (dir.exists() && dir.isDirectory) {
            val token = UUID.randomUUID().toString().replace("-", "").take(16)
            val upperFile = File(dir, "${TEMP_FILE_PREFIX}caseprobe.${token}A")
            val lowerFile = File(dir, "${TEMP_FILE_PREFIX}caseprobe.${token}a")
            try {
                if (upperFile.createNewFile()) {
                    try {
                        return lowerFile.exists()
                    } finally {
                        upperFile.delete()
                    }
                }
            } catch (_: Exception) {
                // Fall back to OS/path heuristic if directory is read-only.
            }
        }
        val osName = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
        if (osName.contains("win") || osName.contains("mac")) return true
        val path = try {
            dir.canonicalPath
        } catch (_: IOException) {
            dir.absolutePath
        }
        // Legacy rules can contain this mount alias even when canonicalization fails.
        @Suppress("SdCardPath")
        val isLegacySharedStorage = path == "/sdcard" || path.startsWith("/sdcard/")
        return isLegacySharedStorage ||
            path.startsWith("/storage/") ||
            path.startsWith("/mnt/media_rw/") ||
            path.startsWith("/mnt/user/")
    }

    protected open fun moveWithoutOverwrite(sourceFile: File, destFile: File) {
        if (destFile.exists()) throw java.nio.file.FileAlreadyExistsException(destFile.path)
        LocalNoReplaceRename.move(sourceFile, destFile)
    }

    // When a filesystem cannot perform a no-replace rename, only a completed private
    // payload may be copied. A failed write may leave a partial target; touching that
    // pathname again could remove a replacement created by somebody else.
    private fun publishTemp(tempFile: File, targetFile: File): Boolean {
        try {
            moveWithoutOverwrite(tempFile, targetFile)
            return true
        } catch (_: AtomicMoveNotSupportedException) {
            FileChannel.open(targetFile.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                tempFile.inputStream().use { input -> input.copyTo(Channels.newOutputStream(channel), COPY_BUFFER_SIZE) }
                channel.force(true)
            }
            return false
        }
    }

    private fun failPublication(operation: String, cause: Throwable, target: File, backup: File?): Nothing {
        val detail = if (backup == null) {
            "kept current destination file without deleting it"
        } else {
            try {
                moveWithoutOverwrite(backup, target)
                "original destination restored"
            } catch (_: IOException) {
                "kept current destination file without deleting it and preserved previous file at '${backup.absolutePath}'"
            } catch (_: SecurityException) {
                "previous file is preserved at '${backup.absolutePath}'"
            }
        }
        val message = "$operation for '${target.name}': ${cause.message ?: cause.javaClass.simpleName}; $detail"
        when (cause) {
            is Error, is CancellationException -> {
                cause.addSuppressed(IOException(message))
                throw cause
            }
            is SecurityException -> throw SecurityException(message, cause)
            else -> throw IOException(message, cause)
        }
    }

    override fun writeFile(
        relativeDir: String,
        displayName: String,
        mimeType: String,
        input: InputStream,
        expectedSize: Long,
        overwriteExisting: Boolean,
        verifyAfterWrite: Boolean
    ): WrittenFile {
        requireSafeEntryName(displayName)
        val normalizedDir = ensureDirectory(relativeDir)
        val dir = resolveDir(normalizedDir)
        val targetFile = File(dir, displayName)
        requireNotLink(targetFile)
        if (targetFile.exists() && targetFile.isDirectory) {
            throw IOException("Target is a directory: ${targetFile.absolutePath}")
        }
        if (!overwriteExisting && targetFile.exists()) {
            throw IOException("Target file already exists: ${targetFile.absolutePath}")
        }

        val tempFile = File(dir, "$TEMP_FILE_PREFIX${UUID.randomUUID()}")
        var bytesWritten = 0L
        val writeDigest = if (verifyAfterWrite) MessageDigest.getInstance("SHA-256") else null
        val replaceInitialTarget = overwriteExisting && targetFile.exists()
        var ownsTemp = false
        try {
            FileChannel.open(tempFile.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                ownsTemp = true
                val bytes = ByteArray(COPY_BUFFER_SIZE)
                while (true) {
                    val count = input.read(bytes)
                    if (count < 0) break
                    val buffer = ByteBuffer.wrap(bytes, 0, count)
                    while (buffer.hasRemaining()) channel.write(buffer)
                    writeDigest?.update(bytes, 0, count)
                    bytesWritten += count
                }
                try {
                    channel.force(true)
                } catch (_: SyncFailedException) {
                    // Some mounts do not support fsync.
                }
            }
            if (expectedSize >= 0L && bytesWritten != expectedSize) {
                throw IOException("Byte count mismatch for '$displayName': expected $expectedSize, wrote $bytesWritten")
            }

            resolveDir(normalizedDir)
            val expectedHash = writeDigest?.digest()
            if (expectedHash != null) verifyLocalFileContent(tempFile, bytesWritten, expectedHash, displayName)

            resolveDir(normalizedDir)
            requireNotLink(targetFile)
            val backup = if (replaceInitialTarget && targetFile.exists()) {
                val file = File(dir, buildSafeStagedName(BACKUP_FILE_PREFIX, displayName))
                moveWithoutOverwrite(targetFile, file)
                file
            } else {
                null
            }
            try {
                if (publishTemp(tempFile, targetFile)) ownsTemp = false
            } catch (e: Throwable) {
                resolveDir(normalizedDir)
                failPublication("Failed to publish destination", e, targetFile, backup)
            }

            if (expectedHash != null) {
                try {
                    onBeforeVerifyPublishedTarget(targetFile)
                    resolveDir(normalizedDir)
                    verifyLocalFileContent(targetFile, bytesWritten, expectedHash, displayName)
                } catch (e: Throwable) {
                    // A different inode and an edit through an open descriptor are both peer data.
                    // Restore only into an absent name, with the same atomic no-replace operation.
                    resolveDir(normalizedDir)
                    failPublication("Destination verification failed", e, targetFile, backup)
                }
            }
            resolveDir(normalizedDir)
            if (backup != null && !backup.delete()) {
                throw IOException("Published '$displayName'; could not remove previous file at '${backup.absolutePath}'")
            }
        } finally {
            if (ownsTemp) {
                try {
                    resolveDir(normalizedDir)
                    tempFile.delete()
                } catch (_: IOException) {
                    // The original directory is no longer safely reachable by this path.
                }
            }
        }

        val relPath = joinRelativePath(normalizedDir, displayName)
        return WrittenFile(
            displayName = displayName,
            relativePath = relPath,
            displayPath = displayPathFor(relPath),
            bytesWritten = bytesWritten,
            contentVerified = verifyAfterWrite
        )
    }

    private fun verifyLocalFileContent(
        file: File,
        expectedBytes: Long,
        expectedDigest: ByteArray,
        displayName: String
    ) {
        val (readBytes, readDigest) = try {
            FileChannel.open(file.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { hashChannel(it) }
        } catch (e: Exception) {
            throw IOException("Destination verification failed for '$displayName': could not read back written file", e)
        }
        if (readBytes != expectedBytes || !readDigest.contentEquals(expectedDigest)) {
            throw IOException(
                "Destination verification failed for '$displayName': read-back content mismatch (expected $expectedBytes bytes, read $readBytes bytes)"
            )
        }
    }

    override fun deleteFile(item: StorageItem): Boolean {
        val file = resolveItem(item)
        return file.delete()
    }

    override fun tryFastLocalMove(
        sourceFile: File,
        relativeDir: String,
        targetName: String
    ): WrittenFile? {
        requireSafeEntryName(targetName)
        requireNotLink(sourceFile)
        if (!sourceFile.exists() || !sourceFile.isFile) return null
        val normalizedDir = ensureDirectory(relativeDir)
        val targetFile = File(resolveDir(normalizedDir), targetName)
        requireNotLink(targetFile)
        if (targetFile.exists()) return null

        val expectedBytes = sourceFile.length()
        try {
            moveWithoutOverwrite(sourceFile, targetFile)
        } catch (_: IOException) {
            return null
        }

        val relPath = joinRelativePath(normalizedDir, targetName)
        return WrittenFile(
            displayName = targetName,
            relativePath = relPath,
            displayPath = displayPathFor(relPath),
            bytesWritten = expectedBytes
        )
    }

    override fun displayPathFor(relativePath: String): String {
        val normalized = normalizeRelativePath(relativePath)
        val base = displayLabel.trimEnd('/', '\\')
        return if (normalized.isEmpty()) base else "$base/$normalized"
    }

    private fun resolveDir(normalizedRelativeDir: String): File {
        var dir = selectedRoot
        requireNotLink(dir)
        if (normalizedRelativeDir.isNotEmpty()) {
            for (segment in normalizedRelativeDir.split('/')) {
                dir = File(dir, segment)
                requireNotLink(dir)
            }
        }
        return dir
    }

    private fun requireNotLink(file: File) {
        if (Files.isSymbolicLink(file.toPath())) throw IOException("Symbolic link cannot be used for transfer: ${file.absolutePath}")
    }

    private fun resolveItem(item: StorageItem): File = resolveItemPath(item).also(::requireNotLink)

    private fun resolveItemPath(item: StorageItem): File {
        val relative = normalizeRelativePath(item.relativePath)
        val name = relative.substringAfterLast('/')
        requireSafeEntryName(name)
        return File(resolveDir(parentRelativePath(relative)), name)
    }

    private fun requireSafeEntryName(name: String) {
        require(
            name.isNotBlank() &&
                name != "." &&
                name != ".." &&
                !name.contains('/') &&
                !name.contains('\\') &&
                !name.contains('\u0000')
        ) {
            "Unsafe entry name: '$name'"
        }
    }
}
