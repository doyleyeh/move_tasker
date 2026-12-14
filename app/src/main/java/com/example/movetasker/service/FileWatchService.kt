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
import com.example.movetasker.util.FileRuleEvaluator
import com.example.movetasker.util.PermissionHelper
import com.example.movetasker.util.RuleExecutor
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

    private lateinit var debounceScheduler: RuleDebounceScheduler<WatchedRule>

    private val watches = RuleDirectoryWatches(
        observe = ::observeDirectory,
        onFile = { watch, event, path ->
            if (FileRuleEvaluator.matches(watch.rule, path.substringAfterLast('/'), isDirectory = false)) {
                if (FileWatchEventHelper.shouldTriggerTransfer(event)) {
                    debounceScheduler.schedule(watch, path)
                } else {
                    debounceScheduler.discard(watch, path)
                }
            }
        },
        onInvalidate = { watch, path ->
            if (path.isEmpty()) debounceScheduler.cancel(watch)
            else debounceScheduler.discardDirectory(watch, path)
        }
    )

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
            onTrigger = { watch, paths ->
                ruleExecutor.executeObservedFiles(
                    watch.rule, watch.sourceIdentity, paths,
                    isPathCurrent = { debounceScheduler.isDispatched(watch, it) }
                ) {
                    canMonitor() && repository.getRuleById(watch.rule.id) == watch.rule
                }
            },
            onError = { watch, throwable ->
                Log.e(TAG, "Debounced trigger failed for rule ${watch.rule.id}", throwable)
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
        watches.close()
        if (::debounceScheduler.isInitialized) {
            debounceScheduler.cancelAll()
        }
        serviceJob.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            channelId,
            "Move Tasker Monitor",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Monitoring folders for new files"
        }
        manager.createNotificationChannel(channel)
        return NotificationCompat.Builder(this, channelId)
            .setContentTitle("Move Tasker")
            .setContentText("Monitoring folders for new files...")
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .build()
    }

    private fun rebuildObservers(rules: List<RuleEntity>) {
        if (!canMonitor()) {
            watches.replace(emptySet())
            debounceScheduler.cancelAll()
            return
        }
        val newRules = mutableSetOf<WatchedRule>()
        for (rule in rules) {
            if (!rule.enabled) continue
            val hasSource = rule.sourcePath.isNotBlank() || !rule.sourceUri.isNullOrBlank()
            val hasDestination = rule.destinationPath.isNotBlank() || !rule.destinationUri.isNullOrBlank()
            if (!hasSource || !hasDestination) continue

            val source = try {
                EndpointResolver.resolveSource(this, rule)
            } catch (_: Exception) {
                continue
            }
            if (source.supportsRealtimeWatch && source.localRootDir != null) {
                newRules.add(WatchedRule(rule, source.canonicalIdentity))
            }
        }
        watches.replace(newRules)
    }

    companion object {
        private const val TAG = "FileWatchService"
        const val DEBOUNCE_MS = 1_500L
    }
}

@Suppress("DEPRECATION")
internal fun observeDirectory(dir: File, callback: (Int, String?) -> Unit): AutoCloseable {
    val mask = FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.CREATE or
        FileObserver.MOVED_FROM or FileObserver.DELETE or FileObserver.DELETE_SELF or FileObserver.MOVE_SELF
    val observer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        object : FileObserver(dir, mask) {
            override fun onEvent(event: Int, path: String?) = callback(event, path)
        }
    } else {
        object : FileObserver(dir.absolutePath, mask) {
            override fun onEvent(event: Int, path: String?) = callback(event, path)
        }
    }
    observer.startWatching()
    return AutoCloseable { observer.stopWatching() }
}
