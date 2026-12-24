package io.zenwave360.language.docs.dossier

import io.zenwave360.language.eventflow.view.SequenceConsumer
import io.zenwave360.language.eventflow.view.SequencePath
import io.zenwave360.language.eventflow.view.SequenceRun
import io.zenwave360.language.eventflow.view.SequenceRunOutcome
import io.zenwave360.language.eventflow.view.ZflSequencePaths
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.ZflStart
import io.zenwave360.language.zfl.semantic.calls

/** A command as one block of the flow (`when`, `timer` or `do`) runs it, or as another command calls it. */
internal class StoryCommand(
    val name: String,
    val system: String?,
    val service: String?,
    val description: String? = null,
    /** The `@actor` of its `when`. */
    val actor: String? = null,
    val timer: StoryTimer? = null,
)

/** When a timer runs: [duration] after the event [after], or [at] a date of the view, or the free [text] of a `@time`. */
internal class StoryTimer(val after: String? = null, val duration: String? = null, val at: String? = null, val text: String? = null)

/**
 * A way out of the happy path: [command] ends with other events, or a timer, another [start] or an event from outside, [on], runs it.
 * [steps] are its events, the command they run, its events and so on, until the [end] of the flow, or until the path is again at a
 * command of the happy one, [back]. With neither, nothing more happens.
 */
internal class StoryBranch(val command: StoryCommand, val start: ZflStart?, val on: String?, val steps: List<String>, val end: String?, val back: StoryCommand?)

/**
 * What a flow does, told once: the steps of the happy [path] with everything its events run, and every alternative of every command
 * as one branch, instead of every path, of which there are dozens as soon as a few alternatives go in a row
 * (spec:flows/dossier#dos-r9).
 *
 * The flow is run with the events each command usually emits: the ones of the [path], else its first outcome that is not a failure. A
 * `when A and B` waits for both. Then it is run again once for each other outcome, timer and start, to see where it goes from there.
 */
internal class FlowStory(private val flow: ZflFlow, private val path: SequencePath?) {
    private val paths = ZflSequencePaths(flow, silentOutcomes = true, maxCallDepth = MAX_CALLS, maxOutcomes = MAX_OUTCOMES, emitLinesTogether = true)

    /** The commands by the id of their consumer: one per occurrence, in the order of the flow. */
    private val declared: List<StoryCommand> = flow.commands.flatMap { command ->
        command.occurrences.ifEmpty { listOf(null) }.map { occurrence ->
            StoryCommand(command.name, occurrence?.system ?: command.system, (occurrence?.service ?: command.service)?.substringAfterLast('.'), occurrence?.description ?: command.description)
        }
    }
    private val consumers = (flow.commands.map { it.name }.distinct().flatMap { paths.consumersOfCommand(it) }).filter { it.id < declared.size }.associateBy { it.id }
    private val commands = declared.mapIndexed { id, command ->
        val policy = consumers[id]?.policy
        StoryCommand(command.name, command.system, command.service, command.description, policy?.actor, timerOf(consumers[id]))
    }
    private val targets = flow.commands.flatMap { it.calls() }.mapNotNull { call -> call.target?.let { call.action to StoryCommand(it.command, it.system, it.service) } }.toMap()
    private val outcomes = mutableMapOf<Int, List<SequenceRunOutcome>>()
    private val failures = flow.events.filter { it.isError }.map { it.name }.toSet()
    private val endOf: Map<String, String> = buildMap { flow.end.endOutcomes.forEach { (end, events) -> events.forEach { if (it !in this) put(it, end) } } }
    private val pathRuns: List<SequenceRun> = path?.runs.orEmpty().filter { it.trigger != null }

    private val happy = run(Scenario(path?.start?.name ?: flow.starts.firstOrNull()?.name))
    private val happyKeys = happy.runs.map { it.key }.toSet()

    val start: ZflStart? = path?.start ?: flow.starts.firstOrNull()
    val otherStarts: List<Pair<ZflStart, List<StoryCommand>>> =
        flow.starts.filter { it !== start }.map { start -> start to paths.consumersOf(start.name).mapNotNull { commands.getOrNull(it.id) } }

    /** The commands of the happy path in order, a call after the command that makes it. */
    val steps: List<StoryCommand> = happy.runs.flatMap { listOf(it.command) + it.calls }.distinctBy { Triple(it.name, it.system, it.service) }

    /** How the happy path ends: first the end of the [path], then the others that its events also reach. */
    val ends: List<String> = (listOfNotNull(path?.endOutcome) + happy.runs.mapNotNull { it.end }).distinct().filter { end -> happy.runs.any { it.end == end } }

