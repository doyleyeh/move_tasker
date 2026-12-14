package com.example.movetasker.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.nio.file.Files

class RuleDebounceScheduler<K>(
    private val scope: CoroutineScope,
    private val debounceMs: Long = 1_500L,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onTrigger: suspend (K, Set<String>) -> Unit,
    private val onError: (K, Throwable) -> Unit = { _, _ -> }
) {
    init {
        require(debounceMs >= 0L) { "debounceMs must be non-negative" }
    }

    private class Batch {
        // Monotonic deadlines stay ordered: a repeated path moves to the end.
        val deadlines = LinkedHashMap<String, Long>()
        var dispatched = mutableSetOf<String>()
        var job: Job? = null
    }

    private val lock = Any()
    private val pending = mutableMapOf<K, Batch>()

    fun schedule(key: K, relativePath: String) {
        synchronized(lock) {
            val batch = pending.getOrPut(key) { Batch() }
            batch.dispatched.remove(relativePath)
            batch.deadlines.remove(relativePath)
            batch.deadlines[relativePath] = nowMillis() + debounceMs
            if (batch.job == null) {
                batch.job = scope.launch { drain(key, batch) }
            }
        }
    }

    private suspend fun drain(key: K, batch: Batch) {
        try {
            while (true) {
                val ready = LinkedHashSet<String>()
                val waitMs = synchronized(lock) {
                    if (pending[key] !== batch) return
                    if (batch.deadlines.isEmpty()) {
                        pending.remove(key)
                        return
                    }
                    val now = nowMillis()
                    val iterator = batch.deadlines.iterator()
                    var remaining = 0L
                    while (iterator.hasNext()) {
                        val (path, deadline) = iterator.next()
                        remaining = deadline - now
                        if (remaining > 0L) break
                        ready.add(path)
                        iterator.remove()
                    }
                    if (ready.isNotEmpty()) batch.dispatched = ready.toMutableSet()
                    remaining
                }
                if (ready.isEmpty()) {
                    delay(waitMs)
                } else {
                    try {
                        onTrigger(key, ready)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        onError(key, t)
                    }
                }
            }
        } finally {
            synchronized(lock) {
                if (pending[key] === batch) pending.remove(key)
            }
        }
    }

    fun discard(key: K, relativePath: String) {
        synchronized(lock) {
            pending[key]?.let {
                it.deadlines.remove(relativePath)
                it.dispatched.remove(relativePath)
            }
        }
    }

    fun discardDirectory(key: K, relativeDir: String) {
        val prefix = "$relativeDir/"
        synchronized(lock) {
            pending[key]?.let {
                it.deadlines.keys.removeAll { path -> path == relativeDir || path.startsWith(prefix) }
                it.dispatched.removeAll { path -> path == relativeDir || path.startsWith(prefix) }
            }
        }
    }

    fun isDispatched(key: K, relativePath: String): Boolean =
        synchronized(lock) { pending[key]?.dispatched?.contains(relativePath) == true }

    fun cancel(key: K) {
        val batch = synchronized(lock) { pending.remove(key) }
        batch?.job?.cancel()
    }

    fun cancelAll() {
        val batches = synchronized(lock) {
            pending.values.toList().also { pending.clear() }
        }
        batches.forEach { it.job?.cancel() }
    }

    internal fun pendingCount(): Int = synchronized(lock) { pending.size }
}

object FileWatchEventHelper {
    // Explicit integer constants matching android.os.FileObserver / Linux inotify
    // so pure JVM tests can verify event handling without Robolectric.
    const val CLOSE_WRITE: Int = 0x00000008
    const val MOVED_TO: Int = 0x00000080
    const val MOVED_FROM: Int = 0x00000040
    const val CREATE: Int = 0x00000100
    const val DELETE: Int = 0x00000200
    const val DELETE_SELF: Int = 0x00000400
    const val MOVE_SELF: Int = 0x00000800
    const val ISDIR: Int = 0x40000000
    const val ALL_EVENTS: Int = 0x00000FFF

    const val MAX_OBSERVERS_PER_RULE: Int = 64
    const val DEFAULT_MAX_DEPTH: Int = 32

    fun shouldTriggerTransfer(rawEvent: Int): Boolean {
        val masked = rawEvent and ALL_EVENTS
        return (rawEvent and ISDIR) == 0 && (masked and (CLOSE_WRITE or MOVED_TO)) != 0
    }

    fun isSubdirEvent(rawEvent: Int): Boolean {
        if ((rawEvent and ISDIR) == 0) return false
        val masked = rawEvent and ALL_EVENTS
        return (masked and (CREATE or MOVED_TO)) != 0
    }

    fun collectWatchableDirectories(
        rootDir: File,
        includeSubfolders: Boolean,
        maxDirectories: Int = MAX_OBSERVERS_PER_RULE,
        maxDepth: Int = DEFAULT_MAX_DEPTH,
        alreadyWatchedCanonicalPaths: Set<String> = emptySet()
    ): List<File> {
        if (maxDirectories <= 0 || !rootDir.exists() || !rootDir.isDirectory) {
            return emptyList()
        }

        val visited = alreadyWatchedCanonicalPaths.toMutableSet()
        if (visited.size >= maxDirectories) {
            return emptyList()
        }

        val result = mutableListOf<File>()
        val rootCanonical = canonicalPathOrAbsolute(rootDir)
        if (visited.add(rootCanonical)) {
            result.add(rootDir)
        }

        if (!includeSubfolders || visited.size >= maxDirectories) {
            return result
        }

        val queue = ArrayDeque<Pair<File, Int>>()
        val enqueued = mutableSetOf(rootCanonical)
        queue.addLast(rootDir to 0)

        while (queue.isNotEmpty() && visited.size < maxDirectories) {
            val (currentDir, depth) = queue.removeFirst()
            if (depth >= maxDepth) continue

            val children = currentDir.listFiles()?.sortedBy { it.name } ?: continue
            for (child in children) {
                if (visited.size >= maxDirectories) break
                if (!child.isDirectory || isSymbolicLinkSafe(child)) continue

                val childCanonical = canonicalPathOrAbsolute(child)
                if (visited.add(childCanonical)) {
                    result.add(child)
                }
                if (enqueued.add(childCanonical)) {
                    queue.addLast(child to (depth + 1))
                }
            }
        }

        return result
    }

    internal fun canonicalPathOrAbsolute(file: File): String {
        return try {
            file.canonicalPath
        } catch (_: IOException) {
            file.absolutePath
        }
    }

    internal fun isSymbolicLinkSafe(file: File): Boolean {
        return try {
            Files.isSymbolicLink(file.toPath())
        } catch (_: Throwable) {
            false
        }
    }
}
