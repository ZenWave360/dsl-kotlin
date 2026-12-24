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

/** A step of the happy path, with the events its [command] waits for that come from outside or from another start, the ones that serve the same together. */
internal class StoryStep(val command: StoryCommand, val waits: List<List<String>>)

/** When a timer runs: [duration] after the event [after], or [at] a date of the view, or the free [text] of a `@time`. */
internal class StoryTimer(val after: String? = null, val duration: String? = null, val at: String? = null, val text: String? = null)

/**
 * A way out of the happy path: [command] ends with other events, or a timer, another [start], or the events [on], runs it: one from
 * outside, or all the ones of a join. [steps] are its events, the command they run, its events and so on, until the [ends] of the
 * flow, or until the path is again at a command of the happy one or at one it already has, [back]. With neither, it has no end.
 */
internal class StoryBranch(val command: StoryCommand, val start: ZflStart?, val on: List<String>, val steps: List<String>, val ends: List<String>, val back: StoryCommand?)

/**
 * What a flow does, told once: the steps of the happy [path] with everything its events run, and every alternative of every command
 * as one branch, instead of every path, of which there are dozens as soon as a few alternatives go in a row
 * (spec:flows/dossier#dos-r9).
 *
 * The flow is run with the events each command usually emits: the ones of the [path], else its first outcome that is not a failure. A
 * `when A and B` waits for both, but not for an event that this start does not decide, see [arrived]. Then it is run again once for each other outcome, timer and start, to see where it goes from there.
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
    private val startNames = flow.starts.map { it.name }.toSet()

    /** The commands that can emit each event. */
    private val emitters: Map<String, List<Int>> = commands.indices.flatMap { id -> outcomesOf(id).flatMap { it.events }.distinct().map { it to id } }.groupBy({ it.first }, { it.second })

    /** The events that nothing in the flow emits: they come from outside. */
    private val outside: Set<String> = consumers.values.filter { commands[it.id].timer == null }.flatMap { it.triggers }.toSet() - startNames - emitters.keys

    /** The commands that each start can run, whatever the outcomes, and the ones that anything can run. */
    private val fromStart: Map<String?, Set<Int>> = (startNames + null).associateWith { reachable(setOfNotNull(it)) }
    private val live: Set<Int> = reachable(startNames + outside)
    private val pathRuns: List<SequenceRun> = path?.runs.orEmpty().filter { it.trigger != null }

    private val reached = mutableSetOf<String>()

    private val happy = run(Scenario(path?.start?.name ?: flow.starts.firstOrNull()?.name))
    private val happyKeys = happy.runs.map { it.key }.toSet()

    val start: ZflStart? = path?.start ?: flow.starts.firstOrNull()
    val otherStarts: List<Pair<ZflStart, List<StoryCommand>>> =
        flow.starts.filter { it !== start }.map { start -> start to paths.consumersOf(start.name).mapNotNull { commands.getOrNull(it.id) } }

    /** The commands of the happy path in order, a call after the command that makes it. */
    val steps: List<StoryStep> = happy.runs.flatMap { run -> listOf(StoryStep(run.command, run.waits)) + run.calls.map { StoryStep(it, emptyList()) } }
        .distinctBy { Triple(it.command.name, it.command.system, it.command.service) }

    /** How the happy path ends: first the end of the [path], then the others that its events also reach. */
    val ends: List<String> = (listOfNotNull(path?.endOutcome) + happy.runs.flatMap { it.ends }).distinct().filter { end -> happy.runs.any { end in it.ends } }

    /** The run that gets to the first of the [ends]. */
    private val happyEnd: Run? = ends.firstOrNull()?.let { end -> happy.runs.first { end in it.ends } }

    val branches: List<StoryBranch> = branches()

    /** The ends that nothing in the flow gets to. */
    val unreached: List<String> = (flow.end.endOutcomes.keys - reached).toList()

    // ---- running the flow --------------------------------------------------------------------

    /** Where the flow starts, the events some commands emit instead of the usual ones, and the timers that run. */
    private data class Scenario(val start: String?, val instead: Map<Int, List<String>> = emptyMap(), val timers: Set<Int> = emptySet())

    /** A command that ran, with the run whose event made it run, the last one for a join. */
    private inner class Run(val id: Int, val parent: Run?, val waits: List<List<String>>, val outcome: SequenceRunOutcome) {
        val command = commands[id]
        val key = id to outcome.events
        val calls = outcome.runs.drop(1).mapNotNull { called(it.command) }
        val ends: List<String> = flow.end.endOutcomes.filterValues { events -> events.any { it in outcome.events } }.keys.toList()

        /** Whether the [path] has it. */
        val onPath = pathIndex(id) < pathRuns.size

        /** The commands its events ran, also a join that waited for one of them. */
        val children = mutableListOf<Run>()
    }

    private class Result(val runs: List<Run>, val events: Set<String>)

    private class Waiting(val id: Int, val parent: Run?, val others: List<Run> = emptyList(), val waits: List<List<String>> = emptyList())

    private fun reachable(events: Set<String>): Set<Int> {
        val found = commands.indices.filter { commands[it].timer?.at != null }.toMutableSet()
        val waiting = ArrayDeque(found.toList())
        fun emit(event: String) = paths.consumersOf(event).map { it.id }.filter { it in commands.indices && found.add(it) }.forEach { waiting += it }
        events.forEach(::emit)
        while (waiting.isNotEmpty()) {
            val id = waiting.removeFirst()
            outcomesOf(id).flatMap { it.events }.distinct().forEach(::emit)
            asyncCalls(id).filter { found.add(it) }.forEach { waiting += it }
        }
        return found
    }

    /**
     * Whether a join can take [event] as arrived when the flow starts at [start]: it comes from outside, or from another start. One that
     * only the commands of this start emit has to come from them, so two outcomes that exclude each other never meet.
     */
    private fun arrived(event: String, start: String?): Boolean =
        event != start && (event in outside || event in startNames || emitters[event].orEmpty().any { it in live && it !in fromStart[start].orEmpty() })

    private fun run(scenario: Scenario): Result {
        val runs = mutableListOf<Run>()
        val events = mutableMapOf<String, Run?>()
        val waiting = mutableListOf<Waiting>()
        val visits = mutableMapOf<Int, Int>()

        fun emit(event: String, by: Run?) {
            events[event] = by
            for (consumer in paths.consumersOf(event)) {
                val id = consumer.id
                if (id !in commands.indices || commands[id].timer != null && id !in scenario.timers && pathIndex(id) == pathRuns.size) continue
                val groups = consumer.policy?.joinGroups.orEmpty()
                if (groups.all { group -> group.any { it in events || arrived(it, scenario.start) } }) {
                    waiting += Waiting(id, by, groups.flatten().mapNotNull { events[it] }.distinct() - setOfNotNull(by),
                        groups.filter { group -> group.none { it in events } }.map { group -> group.filter { arrived(it, scenario.start) } })
                }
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
            val run = Run(next.id, next.parent, next.waits, outcome)
            (listOfNotNull(next.parent) + next.others).forEach { it.children += run }
            runs += run
            reached += run.ends
            outcome.events.forEach { emit(it, run) }
            asyncCalls(next.id).forEach { waiting += Waiting(it, run) }
        }
        return Result(runs, events.keys)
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
        val results = mutableListOf<Pair<Scenario, Result>>()

        fun follow(scenario: Scenario, from: (Result) -> List<Run>, start: ZflStart? = null, on: List<String> = emptyList(), result: Result = run(scenario)) {
            for (run in from(result)) {
                // What usually follows is told with this branch.
                fun told(run: Run) { if (seen.add(run.key) || run.key in happyKeys) run.children.filter { it.key !in seen }.forEach(::told) }
                run.children.forEach(::told)
                seen += run.key
                found += from(run).map { (steps, ends, back) -> StoryBranch(run.command, start, on, steps, ends, back) }
            }
            waiting += scenario to result
        }

        found += besides()
        timers.removeAll { id -> happy.runs.any { it.id == id } }
        waiting += Scenario(path?.start?.name ?: flow.starts.firstOrNull()?.name) to happy
        for (start in flow.starts.filter { it !== start }) follow(Scenario(start.name), { r -> r.runs.filter { it.parent == null } }, start = start)
        val joinsFollowed = mutableSetOf<Int>()
        for (event in outside) for (consumer in paths.consumersOf(event)) {
            // A join that also waits for an event of the flow is told where that one is emitted.
            val groups = consumer.policy?.joinGroups.orEmpty()
            if (consumer.id !in commands.indices || commands[consumer.id].timer != null || groups.any { group -> group.none { it in outside } }) continue
            if (groups.isNotEmpty() && !joinsFollowed.add(consumer.id)) continue
            val on = if (groups.isEmpty()) listOf(event) else groups.map { group -> event.takeIf { it in group } ?: group.first { it in outside } }
            follow(Scenario(event), { r -> r.runs.filter { it.parent == null && it.id == consumer.id } }, on = on)
        }
        while (true) {
            val (scenario, result) = waiting.removeFirstOrNull() ?: break
            results += scenario to result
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
            if (waiting.isEmpty()) joinOf(results)?.let { (id, scenario, result) ->
                val events = consumers.getValue(id).policy!!.joinGroups.map { group -> group.firstOrNull { it in result.events } ?: group.first { arrived(it, scenario.start) } }
                follow(scenario, { r -> r.runs.filter { it.id == id }.take(1) }, on = events, result = result)
            }
        }
        return found
    }

    /**
     * A join that did not run in any of the [results], each with one outcome that is not the usual, and runs when several of them go
     * together: `when E2 and E4`, each the alternative of another command.
     */
    private fun joinOf(results: List<Pair<Scenario, Result>>): Triple<Int, Scenario, Result>? {
        val ran = results.flatMap { (_, result) -> result.runs.map { it.id } }.toSet()
        for ((id, consumer) in consumers) {
            val groups = consumer.policy?.joinGroups.orEmpty()
            if (id in ran || groups.isEmpty()) continue
            for (start in results.map { it.first.start }.distinct()) {
                val known = results.filter { it.first.start == start }
                val together = groups.filter { group -> group.none { arrived(it, start) } }.fold(listOf(Scenario(start))) { found, group ->
                    val with = known.filter { (_, result) -> group.any { it in result.events } }.map { it.first }
                    found.flatMap { one -> with.mapNotNull { one.and(it) } }.distinct().take(MAX_TOGETHER)
                }
                for (scenario in together) run(scenario).let { result -> if (result.runs.any { it.id == id }) return Triple(id, scenario, result) }
            }
        }
        return null
    }

    /** Both scenarios at once, or null when a command would have two outcomes. */
    private fun Scenario.and(other: Scenario): Scenario? =
        if (instead.any { (id, events) -> other.instead[id].let { it != null && it != events } }) null else copy(instead = instead + other.instead, timers = timers + other.timers)

    /** What the events of the happy path also run, when it gets to an end that is not the one of the [path]. */
    private fun besides(): List<StoryBranch> = happy.runs.filter { !it.onPath && (it.ends - ends.take(1).toSet()).isNotEmpty() && it !== happyEnd }.map { last ->
        val chain = generateSequence(last) { run -> run.parent?.takeIf { !it.onPath } }.toList().reversed()
        val steps = chain.flatMapIndexed { i, run -> (if (i == 0) emptyList() else listOf(run.command.name)) + if (i == chain.lastIndex && i > 0) emptyList() else run.outcome.events }
        StoryBranch(chain.first().command, null, emptyList(), steps, last.ends, null)
    }.distinctBy { it.command to it.ends }

    /** Where the flow goes after [first]: the shortest way to its ends, and to each command where it is again in the happy path. */
    private fun from(first: Run): List<Triple<List<String>, List<String>, StoryCommand?>> {
        val found = mutableListOf<Triple<List<String>, List<String>, StoryCommand?>>()
        val visited = mutableSetOf(first)
        var last = first.outcome.events
        val waiting = ArrayDeque(listOf(Triple(first, first.outcome.events, setOf(first.id))))
        if (first.ends.isNotEmpty()) found += Triple(first.outcome.events, first.ends, null)
        while (waiting.isNotEmpty()) {
            val (run, steps, passed) = waiting.removeFirst()
            for (child in run.children) {
                if (!visited.add(child)) continue
                if (child.key in happyKeys || child.id in passed) { found += Triple(steps, emptyList(), child.command); continue }
                val way = steps + child.command.name
                if (child.ends.isNotEmpty()) found += Triple(way, child.ends, null)
                last = way
                waiting += Triple(child, way + child.outcome.events, passed + child.id)
            }
        }
        if (found.isEmpty() && last.isNotEmpty()) found += Triple(last, emptyList(), null)
        return found.distinctBy { it.second to it.third }
    }

    private companion object {
        /** A command runs once, and again after a retry. */
        const val MAX_VISITS = 2
        const val MAX_CALLS = 20
        const val MAX_OUTCOMES = 200
        const val MAX_TOGETHER = 50
    }
}
