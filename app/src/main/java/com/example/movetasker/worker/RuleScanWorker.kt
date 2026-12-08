package com.example.movetasker.worker

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.example.movetasker.MoveTaskerApplication
import com.example.movetasker.util.scanEnabledRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

class RuleScanWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as? MoveTaskerApplication ?: return@withContext Result.failure()
        scanEnabledRules(
            canRun = { !isStopped && app.preferenceManager.isMoveTaskerEnabled() },
            listRuleIds = { app.repository.getEnabledRulesOnce().map { it.id } },
            currentRule = app.repository::getRuleById
        ) { rule ->
            app.ruleExecutor.executeRule(rule, respectWifiOnly = true, skipIfLocked = true)
        }
        Result.success()
    }

    companion object {
        private const val WORK_NAME = "rule-scan-worker"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<RuleScanWorker>(30, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }
}