    val branches: List<StoryBranch> = branches()

    /** The ends that nothing in the flow gets to. */
    val unreached: List<String> = (flow.end.endOutcomes.keys - ends.toSet() - branches.mapNotNull { it.end }.toSet()).toList()

    // ---- running the flow --------------------------------------------------------------------

    /** Where the flow starts, the events some commands emit instead of the usual ones, and the timers that run. */
    private data class Scenario(val start: String?, val instead: Map<Int, List<String>> = emptyMap(), val timers: Set<Int> = emptySet())

    /** A command that ran, with the run whose event made it run. */
    private inner class Run(val id: Int, val parent: Run?, val outcome: SequenceRunOutcome) {
        val command = commands[id]
        val key = id to outcome.events
        val calls = outcome.runs.drop(1).mapNotNull { called(it.command) }
        val end: String? = outcome.events.firstNotNullOfOrNull { endOf[it] }

        /** Whether the [path] has it. */
        val onPath = pathIndex(id) < pathRuns.size
        val children = mutableListOf<Run>()
    }

    private class Result(val runs: List<Run>, val events: Set<String>)

    private class Waiting(val id: Int, val parent: Run?)

    private fun run(scenario: Scenario): Result {
        val runs = mutableListOf<Run>()
        val events = mutableSetOf<String>()
        val waiting = mutableListOf<Waiting>()
        val visits = mutableMapOf<Int, Int>()

        fun emit(event: String, by: Run?) {
            events += event
            for (consumer in paths.consumersOf(event)) {
                val id = consumer.id
                if (id !in commands.indices || commands[id].timer != null && id !in scenario.timers && pathIndex(id) == pathRuns.size) continue
                if (consumer.policy?.joinGroups.orEmpty().all { group -> group.any { it in events } }) waiting += Waiting(id, by)
            }
        }
        scenario.start?.let { emit(it, null) }
        scenario.timers.filter { commands[it].timer?.at != null }.forEach { waiting += Waiting(it, null) }
        while (waiting.isNotEmpty()) {
            // The happy path first, and the others in the order their events came.
            val next = waiting.minBy { pathIndex(it.id) }.also { waiting -= it }
            val visit = visits[next.id] ?: 0
            if (visit == MAX_VISITS) continue
            visits[next.id] = visit + 1
            val outcome = scenario.instead[next.id]?.takeIf { visit == 0 }?.let { events -> outcomesOf(next.id).first { it.events == events } } ?: usual(next.id, visit) ?: continue
            val run = Run(next.id, next.parent, outcome)
            next.parent?.children?.add(run)
            runs += run
            outcome.events.forEach { emit(it, run) }
            asyncCalls(next.id).forEach { waiting += Waiting(it, run) }
        }
        return Result(runs, events)
    }

    /** The place in the [path] of the command [id], after all of them when it is not there. */
    private fun pathIndex(id: Int): Int = pathRuns.indexOfFirst { of(it, id) }.let { if (it < 0) pathRuns.size else it }

    private fun of(run: SequenceRun, id: Int): Boolean = consumers[id].let { it != null && it.command == run.command && run.trigger in it.triggers }

    private fun outcomesOf(id: Int): List<SequenceRunOutcome> =
        outcomes.getOrPut(id) { consumers[id]?.let { paths.runOutcomes(it, it.triggers.firstOrNull()) }.orEmpty().distinctBy { it.events } }

    private fun usual(id: Int, visit: Int): SequenceRunOutcome? {
        val all = outcomesOf(id)
        val inPath = pathRuns.filter { of(it, id) }.let { it.getOrNull(visit) ?: it.lastOrNull() }
        return inPath?.let { run -> all.firstOrNull { it.events.containsAll(run.events + run.responses) } } ?: all.firstOrNull { o -> o.events.none { it in failures } } ?: all.firstOrNull()
    }

    private fun called(name: String): StoryCommand? = targets[name] ?: paths.calledConsumer(name)?.let { commands.getOrNull(it.id) }

    /** An `async call` is sent, so the command it names runs as after an event. */
    private fun asyncCalls(id: Int): List<Int> {
        val command = flow.commands.first { it.name == commands[id].name }
        val calls = command.calls().filter { it.async }.map { it.action }.distinct()
        return calls.mapNotNull { paths.calledConsumer(it)?.id }.filter { it in commands.indices }
    }

