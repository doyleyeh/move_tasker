package com.example.movetasker.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.FileObserver
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.example.movetasker.MoveTaskerApplication
import com.example.movetasker.R
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.repository.MoveTaskerRepository
import com.example.movetasker.storage.EndpointResolver
import com.example.movetasker.storage.TEMP_FILE_PREFIX
import com.example.movetasker.util.PermissionHelper
import com.example.movetasker.util.RuleExecutor
import com.example.movetasker.util.scanEnabledRules
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File

class FileWatchService : Service() {
    private val channelId = "move_tasker_monitor_channel"
    private val notificationId = 101
    private val serviceJob = SupervisorJob()
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Unhandled coroutine exception in FileWatchService", throwable)
    }
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob + exceptionHandler)
    private lateinit var repository: MoveTaskerRepository
    private lateinit var ruleExecutor: RuleExecutor
    private lateinit var debounceScheduler: RuleDebounceScheduler

    private val observerLock = Any()
    private val watchGroups = mutableMapOf<Long, RuleWatchGroup>()
    private var isDestroyed = false

    private fun canMonitor(): Boolean {
        val app = application as MoveTaskerApplication
        return app.preferenceManager.isMoveTaskerEnabled() && PermissionHelper.hasAllFilesAccess(this)
    }

    private fun startWatching() {
        val app = application as MoveTaskerApplication
        repository = app.repository
        ruleExecutor = app.ruleExecutor
        debounceScheduler = RuleDebounceScheduler(
            scope = serviceScope,
            debounceMs = DEBOUNCE_MS,
            onTrigger = { ruleId ->
                executeRuleById(ruleId)
            },
            onError = { ruleId, throwable ->
                Log.e(TAG, "Debounced trigger failed for rule $ruleId", throwable)
            }
        )
        serviceScope.launch {
            repository.getEnabledRules().collectLatest { rules ->
                rebuildObservers(rules)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A startForegroundService request must be acknowledged even if it became stale.
        startForeground(notificationId, createNotification())
        if (!canMonitor()) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!::debounceScheduler.isInitialized) startWatching()
        return START_STICKY
    }

    override fun onDestroy() {
        val groupsToStop = synchronized(observerLock) {
            isDestroyed = true
            val copy = watchGroups.values.toList()
            watchGroups.clear()
            copy
        }
        groupsToStop.forEach { it.stop() }
        if (::debounceScheduler.isInitialized) {
            debounceScheduler.cancelAll()
        }
        serviceJob.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Move Tasker Monitor",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Monitoring folders for new files"
            }
            manager.createNotificationChannel(channel)
        }
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("Move Tasker")
            .setContentText("Monitoring folders for new files...")
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .build()
    }

    private fun rebuildObservers(rules: List<RuleEntity>) {
        val (previousRuleIds, oldGroups) = synchronized(observerLock) {
            if (isDestroyed) return
            val prevIds = watchGroups.keys.toSet()
            val copy = watchGroups.values.toList()
            watchGroups.clear()
            prevIds to copy
        }
        oldGroups.forEach { it.stop() }

        if (!canMonitor()) {
            previousRuleIds.forEach { debounceScheduler.cancel(it) }
            return
        }

        val newGroups = mutableMapOf<Long, RuleWatchGroup>()
        for (rule in rules) {
            if (!rule.enabled) continue
            val hasSource = rule.sourcePath.isNotBlank() || !rule.sourceUri.isNullOrBlank()
            val hasDestination = rule.destinationPath.isNotBlank() || !rule.destinationUri.isNullOrBlank()
            if (!hasSource || !hasDestination) continue

            val sourceEndpoint = try {
                EndpointResolver.resolveSource(this, rule)
            } catch (_: Throwable) {
                null
            } ?: continue

            if (!sourceEndpoint.supportsRealtimeWatch) continue
            val localRoot = sourceEndpoint.localRootDir ?: continue
            if (!localRoot.exists() || !localRoot.isDirectory) continue

            newGroups[rule.id] = RuleWatchGroup(
                ruleId = rule.id,
                rootDir = localRoot,
                includeSubfolders = rule.includeSubfolders
            )
        }

        val removedRuleIds = previousRuleIds - newGroups.keys
        removedRuleIds.forEach { debounceScheduler.cancel(it) }

        val registered = synchronized(observerLock) {
            if (isDestroyed) {
                false
            } else {
                watchGroups.putAll(newGroups)
                true
            }
        }

        if (!registered) {
            newGroups.keys.forEach { debounceScheduler.cancel(it) }
            return
        }

        newGroups.values.forEach { it.start() }
    }

    private suspend fun executeRuleById(ruleId: Long) {
        try {
            scanEnabledRules(::canMonitor, { listOf(ruleId) }, repository::getRuleById) { latestRule ->
                ruleExecutor.executeRule(latestRule, respectWifiOnly = true, skipIfLocked = false)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to execute debounced rule $ruleId", t)
        }
    }

    @Suppress("DEPRECATION")
    private fun createFileObserver(
        dir: File,
        mask: Int,
        onEventCallback: (event: Int, path: String?) -> Unit
    ): FileObserver {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            object : FileObserver(dir, mask) {
                override fun onEvent(event: Int, path: String?) {
                    onEventCallback(event, path)
                }
            }
        } else {
            object : FileObserver(dir.absolutePath, mask) {
                override fun onEvent(event: Int, path: String?) {
                    onEventCallback(event, path)
                }
            }
        }
    }

    private inner class RuleWatchGroup(
        private val ruleId: Long,
        private val rootDir: File,
        private val includeSubfolders: Boolean
    ) {
        private val groupLock = Any()
        private val dirObservers = LinkedHashMap<String, FileObserver>()
        @Volatile
        private var stopped = false

        fun start() {
            attachDirectoryTree(startDir = rootDir, startDepth = 0, recursive = includeSubfolders)
        }

        fun stop() {
            val toStop = synchronized(groupLock) {
                if (stopped) return
                stopped = true
                val copy = dirObservers.values.toList()
                dirObservers.clear()
                copy
            }
            toStop.forEach { observer ->
                try {
                    observer.stopWatching()
                } catch (_: Throwable) {
                }
            }
        }

        private fun attachDirectoryTree(startDir: File, startDepth: Int, recursive: Boolean) {
            val alreadyWatched = synchronized(groupLock) {
                if (stopped || dirObservers.size >= MAX_OBSERVERS_PER_RULE) return
                dirObservers.keys.toSet()
            }

            val remainingDepth = (RuleExecutor.MAX_DEPTH - startDepth).coerceAtLeast(0)
            val dirsToWatch = FileWatchEventHelper.collectWatchableDirectories(
                rootDir = startDir,
                includeSubfolders = recursive,
                maxDirectories = MAX_OBSERVERS_PER_RULE,
                maxDepth = remainingDepth,
                alreadyWatchedCanonicalPaths = alreadyWatched
            )
            if (dirsToWatch.isEmpty()) return

            for (dir in dirsToWatch) {
                val canonical = FileWatchEventHelper.canonicalPathOrAbsolute(dir)
                val depth = computeDepth(dir, startDir, startDepth)
                val observer = createFileObserver(dir, FileWatchEventHelper.WATCH_MASK) { event, path ->
                    handleObserverEvent(dir, depth, event, path)
                }

                synchronized(groupLock) {
                    if (stopped ||
                        dirObservers.size >= MAX_OBSERVERS_PER_RULE ||
                        dirObservers.containsKey(canonical)
                    ) {
                        return@synchronized
                    }
                    try {
                        observer.startWatching()
                        dirObservers[canonical] = observer
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        private fun handleObserverEvent(
            watchedDir: File,
            watchedDepth: Int,
            event: Int,
            path: String?
        ) {
            if (stopped) return
            if (path.isNullOrBlank() || path.startsWith(TEMP_FILE_PREFIX)) return

            if (includeSubfolders && FileWatchEventHelper.isSubdirEvent(event)) {
                val childDir = File(watchedDir, path)
                if (childDir.exists() &&
                    childDir.isDirectory &&
                    !FileWatchEventHelper.isSymbolicLinkSafe(childDir) &&
                    watchedDepth < RuleExecutor.MAX_DEPTH
                ) {
                    attachDirectoryTree(
                        startDir = childDir,
                        startDepth = watchedDepth + 1,
                        recursive = true
                    )
                    if (!stopped && !childDir.listFiles().isNullOrEmpty()) {
                        debounceScheduler.schedule(ruleId)
                    }
                }
            }

            if (stopped) return
            val isDirEvent = (event and FileWatchEventHelper.ISDIR) != 0
            if (FileWatchEventHelper.shouldTriggerTransfer(event) && (!isDirEvent || includeSubfolders)) {
                debounceScheduler.schedule(ruleId)
            }
        }

        private fun computeDepth(dir: File, startDir: File, startDepth: Int): Int {
            val startPath = startDir.toPath().toAbsolutePath().normalize()
            val dirPath = dir.toPath().toAbsolutePath().normalize()
            return try {
                val rel = startPath.relativize(dirPath)
                if (rel.toString().isEmpty()) startDepth else startDepth + rel.nameCount
            } catch (_: IllegalArgumentException) {
                startDepth
            }
        }
    }

    companion object {
        private const val TAG = "FileWatchService"
        const val DEBOUNCE_MS = 1_500L
        const val MAX_OBSERVERS_PER_RULE = FileWatchEventHelper.MAX_OBSERVERS_PER_RULE
    }
}
