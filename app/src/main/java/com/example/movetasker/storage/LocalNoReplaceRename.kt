package com.example.movetasker.storage

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files

internal object LocalNoReplaceRename {
    private val isWindows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
    private val nativeAvailable by lazy {
        try {
            System.loadLibrary("movetasker_files")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    private external fun renameNative(source: ByteArray, target: ByteArray): Int

    fun move(source: File, target: File) {
        // A failed kernel rename leaves both directory entries untouched.
        val unsupported = AtomicMoveNotSupportedException(source.path, target.path, "No atomic no-replace rename on this mount")
        if (isWindows) {
            // OpenJDK uses MoveFileEx without REPLACE_EXISTING on the same volume. Avoid its
            // cross-volume copy/delete fallback because the source pathname could be replaced.
            val targetParent = target.absoluteFile.parentFile ?: throw unsupported
            if (Files.getFileStore(source.toPath()) != Files.getFileStore(targetParent.toPath())) {
                throw unsupported
            }
            Files.move(source.toPath(), target.toPath())
            return
        }
        if (!nativeAvailable) throw unsupported
        val result = renameNative(pathBytes(source), pathBytes(target))
        when (result) {
            0 -> return
            -1 -> throw FileAlreadyExistsException(target.path)
            -2 -> throw unsupported
            else -> throw IOException("Cannot rename '${source.path}' to '${target.path}' (errno $result)")
        }
    }

    private fun pathBytes(file: File): ByteArray {
        val path = file.absolutePath
        require('\u0000' !in path) { "Invalid file path" }
        return (path + '\u0000').toByteArray(Charsets.UTF_8)
    }
}
