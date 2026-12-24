package io.zenwave360.language.docs.dossier

import io.zenwave360.language.eventflow.view.SequencePath
import io.zenwave360.language.eventflow.view.SequenceRun

/**
 * A way out of the usual course of a flow: [command] ends with other events, and [steps] are these events, the command they run, its
 * events and so on, until the [outcome] of the flow, or until the path is again at a command of the happy one, [back].
 */
internal class FlowBranch(val command: String, val steps: List<String>, val outcome: String?, val back: String?)

/**
 * Every alternative of every command once, instead of every path: a flow with a few alternatives in a row has dozens of paths. The
 * usual events of a command are the ones of the [happy] path, else of the first of [paths] that runs it, and any others are a branch.
 * So is what a timer or another start runs. A branch goes on as the shortest of [paths] from there, with each retry told once.
 */
internal fun flowBranches(happy: SequencePath, paths: List<SequencePath>, timers: Set<String>): List<FlowBranch> {
    val onHappyPath = happy.runs.map { it.command to it.events }.toSet()
    val all = (listOf(happy) + paths).map { it to shownRuns(it) }
    val usual = mutableMapOf<String, List<String>>()
    for ((_, runs) in all) withoutLoops(runs).forEach { usual.getOrPut(it.command) { it.events } }

    val branches = linkedMapOf<Pair<String, List<String>>, FlowBranch>()
    for ((path, runs) in all) runs.forEachIndexed { i, run ->
        val key = run.command to run.events
        val entry = i == 0 || run.command in timers
        if (key in onHappyPath || usual[run.command] == run.events && !entry) return@forEachIndexed
        val branch = branch(run, withoutLoops(runs.drop(i + 1)), path.endOutcome, onHappyPath)
        if (branches[key].let { it == null || branch.steps.size < it.steps.size }) branches[key] = branch
    }
    return branches.values.toList()
}

/** A command that another one calls has no trigger: it belongs to its caller. */
private fun shownRuns(path: SequencePath) = path.runs.filter { it.trigger != null && it.events.isNotEmpty() }

/** [runs] without what is between two runs of a command by the same event. */
private fun withoutLoops(runs: List<SequenceRun>): List<SequenceRun> {
    val result = mutableListOf<SequenceRun>()
    for (run in runs) {
        val before = result.indexOfFirst { it.command == run.command && it.trigger == run.trigger }
        if (before >= 0) while (result.size > before) result.removeAt(result.lastIndex)
        result += run
    }
    return result
}

private fun branch(run: SequenceRun, next: List<SequenceRun>, outcome: String?, onHappyPath: Set<Pair<String, List<String>>>): FlowBranch {
    val rejoins = next.indexOfFirst { (it.command to it.events) in onHappyPath }
    val own = if (rejoins < 0) next else next.take(rejoins)
    val steps = run.events + own.flatMapIndexed { i, r -> listOf(r.command) + if (i == own.lastIndex && rejoins < 0) emptyList() else r.events }
    return FlowBranch(run.command, steps, if (rejoins < 0) outcome else null, next.getOrNull(rejoins)?.command)
}
