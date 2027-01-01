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
 * What a flow does: the steps of the happy [path] with everything its events run, its ends, and the ends that nothing gets to
 * (spec:flows/dossier#dos-r9).
 *
 * The flow is run with the events each command usually emits: the ones of the [path], else its first outcome that is not a failure. A
 * `when A and B` waits for both, but not for an event that this start does not decide, see [arrived]. Then it is run again once for each
 * other outcome, timer and start, to see which ends it gets to.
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

    val start: ZflStart? = path?.start ?: flow.starts.firstOrNull()
    val otherStarts: List<Pair<ZflStart, List<StoryCommand>>> =
        flow.starts.filter { it !== start }.map { start -> start to paths.consumersOf(start.name).mapNotNull { commands.getOrNull(it.id) } }

    /** The commands of the happy path in order, a call after the command that makes it. */
    val steps: List<StoryStep> = happy.runs.flatMap { run -> listOf(StoryStep(run.command, run.waits)) + run.calls.map { StoryStep(it, emptyList()) } }
        .distinctBy { Triple(it.command.name, it.command.system, it.command.service) }

    /** How the happy path ends: first the end of the [path], then the others that its events also reach. */
    val ends: List<String> = (listOfNotNull(path?.endOutcome) + happy.runs.flatMap { it.ends }).distinct().filter { end -> happy.runs.any { end in it.ends } }

    /** The ends that nothing in the flow gets to. */
    val unreached: List<String>

    init {
        explore()
        unreached = (flow.end.endOutcomes.keys - reached).toList()
    }

    // ---- running the flow --------------------------------------------------------------------

    /** Where the flow starts, the events some commands emit instead of the usual ones, and the timers that run. */
    private data class Scenario(val start: String?, val instead: Map<Int, List<String>> = emptyMap(), val timers: Set<Int> = emptySet())

    /** A command that ran. */
    private inner class Run(val id: Int, val waits: List<List<String>>, val outcome: SequenceRunOutcome) {
        val command = commands[id]
        val calls = outcome.runs.drop(1).mapNotNull { called(it.command) }
        val ends: List<String> = flow.end.endOutcomes.filterValues { events -> events.any { it in outcome.events } }.keys.toList()
    }

    private class Result(val runs: List<Run>, val events: Set<String>)

    private class Waiting(val id: Int, val waits: List<List<String>> = emptyList())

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
        val events = mutableSetOf<String>()
        val waiting = mutableListOf<Waiting>()
        val visits = mutableMapOf<Int, Int>()

        fun emit(event: String) {
            events += event
            for (consumer in paths.consumersOf(event)) {
                val id = consumer.id
                if (id !in commands.indices || commands[id].timer != null && id !in scenario.timers && pathIndex(id) == pathRuns.size) continue
                val groups = consumer.policy?.joinGroups.orEmpty()
                if (groups.all { group -> group.any { it in events || arrived(it, scenario.start) } }) {
                    waiting += Waiting(id, groups.filter { group -> group.none { it in events } }.map { group -> group.filter { arrived(it, scenario.start) } })
                }
            }
        }
        scenario.start?.let(::emit)
        scenario.timers.filter { commands[it].timer?.at != null }.forEach { waiting += Waiting(it) }
        while (waiting.isNotEmpty()) {
            // The happy path first, and the others in the order their events came.
            val next = waiting.minBy { pathIndex(it.id) }.also { waiting -= it }
            val visit = visits[next.id] ?: 0
            if (visit == MAX_VISITS) continue
            visits[next.id] = visit + 1
            val outcome = scenario.instead[next.id]?.takeIf { visit == 0 }?.let { events -> outcomesOf(next.id).first { it.events == events } } ?: usual(next.id, visit) ?: continue
            val run = Run(next.id, next.waits, outcome)
            runs += run
            reached += run.ends
            outcome.events.forEach(::emit)
            asyncCalls(next.id).forEach { waiting += Waiting(it) }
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

    // ---- the other ways ----------------------------------------------------------------------

    /** Runs the flow again with every other start, event from outside, outcome and timer, each once, so that [reached] has every end. */
    private fun explore() {
        val first = Scenario(start?.name)
        val waiting = ArrayDeque(listOf(first to happy))
        val seen = happy.runs.map { it.id to it.outcome.events }.toMutableSet()
        val timers = commands.indices.filter { id -> commands[id].timer != null && happy.runs.none { it.id == id } }.toMutableList()
        val results = mutableListOf<Pair<Scenario, Result>>()
        fun follow(scenario: Scenario) { waiting += scenario to run(scenario) }

        ((startNames - setOfNotNull(first.start)) + outside).forEach { follow(Scenario(it)) }
        while (true) {
            val (scenario, result) = waiting.removeFirstOrNull() ?: break
            results += scenario to result
            for (run in result.runs.distinctBy { it.id }) for (other in outcomesOf(run.id)) {
                if (seen.add(run.id to other.events)) follow(scenario.copy(instead = scenario.instead + (run.id to other.events)))
            }
            for (timer in timers.toList()) {
                val triggers = consumers.getValue(timer).triggers
                if (triggers.isNotEmpty() && triggers.none { it in result.events }) continue
                timers -= timer
                follow(scenario.copy(timers = scenario.timers + timer))
            }
            if (waiting.isEmpty()) joinOf(results)?.let { waiting += it }
        }
    }

    /**
     * A join that did not run in any of the [results], each with one outcome that is not the usual, and runs when several of them go
     * together: `when E2 and E4`, each the alternative of another command.
     */
    private fun joinOf(results: List<Pair<Scenario, Result>>): Pair<Scenario, Result>? {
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
                for (scenario in together) run(scenario).let { result -> if (result.runs.any { it.id == id }) return scenario to result }
            }
        }
        return null
    }

    /** Both scenarios at once, or null when a command would have two outcomes. */
    private fun Scenario.and(other: Scenario): Scenario? =
        if (instead.any { (id, events) -> other.instead[id].let { it != null && it != events } }) null else copy(instead = instead + other.instead, timers = timers + other.timers)

    private companion object {
        /** A command runs once, and again after a retry. */
        const val MAX_VISITS = 2
        const val MAX_CALLS = 20
        const val MAX_OUTCOMES = 200
        const val MAX_TOGETHER = 50
    }
}
