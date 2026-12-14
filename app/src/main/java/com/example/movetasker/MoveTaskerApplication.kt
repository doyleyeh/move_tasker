package com.example.movetasker

import android.app.Application
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.example.movetasker.data.local.AppDatabase
import com.example.movetasker.data.repository.MoveTaskerRepository
import com.example.movetasker.storage.EndpointResolver
import com.example.movetasker.util.MoveTaskerPreferenceManager
import com.example.movetasker.util.NetworkPolicy
import com.example.movetasker.util.PermissionHelper
import com.example.movetasker.util.RuleExecutor

class MoveTaskerApplication : Application() {
    val database: AppDatabase by lazy { AppDatabase.getInstance(this) }
    val repository: MoveTaskerRepository by lazy {
        MoveTaskerRepository(database.ruleDao(), database.moveLogDao(), database.copiedRecordDao())
    }
    val preferenceManager: MoveTaskerPreferenceManager by lazy {
        MoveTaskerPreferenceManager(this)
    }
    val ruleExecutor: RuleExecutor by lazy {
        RuleExecutor(
            store = repository,
            endpointFactory = { rule ->
                EndpointResolver.resolveSource(this, rule) to EndpointResolver.resolveDestination(this, rule)
            },
            isWifiConnected = { NetworkPolicy.isWifiConnected(this) },
            hasLocalStoragePermission = { PermissionHelper.hasAllFilesAccess(this) }
        )
    }

    override fun onCreate() {
        super.onCreate()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                ruleExecutor.recoverInterruptedMoves { EndpointResolver.resolveSource(this@MoveTaskerApplication, it) }
            } catch (e: Exception) {
                Log.e("MoveTasker", "Interrupted move recovery could not run", e)
            }
        }
    }
}
