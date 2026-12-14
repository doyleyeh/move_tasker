package com.example.movetasker.util

import com.example.movetasker.data.entity.ConflictPolicy
import com.example.movetasker.data.entity.RuleEntity
import com.example.movetasker.data.entity.TransferMode
import com.example.movetasker.storage.EndpointResolver
import com.example.movetasker.storage.EndpointResolver.RuleFolder

internal const val RULE_CYCLE_MESSAGE =
    "These rules can send the same file back to an earlier folder. Change a folder or file filter, or disable one rule."

internal class RuleCycleException : IllegalArgumentException(RULE_CYCLE_MESSAGE)

internal object RuleCycles {
    private data class Route(
        val from: Int, val to: Int, val pop: List<String>, val push: List<String>,
        val repeatsAfterCopy: Boolean
    )

    fun wouldCycle(rule: RuleEntity, otherEnabledRules: List<RuleEntity>): Boolean {
        if (!rule.enabled) return false
        val rules = listOf(rule) + otherEnabledRules.filter { it.enabled && it.id != rule.id }
        if (rules.size < 2 || rules.all { it.transferMode == TransferMode.COPY && it.conflictPolicy != ConflictPolicy.RENAME }) {
            return false
        }
        val inputs = rules.map { EndpointResolver.ruleFolder(it.sourcePath, it.sourceUri) }
        val outputs = rules.map { EndpointResolver.ruleFolder(it.destinationPath, it.destinationUri) }
        val others = 1 until rules.size
        if (others.none { route(rules, 0, it, outputs[0], inputs[it]) != null } ||
            others.none { route(rules, it, 0, outputs[it], inputs[0]) != null }) return false
        val routes = rules.indices.flatMap { from ->
            rules.indices.filter { it != from }.mapNotNull { to -> route(rules, from, to, outputs[from], inputs[to]) }
        }
        // Explicit extensions and one representative per built-in type cover the evaluator.
        val extensions = mutableSetOf("jpg", "mp4", "pdf", "")
        rules.forEach { extensions.addAll(FileRuleEvaluator.customExtensions(it)) }
        val tested = mutableSetOf<List<Boolean>>()
        return extensions.any { extension ->
            val name = if (extension.isEmpty()) "file" else "file.$extension"
            val matches = rules.map { FileRuleEvaluator.matches(it, name, isDirectory = false) }
            if (!matches[0] || !tested.add(matches)) return@any false
            val compatible = routes.filter { matches[it.from] && matches[it.to] }
            // A MOVE-only loop can empty every input even with SKIP. A mixed loop must
            // also contain an operation that can repeat despite retained COPY inputs.
            hasLoop(rules, compatible.filter { rules[it.from].transferMode == TransferMode.MOVE }, VISITS_RULE) ||
                compatible.any { it.repeatsAfterCopy } && hasLoop(rules, compatible, VISITS_RULE or REPEATS_AFTER_COPY)
        }
    }

    private fun depthLimit(rule: RuleEntity) = if (rule.includeSubfolders) RuleExecutor.MAX_DEPTH else 0

    private fun route(rules: List<RuleEntity>, from: Int, to: Int, output: RuleFolder, input: RuleFolder): Route? {
        if (output.storage != input.storage) return null
        val common = minOf(output.parts.size, input.parts.size)
        if (output.parts.take(common) != input.parts.take(common)) return null
        val pop = input.parts.drop(common)
        val push = output.parts.drop(common)
        val writer = rules[from]
        val reader = rules[to]
        if (pop.size > depthLimit(writer) || push.size > depthLimit(reader)) return null
        // Adjacent COPYs may deduplicate, but a downstream MOVE can empty the last
        // copy's target on every scan. RENAME can also feed a fresh name past SKIP.
        val repeatsAfterCopy = writer.conflictPolicy == ConflictPolicy.RENAME ||
            (writer.transferMode == TransferMode.MOVE && writer.conflictPolicy == ConflictPolicy.OVERWRITE)
        return Route(from, to, pop, push, repeatsAfterCopy)
    }

    private const val REACHED = 1
    private const val VISITS_RULE = 2
    private const val REPEATS_AFTER_COPY = 4

    private fun reachable(edges: Map<Int, List<Int>>): Set<Int> {
        val seen = mutableSetOf(0)
        val queue = ArrayDeque<Int>().apply { add(0) }
        while (queue.isNotEmpty()) {
            for (next in edges[queue.removeFirst()].orEmpty()) if (seen.add(next)) queue.addLast(next)
        }
        return seen
    }

