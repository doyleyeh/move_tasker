package com.example.movetasker.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.movetasker.MoveTaskerApplication
import com.example.movetasker.data.entity.ConflictPolicy
import com.example.movetasker.data.entity.FileTypeFilter
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.entity.TransferMode
import com.example.movetasker.data.repository.MoveTaskerRepository
import com.example.movetasker.util.MoveTaskerPreferenceManager
import com.example.movetasker.util.RuleExecutor
import com.example.movetasker.util.RuleRunResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class RulesViewModel(application: Application) : AndroidViewModel(application) {
    private val repository: MoveTaskerRepository
    private val preferenceManager: MoveTaskerPreferenceManager
    private val ruleExecutor: RuleExecutor

    internal val loadedRules: StateFlow<List<RuleEntity>?>
    val rules: StateFlow<List<RuleEntity>>
    val moveTaskerEnabled: StateFlow<Boolean>

    init {
        val app = getApplication<MoveTaskerApplication>()
        repository = app.repository
        preferenceManager = app.preferenceManager
        ruleExecutor = app.ruleExecutor
        loadedRules = repository.getRules()
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
        rules = loadedRules
            .map { it.orEmpty() }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
        moveTaskerEnabled = preferenceManager.moveTaskerEnabledFlow()
            .stateIn(viewModelScope, SharingStarted.Eagerly, preferenceManager.isMoveTaskerEnabled())
    }

    fun toggleRule(rule: RuleEntity, enabled: Boolean) {
        viewModelScope.launch {
            repository.setRuleEnabled(rule.id, enabled)
        }
    }

    fun deleteRule(rule: RuleEntity) {
        viewModelScope.launch { repository.deleteRule(rule) }
    }

    fun saveRule(
        id: Long,
        name: String,
        source: String,
        destination: String,
        sourceUri: String? = null,
        destinationUri: String? = null,
        typeFilter: FileTypeFilter,
        extensions: String?,
        enabled: Boolean,
        transferMode: TransferMode = TransferMode.MOVE,
        includeSubfolders: Boolean = false,
        conflictPolicy: ConflictPolicy = ConflictPolicy.RENAME,
        wifiOnly: Boolean = false
    ) {
        val trimmedName = name.trim()
        val trimmedSource = source.trim()
        val trimmedDestination = destination.trim()
        val normalizedSourceUri = sourceUri?.trim()?.ifEmpty { null }
        val normalizedDestinationUri = destinationUri?.trim()?.ifEmpty { null }
        if (trimmedName.isBlank() ||
            (trimmedSource.isBlank() && normalizedSourceUri == null) ||
            (trimmedDestination.isBlank() && normalizedDestinationUri == null)
        ) {
            return
        }
        val rule = RuleEntity(
            id = id,
            name = trimmedName,
            sourcePath = trimmedSource,
            destinationPath = trimmedDestination,
            fileTypeFilter = typeFilter,
            extensionsFilter = extensions?.trim()?.ifEmpty { null },
            enabled = enabled,
            sourceUri = normalizedSourceUri,
            destinationUri = normalizedDestinationUri,
            transferMode = transferMode,
            includeSubfolders = includeSubfolders,
            conflictPolicy = conflictPolicy,
            wifiOnly = wifiOnly
        )
        viewModelScope.launch {
            if (id == 0L) {
                repository.insertRule(rule)
            } else {
                repository.updateRule(rule)
            }
        }
    }

    fun observeRule(id: Long) = repository.observeRule(id)

    fun setMoveTaskerEnabled(enabled: Boolean) {
        preferenceManager.setMoveTaskerEnabled(enabled)
    }

    fun runRuleOnce(rule: RuleEntity, onComplete: (RuleRunResult) -> Unit = {}) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                ruleExecutor.executeRule(
                    rule = rule,
                    respectWifiOnly = false,
                    skipIfLocked = false
                )
            }
            onComplete(result)
        }
    }

}
