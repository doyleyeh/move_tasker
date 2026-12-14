package com.example.movetasker.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.movetasker.MoveTaskerApplication
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.repository.MoveTaskerRepository
import com.example.movetasker.util.MoveTaskerPreferenceManager
import com.example.movetasker.util.RuleExecutor
import com.example.movetasker.util.RuleCycleException
import com.example.movetasker.util.RuleRunResult
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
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
    private var editorSave: Pair<String, Deferred<String?>>? = null

    internal fun pendingEditorSave(key: String): Deferred<String?>? =
        editorSave?.takeIf { it.first == key }?.second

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

    suspend fun toggleRule(rule: RuleEntity, enabled: Boolean): String? =
        editRule { repository.setRuleEnabled(rule.id, enabled) }

    fun deleteRule(rule: RuleEntity) {
        viewModelScope.launch { repository.deleteRule(rule) }
    }

    fun saveRule(draft: RuleEntity, editorKey: String? = null): Deferred<String?> = viewModelScope.async {
        val rule = draft.normalizedDraft()
        if (rule.name.isBlank() ||
            (rule.sourcePath.isBlank() && rule.sourceUri == null) ||
            (rule.destinationPath.isBlank() && rule.destinationUri == null)
        ) {
            return@async "Enter a rule name, source and destination."
        }
        editRule {
            if (rule.id == 0L) {
                repository.insertRule(rule)
            } else {
                repository.updateRule(rule)
            }
        }
    }.also { request -> if (editorKey != null) editorSave = editorKey to request }

    private suspend fun editRule(action: suspend () -> Unit): String? = try {
        action()
        null
    } catch (error: RuleCycleException) {
        error.message
    } catch (error: android.database.sqlite.SQLiteException) {
        "Could not save this rule. Check device storage and try again."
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

internal data class InterruptedEditorSave(val message: String, val existingId: Long? = null, val canRetry: Boolean = true)

internal fun recoverEditorSave(draft: RuleEntity, previousMaxId: Long, rules: List<RuleEntity>): InterruptedEditorSave {
    if (draft.id != 0L) return InterruptedEditorSave("The app restarted during save. Review your draft and tap Save to confirm.", draft.id)
    val normalized = draft.normalizedDraft()
    val matches = rules.filter { it.id > previousMaxId && it.copy(id = 0L) == normalized }
    return when (matches.size) {
        0 -> InterruptedEditorSave("The app restarted during save. Your draft is here. Tap Save to try again.")
        1 -> InterruptedEditorSave("A matching rule was saved. Save updates that rule, or cancel to return to the list.", matches.single().id)
        else -> InterruptedEditorSave("Several matching rules were added. Return to the rules list to choose which one to edit.", canRetry = false)
    }
}

private fun RuleEntity.normalizedDraft() = copy(
    name = name.trim(), sourcePath = sourcePath.trim(), destinationPath = destinationPath.trim(),
    sourceUri = sourceUri?.trim()?.ifEmpty { null }, destinationUri = destinationUri?.trim()?.ifEmpty { null },
    extensionsFilter = extensionsFilter?.trim()?.ifEmpty { null }
)