    private fun timerOf(consumer: SequenceConsumer?): StoryTimer? {
        val policy = consumer?.policy ?: return null
        if (!policy.fromTimerBlock) return policy.timer?.let { StoryTimer(text = it) }
        val timer = flow.timers.firstOrNull { it.sourceRef == policy.sourceRef }
        return timer?.let { StoryTimer(it.after, it.duration, it.at) } ?: StoryTimer(text = policy.timer)
    }

    // ---- the branches ------------------------------------------------------------------------

    private fun branches(): List<StoryBranch> {
        val found = mutableListOf<StoryBranch>()
        val seen = happyKeys.toMutableSet()
        val timers = commands.indices.filter { commands[it].timer != null }.toMutableList()
        val waiting = ArrayDeque<Pair<Scenario, Result>>()

        fun follow(scenario: Scenario, from: (Result) -> List<Run>, start: ZflStart? = null, on: String? = null) {
            val result = run(scenario)
            for (run in from(result)) {
                // What usually follows is told with this branch.
                fun told(run: Run) { if (seen.add(run.key) || run.key in happyKeys) run.children.filter { it.key !in seen }.forEach(::told) }
                run.children.forEach(::told)
                seen += run.key
                found += from(run).map { (steps, end, back) -> StoryBranch(run.command, start, on, steps, end, back) }
            }
            waiting += scenario to result
        }

        found += besides()
        timers.removeAll { id -> happy.runs.any { it.id == id } }
        waiting += Scenario(path?.start?.name ?: flow.starts.firstOrNull()?.name) to happy
        for (start in flow.starts.filter { it !== start }) follow(Scenario(start.name), { r -> r.runs.filter { it.parent == null } }, start = start)
        // An event that nothing in the flow emits comes from outside.
        val inside = flow.starts.map { it.name } + commands.indices.flatMap { id -> outcomesOf(id).flatMap { it.events } }
        for (event in consumers.values.filter { commands[it.id].timer == null }.flatMap { it.triggers }.distinct() - inside.toSet()) {
            follow(Scenario(event), { r -> r.runs.filter { it.parent == null } }, on = event)
        }
        while (waiting.isNotEmpty()) {
            val (scenario, result) = waiting.removeFirst()
            for (run in result.runs.distinctBy { it.id }) for (other in outcomesOf(run.id)) {
                if (run.id to other.events in seen) continue
                seen += run.id to other.events
                follow(scenario.copy(instead = scenario.instead + (run.id to other.events)), { r -> r.runs.filter { it.id == run.id }.take(1) })
            }
            for (timer in timers.toList()) {
                val triggers = consumers.getValue(timer).triggers
                if (triggers.isNotEmpty() && triggers.none { it in result.events }) continue
                timers -= timer
                follow(scenario.copy(timers = scenario.timers + timer), { r -> r.runs.filter { it.id == timer }.take(1) })
            }
        }
        return found
    }

    /** What the events of the happy path also run, when it gets to an end that is not the one of the [path]. */
    private fun besides(): List<StoryBranch> = happy.runs.filter { !it.onPath && it.end != null && it.end != ends.first() }.map { last ->
        val chain = generateSequence(last) { run -> run.parent?.takeIf { !it.onPath } }.toList().reversed()
        val steps = chain.flatMapIndexed { i, run -> (if (i == 0) emptyList() else listOf(run.command.name)) + if (i == chain.lastIndex && i > 0) emptyList() else run.outcome.events }
        StoryBranch(chain.first().command, null, null, steps, last.end, null)
    }.distinctBy { it.command to it.end }

    /** Where the flow goes after [first]: the shortest way to each end, and to each command where it is again in the happy path. */
    private fun from(first: Run): List<Triple<List<String>, String?, StoryCommand?>> {
        val found = mutableListOf<Triple<List<String>, String?, StoryCommand?>>()
        var last = first.outcome.events
        val waiting = ArrayDeque(listOf(first to first.outcome.events))
        first.end?.let { found += Triple(first.outcome.events, it, null) }
        while (waiting.isNotEmpty()) {
            val (run, steps) = waiting.removeFirst()
            for (child in run.children) {
                if (child.key in happyKeys) { found += Triple(steps, null, child.command); continue }
                val way = steps + child.command.name
                child.end?.let { found += Triple(way, it, null) }
                last = way
                waiting += child to way + child.outcome.events
            }
        }
        if (found.isEmpty() && last.isNotEmpty()) found += Triple(last, null, null)
        return found.distinctBy { it.second to it.third }
    }

    private companion object {
        /** A command runs once, and again after a retry. */
        const val MAX_VISITS = 2
        const val MAX_CALLS = 20
        const val MAX_OUTCOMES = 200
    }
}
