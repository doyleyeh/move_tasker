package com.example.movetasker.util

import com.example.movetasker.data.entity.RuleEntity
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal suspend fun scanEnabledRules(
    canRun: () -> Boolean,
    listRuleIds: suspend () -> List<Long>,
    currentRule: suspend (Long) -> RuleEntity?,
    run: suspend (RuleEntity) -> Unit
) {
    if (!canRun()) return
    for (id in listRuleIds()) {
        currentCoroutineContext().ensureActive()
        val rule = currentRule(id) ?: continue
        if (!canRun()) return
        if (rule.enabled) run(rule)
    }
}
