package com.example.movetasker.util

import com.example.movetasker.data.entity.FileObservation
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.storage.StorageEndpoint
import com.example.movetasker.storage.StorageItem

/** One observation per source identity per run. Only information from an earlier run can qualify a file. */
internal class FileStabilityScan(
    private val rule: RuleEntity,
    private val store: RuleExecutionStore,
    observations: List<FileObservation>,
    private val elapsedRealtimeMillis: () -> Long
) {
    private val previous = observations.associateBy { it.sourceKey }.toMutableMap()
    private val unseen = previous.keys.toMutableSet()
    private val changed = mutableMapOf<String, FileObservation>()
    var waitingForStability = 0
        private set

    suspend fun isReady(key: String, item: StorageItem): Boolean {
        unseen.remove(key)
        val old = previous[key]
        val incomplete = item.isPartial || item.name.endsWith(".part", ignoreCase = true) ||
            item.name.endsWith(".crdownload", ignoreCase = true)
        val usable = !incomplete && item.size >= 0 && item.lastModified > 0
        val now = elapsedRealtimeMillis()
        if (usable && old != null && old.size == item.size && old.modified == item.lastModified &&
            now >= old.unchangedSince
        ) {
            if (now - old.unchangedSince >= MIN_STABLE_MILLIS) return true
            waitingForStability++
            return false
        }

        forget(key)
        if (usable) changed[key] = FileObservation(rule.id, key, item.size, item.lastModified, now)
        if (!incomplete) waitingForStability++
        return false
    }

    /** Earlier files in the same directory can take long enough to make the listing stale. */
    suspend fun recheck(key: String, source: StorageEndpoint, listed: StorageItem): Boolean {
        val current = source.statFile(listed)
        if (current == null || current.isDirectory || current.name != listed.name || current.nativeRef != listed.nativeRef) {
            forget(key)
            return false
        }
        return isReady(key, current)
    }

    private suspend fun forget(key: String) {
        if (previous.remove(key) != null) {
            // A cancelled run must not leave a qualified sample if a partial file later returns
            // to its earlier size and modification time.
            store.applyFileObservations(rule, emptyList(), listOf(key))
        }
        changed.remove(key)
    }

    // Retire the sample before the filesystem changes. A replacement must wait even if the
    // process stops immediately after a successful rename or deletion.
    suspend fun beforeMove(key: String) = forget(key)

    suspend fun finish(pruneMissing: Boolean) {
        val missing = if (pruneMissing) unseen else emptySet()
        if (changed.isNotEmpty() || missing.isNotEmpty()) {
            store.applyFileObservations(rule, changed.values.toList(), missing)
        }
    }

    companion object {
        const val MIN_STABLE_MILLIS = 60_000L
    }
}
