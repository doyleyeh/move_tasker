package com.example.movetasker.worker

import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.util.scanEnabledRules
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class RuleScanWorkerTest {
    private fun rule(id: Long) = RuleEntity(id = id, name = "Rule $id", sourcePath = "a", destinationPath = "b")

    @Test
    fun staleWorkerAfterGlobalDisableDoesNotLoadOrRunRules() = runTest {
        scanEnabledRules({ false }, { error("Loaded while disabled") }, { error("Unexpected lookup") }) {
            error("Ran while disabled")
        }
    }

    @Test
    fun scanUsesCurrentRulesAndStopsWhenAutomationIsDisabled() = runTest {
        val rules = (1L..4L).associateWith { rule(it) }.toMutableMap()
        val ran = mutableListOf<Long>()
        var enabled = true
        scanEnabledRules({ enabled }, { rules.keys.toList() }, rules::get) { current ->
            ran += current.id
            if (current.id == 1L) rules[2] = rule(2).copy(enabled = false)
            if (current.id == 3L) enabled = false
        }
        assertEquals(listOf(1L, 3L), ran)
    }

    @Test
    fun queuedSingleRuleCannotRunIfMonitoringStopsDuringLookup() = runTest {
        var enabled = true
        scanEnabledRules({ enabled }, { listOf(1L) }, {
            enabled = false
            rule(it)
        }) { error("Ran a debounced rule after automation stopped") }
    }
}
