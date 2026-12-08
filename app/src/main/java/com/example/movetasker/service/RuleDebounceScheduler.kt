package com.example.movetasker.service

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.nio.file.Files

class RuleDebounceScheduler(
    private val scope: CoroutineScope,
    private val debounceMs: Long = 1_500L,
    private val onTrigger: suspend (Long) -> Unit,
    private val onError: (Long, Throwable) -> Unit = { _, _ -> }
) {
    init {
        require(debounceMs >= 0L) { "debounceMs must be non-negative" }
    }

    private val lock = Any()
    private val pendingJobs = mutableMapOf<Long, Job>()

    fun schedule(ruleId: Long) {
        val previous: Job?
        var created: Job? = null
        synchronized(lock) {
            previous = pendingJobs.remove(ruleId)
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    delay(debounceMs)
                    val shouldRun = synchronized(lock) {
                        if (pendingJobs[ruleId] === created) {
                            pendingJobs.remove(ruleId)
                            true
                        } else {
                            false
                        }
                    }
                    if (shouldRun) {
                        try {
                            onTrigger(ruleId)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            onError(ruleId, t)
                        }
                    }
                } finally {
                    synchronized(lock) {
                        if (pendingJobs[ruleId] === created) {
                            pendingJobs.remove(ruleId)
                        }
                    }
                }
            }
            created = job
            if (!job.isCompleted) {
                pendingJobs[ruleId] = job
            }
        }
        previous?.cancel()
        created?.start()
    }

    fun cancel(ruleId: Long) {
        val job = synchronized(lock) {
            pendingJobs.remove(ruleId)
        }
        job?.cancel()
    }

    fun cancelAll() {
        val jobs = synchronized(lock) {
            val copy = pendingJobs.values.toList()
            pendingJobs.clear()
            copy
        }
        jobs.forEach { it.cancel() }
    }

    internal fun pendingCount(): Int = synchronized(lock) { pendingJobs.size }
}

object FileWatchEventHelper {
    // Explicit integer constants matching android.os.FileObserver / Linux inotify
    // so pure JVM tests can verify event handling without Robolectric.
    const val CLOSE_WRITE: Int = 0x00000008
    const val MOVED_TO: Int = 0x00000080
    const val CREATE: Int = 0x00000100
    const val ISDIR: Int = 0x40000000
    const val ALL_EVENTS: Int = 0x00000FFF
    const val WATCH_MASK: Int = CLOSE_WRITE or MOVED_TO or CREATE

    const val MAX_OBSERVERS_PER_RULE: Int = 64
    const val DEFAULT_MAX_DEPTH: Int = 32

    fun shouldTriggerTransfer(rawEvent: Int): Boolean {
        val masked = rawEvent and ALL_EVENTS
        return (masked and (CLOSE_WRITE or MOVED_TO)) != 0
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