    private fun hasLoop(rules: List<RuleEntity>, candidates: List<Route>, required: Int): Boolean {
        // A path which only grows (or only shrinks) cannot return to its original directory.
        val edges = if (candidates.none { it.pop.isNotEmpty() } || candidates.none { it.push.isNotEmpty() }) {
            candidates.filter { it.pop.isEmpty() && it.push.isEmpty() }
        } else candidates
        val forward = reachable(edges.groupBy({ it.from }, { it.to }))
        val component = forward.intersect(reachable(edges.groupBy({ it.to }, { it.from })))
        if (component.size < 2) return false
        val routes = edges.filter { it.from in component && it.to in component }
        if (required and REPEATS_AFTER_COPY != 0 && routes.none { it.repeatsAfterCopy }) return false
        if (routes.all { it.pop.isEmpty() && it.push.isEmpty() }) return true

        // Preserve the relative directory of the *same* file through each transfer. Entering a
        // parent prepends components to that path; entering a child consumes matching components.
        // Split multi-component edges so a push can pair with its pop several rules later.
        val indexes = component.withIndex().associate { it.value to it.index }
        val limits = component.map { depthLimit(rules[it]) }.toMutableList()
        val flat = mutableListOf<Arc>()
        val pushes = mutableListOf<Arc>()
        val pops = mutableListOf<Arc>()
        for (route in routes) {
            val pushing = route.push.isNotEmpty()
            val names = if (pushing) route.push.asReversed() else route.pop
            var cursor = indexes.getValue(route.from)
            val target = indexes.getValue(route.to)
            var flags = REACHED
            if (route.from == 0) flags = flags or VISITS_RULE
            if (route.repeatsAfterCopy) flags = flags or REPEATS_AFTER_COPY
            if (names.isEmpty()) flat.add(Arc(cursor, target, "", flags))
            for ((index, name) in names.withIndex()) {
                val next = if (index == names.lastIndex) target else limits.size.also { limits.add(RuleExecutor.MAX_DEPTH) }
                (if (pushing) pushes else pops).add(Arc(cursor, next, name, flags))
                flags = REACHED
                cursor = next
            }
        }
        return balancedLoop(limits, flat, pushes, pops.groupBy { it.from }, required)
    }

    private data class Arc(val from: Int, val to: Int, val component: String, val flags: Int)

    private fun balancedLoop(
        limits: List<Int>, flat: List<Arc>, pushes: List<Arc>, pops: Map<Int, List<Arc>>, required: Int
    ): Boolean {
        // At each depth, summarize routes which leave the underlying relative path unchanged
        // without consuming it. This also detects loops which alternate two different routes
        // through one rule. Work is bounded by rule graph size and MAX_DEPTH, independent of
        // the number of possible directory names or subtrees on the device.
        var above = Array(limits.size) { mutableMapOf<Int, Int>() }
        for (depth in RuleExecutor.MAX_DEPTH downTo 0) {
            val same = Array(limits.size) { mutableMapOf<Int, Int>() }
            fun connect(from: Int, to: Int, flags: Int) {
                if (limits[from] >= depth && limits[to] >= depth) {
                    same[from][to] = (same[from][to] ?: 0) or flags
                }
            }
            for (arc in flat) connect(arc.from, arc.to, arc.flags)
            for (push in pushes) {
                for ((end, flags) in above[push.to]) {
                    for (pop in pops[end].orEmpty()) {
                        if (pop.component == push.component) {
                            connect(push.from, pop.to, push.flags or flags or pop.flags)
                        }
                    }
                }
            }
            val here = Array(limits.size) { mutableMapOf<Int, Int>() }
            for (start in limits.indices) {
                if (limits[start] < depth) continue
                val paths = here[start]
                paths[start] = REACHED
                val queue = ArrayDeque<Int>().apply { add(start) }
                while (queue.isNotEmpty()) {
                    val current = queue.removeFirst()
                    for ((to, edgeFlags) in same[current]) {
                        val previous = paths[to] ?: 0
                        val flags = previous or paths.getValue(current) or edgeFlags
                        if (previous != flags) {
                            paths[to] = flags
                            queue.addLast(to)
                        }
                    }
                }
                // An actual repeating walk has some shallowest point. Its untouched suffix
                // can be empty. Two closed walks with different flags here can be concatenated.
                if (paths.getValue(start) and required == required) return true
            }
            above = here
        }
        return false
    }
}
