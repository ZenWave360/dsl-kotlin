package io.zenwave360.language.eventflow.view

import io.zenwave360.language.zdl.statemachine.ZdlAnswerKind
import io.zenwave360.language.zdl.statemachine.ZdlCommandAnswers
import io.zenwave360.language.zfl.semantic.ZflActionStep
import io.zenwave360.language.zfl.semantic.ZflCallStep
import io.zenwave360.language.zfl.semantic.ZflCommand
import io.zenwave360.language.zfl.semantic.ZflCondition
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.ZflNoopStep
import io.zenwave360.language.zfl.semantic.ZflPolicy
import io.zenwave360.language.zfl.semantic.ZflSignalStep
import io.zenwave360.language.zfl.semantic.ZflStart
import io.zenwave360.language.zfl.semantic.externalCalls

enum class ParticipantKind { ACTOR, PARTICIPANT }

data class SequenceParticipant(
    val alias: String,
    val label: String,
    val kind: ParticipantKind,
    val system: String? = null
)

data class SequenceMessage(
    val from: SequenceParticipant,
    val to: SequenceParticipant,
    val label: String,
    val dashed: Boolean,
    /** A note over [from] (the timer of a policy) instead of an arrow. */
    val note: Boolean = false,
    /**
     * Execution identity: the ids of the flow graph nodes (command, events, read models, policy) this
     * message is about. [label] is presentation only (a `@title`, an actor arrow) and is never used to find nodes.
     */
    val refs: List<String> = emptyList(),
    /** Names of the rules (`@rules(...)`) the command of this message applies; set on the message that runs the command. */
    val rules: List<String> = emptyList(),
    /** Set on the two markers that open and close a `loop` block (spec:flows/eventflow#ef-r27); [label] is then the command that repeats. */
    val loop: SequenceLoopEdge? = null
)

enum class SequenceLoopEdge { OPEN, CLOSE }

/**
 * A cycle of a path (spec:flows/eventflow#ef-r27): [command] was entered again after one [turn]. The path has [turns] of them in a
 * row and goes on with the exit of the cycle; the diagram draws one turn, which may have a cycle of its own.
 */
data class SequenceLoop(val command: String, val turns: Int, val turn: List<SequencePart>)

/** A stretch of a path: its [messages] and [choices], or the [loop] that stands there for the turns of a cycle. */
data class SequencePart(val messages: List<SequenceMessage> = emptyList(), val choices: List<SequenceChoice> = emptyList(), val loop: SequenceLoop? = null)

/** The alternative taken at an execution that had more than one. [rank] is its declaration order. */
data class SequenceChoice(val label: String, val rank: Int, val preferred: Boolean)

/**
 * A command run on a path. [trigger] is the event that ran it, null when another command called it; [events] and
 * [responses] are what it emitted or answered, and [outcome] the `@outcome` of the alternative it took, else the response
 * it handled, as the variant's choice is named.
 */
data class SequenceRun(
    val command: String,
    val trigger: String?,
    val events: List<String> = emptyList(),
    val responses: List<String> = emptyList(),
    val outcome: String? = null,
    /** The `noop` the run ended with, if it did (spec:dsl-kotlin/zfl-language#zfl-x5); only with [ZflSequencePaths] `conditions`. */
    val noop: SequenceNoop? = null,
    /** The `async call`s the run sent (spec:dsl-kotlin/flow-explorer#fx-s3); only with [ZflSequencePaths] `conditions`. */
    val asyncCalls: List<SequenceAsyncCall> = emptyList(),
    /** What the ZDL of the command says it succeeded with when no `on` of the call hears it: its events or, for a call that reads a member, its result (spec:dsl-kotlin/zfl-language#zfl-x8). */
    val unheard: List<String> = emptyList(),
)

/** An `async call [action]`, at its line. */
data class SequenceAsyncCall(val action: String, val line: Int?)

/** A `noop` exit: its reason, the condition it is written with, as text, and its line. */
data class SequenceNoop(val reason: String?, val condition: String?, val line: Int?)

/** What a run went through between its calls: [run] is its index, [after] how many runs had started by then. */
sealed interface SequenceMark {
    val run: Int
    val after: Int
}

/** A line `on { … }`, `on rules(x)` or `noop`: this outcome is the one where [condition] [holds] (null: no condition), and [noop] its exit. */
data class SequenceDecision(
    override val run: Int, override val after: Int, val condition: ZflCondition?, val holds: Boolean, val noop: SequenceNoop?, val line: Int?,
) : SequenceMark

/** A `call … returns` that answered (spec:dsl-kotlin/zfl-language#zfl-x6): the state of [member] was read, unless the call [failed]. */
data class SequenceRead(override val run: Int, override val after: Int, val member: String, val failed: Boolean) : SequenceMark

/**
 * What a call the run [run] made brought back: [silent] when the command called, [callee], did nothing there, outside its `from` or
 * rejected. It then answers nothing, no `on` of the call applies, [member] of a `returns` is `none` and the caller goes on
 * (spec:dsl-kotlin/flow-explorer#fx-r15). Which of the two it is, is known when the command runs.
 */
data class SequenceAnswer(override val run: Int, override val after: Int, val callee: Int, val silent: Boolean, val member: String?) : SequenceMark

/** One way a command can run: its run and those of its calls in [runs], and the events and responses it ends with. */
data class SequenceRunOutcome(
    val runs: List<SequenceRun>,
    val events: List<String>,
    /** Per run, the index in [runs] of the run that called it, null for the run of the command itself. */
    val callers: List<Int?> = emptyList(),
    /** The conditions and reads of the runs, in the order of the lines; only with [ZflSequencePaths] `conditions`. */
    val marks: List<SequenceMark> = emptyList(),
)

/**
 * An occurrence of a command that an event, or a timer, runs: one `when` or `timer` block (spec:dsl-kotlin/flow-explorer#fx-s2).
 * [policy] is the `when` or `timer` it comes from, null for a command that has no occurrences of its own.
 */
class SequenceConsumer internal constructor(val id: Int, val command: String, val triggers: List<String>, val policy: ZflPolicy?)

/** One way through the flow, from a start to a terminal event of [endOutcome]. */
data class SequencePath(
    val startIndex: Int,
    val start: ZflStart,
    val endOutcome: String,
    val messages: List<SequenceMessage>,
    val terminal: SequenceParticipant,
    val choices: List<SequenceChoice>,
    /** The commands run, in order, a call after the command that makes it. */
    val runs: List<SequenceRun> = emptyList(),
    /** The terminal event the path ends with. */
    val endEvent: String? = null,
    /**
     * The path as a diagram draws it, in order, when it runs through cycles: each one a [SequenceLoop], once
     * (spec:flows/eventflow#ef-r27). Empty when no command is entered again; the lists above keep every turn.
     */
    val parts: List<SequencePart> = emptyList()
) {
    val choiceLabels: List<String> get() = choices.map { it.label }

    /** The cycles of the path, in order, without the ones inside a turn of another. */
    val loops: List<SequenceLoop> get() = parts.mapNotNull { it.loop }

    /** The messages as a diagram draws them: one turn of each cycle between `loop` markers, then its exit. */
    val drawnMessages: List<SequenceMessage> get() = if (parts.isEmpty()) messages else messagesOf(parts)

    /** The choices with the turns of each cycle written once, as `loop <command>`. */
    val drawnChoiceLabels: List<String> get() = if (parts.isEmpty()) choiceLabels else labelsOf(parts)

    /** What the diagrams of two paths have in common when they are one variant. */
    internal val drawn: Pair<List<SequenceMessage>, List<String>> get() = drawnMessages to drawnChoiceLabels

    /** The path as it is drawn without one of its cycles, for each: what a path that never enters that cycle draws. */
    internal fun withoutACycle(): List<Pair<List<SequenceMessage>, List<String>>> = without(parts).map { messagesOf(it) to labelsOf(it) }
}

private fun messagesOf(parts: List<SequencePart>): List<SequenceMessage> = parts.flatMap { part ->
    val loop = part.loop ?: return@flatMap part.messages
    val turn = messagesOf(loop.turn)
    fun marker(at: SequenceParticipant, edge: SequenceLoopEdge) = SequenceMessage(at, at, loop.command, false, loop = edge)
    listOf(marker(turn.first().from, SequenceLoopEdge.OPEN)) + turn + marker(turn.last().to, SequenceLoopEdge.CLOSE)
}

/** The choices inside a cycle are part of its `loop`. */
private fun labelsOf(parts: List<SequencePart>): List<String> = parts.flatMap { part -> part.loop?.let { listOf("loop ${it.command}") } ?: part.choices.map { it.label } }

/** The [parts] without one of their cycles, at any depth, for each. */
private fun without(parts: List<SequencePart>): List<List<SequencePart>> = parts.indices.filter { parts[it].loop != null }.flatMap { index ->
    val loop = parts[index].loop!!
    val others = parts.take(index) to parts.drop(index + 1)
    listOf(others.first + others.second) + without(loop.turn).map { others.first + SequencePart(loop = loop.copy(turn = it)) + others.second }
}

fun sequenceParticipantAlias(value: String): String =
    value.replace(Regex("[^A-Za-z0-9_]"), "_")
        .replace(Regex("_+"), "_")
        .trim('_')
        .ifBlank { "Participant" }

/**
 * Enumerates the paths of a flow. Executions are the per-`when` occurrences of each command:
 * an event triggers every occurrence that lists it. See PLAN.md D20.
 * With [silentOutcomes], a command that ends with no event or response is still an outcome of its own, as
 * [runOutcomes] needs; paths never have them.
 * With [conditions], each `on { … }`, `on rules(x)` and `noop` line splits the outcomes in two, the condition holding or not,
 * which the caller evaluates (spec:dsl-kotlin/flow-explorer#fx-r15); without it a path is the one where no `noop` applies.
 */
class ZflSequencePaths(
    private val flow: ZflFlow,
    private val maxVisitsPerPath: Int = 2,
    private val silentOutcomes: Boolean = false,
    /** When set, a command may be called this deep (the stack of calls) instead of this many times per path. */
    private val maxCallDepth: Int? = null,
    /** When set, a run has at most this many outcomes; a larger expansion is cut and [outcomesTruncated] says so. */
    private val maxOutcomes: Int? = null,
    /** Events written on one `emits A, B` line without `@outcome` are emitted together, not as alternatives (spec:dsl-kotlin/flow-explorer#fx-s4). */
    private val emitLinesTogether: Boolean = false,
    private val conditions: Boolean = false,
    /** With [conditions], whether the lines after an `async call` run too, or it ends the command (spec:dsl-kotlin/flow-explorer#fx-b2). */
    private val linesAfterAsyncCall: Boolean = false,
    /** With [conditions], the commands that may do nothing where they are called: each call of one has an outcome for that too ([SequenceAnswer]). */
    private val mayStaySilent: (String) -> Boolean = { false },
    /** What the ZDL of a command says it answers, by the name of the call (spec:dsl-kotlin/zfl-language#zfl-x8); null when it is not known. */
    private val answersOf: (String) -> ZdlCommandAnswers? = { null },
) {
    /** A call was not followed because it was deeper than [maxCallDepth]. */
    var depthTruncated: Boolean = false

    /** The outcomes of a run were cut at [maxOutcomes]. */
    var outcomesTruncated: Boolean = false

    private class Exec(
        val name: String,
        val triggers: List<String>,
        val steps: List<ZflActionStep>,
        val participant: SequenceParticipant,
        /** The policy (`when`) this occurrence comes from; null for a command without its own occurrences. */
        val policy: ZflPolicy? = null,
        /** Rule names of this occurrence (`@rules(...)`). */
        val rules: List<String> = emptyList(),
        /** A command the flow calls and does not declare: it does what its ZDL says (spec:dsl-kotlin/zfl-language#zfl-x8). */
        val external: Boolean = false,
    )

    private data class State(
        val messages: List<SequenceMessage> = emptyList(),
        val choices: List<SequenceChoice> = emptyList(),
        val visits: Map<String, Int> = emptyMap(),
        val runs: List<SequenceRun> = emptyList(),
        val callers: List<Int?> = emptyList(),
        val stack: List<Int> = emptyList(),
        val marks: List<SequenceMark> = emptyList(),
        /** The `async call`s sent, by the run that sent them. */
        val asyncCalls: Map<Int, List<SequenceAsyncCall>> = emptyMap(),
        /** The commands entered by a delivery, with where in the messages, runs and choices each began: what finds a cycle (spec:flows/eventflow#ef-r27). */
        val entries: List<Entry> = emptyList()
    ) {
        fun add(message: SequenceMessage) = copy(messages = messages + message)
        fun choose(choice: SequenceChoice) = copy(choices = choices + choice)
        fun decide(condition: ZflCondition?, holds: Boolean, noop: SequenceNoop?, line: Int?) =
            copy(marks = marks + SequenceDecision(stack.last(), runs.size, condition, holds, noop, line))
        fun send(call: SequenceAsyncCall) = copy(asyncCalls = asyncCalls + (stack.last() to asyncCalls[stack.last()].orEmpty() + call))
    }

    private data class Entry(val command: String, val message: Int, val run: Int, val choice: Int)

    private data class Outcome(
        val state: State,
        val events: List<String>,
        val responses: List<String>,
        val emitter: SequenceParticipant,
        /** The `@outcome` of the alternative taken, if it has one. */
        val label: String? = null,
        val failure: Boolean = false,
        val noop: SequenceNoop? = null
    )

    private data class AltSpec(
        val label: String,
        val events: List<String>,
        val responses: List<String>,
        val failure: Boolean,
        /** The `@outcome` the alternative is written with, if any. */
        val outcome: String? = null
    )

    private val terminalOutcome: Map<String, String> = buildMap {
        flow.end.endOutcomes.forEach { (outcome, events) -> events.forEach { if (it !in this) put(it, outcome) } }
    }

    private val execs: List<Exec> = flow.commands.flatMap { command -> execsOf(command) }

    /** The commands the flow calls and does not declare, by the name of the call. */
    private val externals: Map<String, Exec> = flow.externalCalls().associate { call ->
        val participant = call.target?.let { SequenceParticipant(sequenceParticipantAlias(it.service), it.service, ParticipantKind.PARTICIPANT, it.system) } ?: participantOf(null as ZflCommand?)
        call.action to Exec(call.action, emptyList(), emptyList(), participant, external = true)
    }

    private val execsByTrigger: Map<String, List<Exec>> =
        execs.flatMap { exec -> exec.triggers.distinct().map { it to exec } }.groupBy({ it.first }, { it.second })

    private fun execsOf(command: ZflCommand): List<Exec> {
        if (command.occurrences.isEmpty()) {
            val triggers = flow.policies.filter { it.command == command.name }.flatMap { it.triggers }
            return listOf(Exec(command.name, triggers, command.steps, participantOf(command), rules = command.rules))
        }
        return command.occurrences.map { occurrence ->
            val label = occurrence.service ?: command.service ?: occurrence.system ?: command.system ?: command.name
            val system = occurrence.system ?: command.system
            Exec(
                name = command.name,
                triggers = occurrence.triggers,
                steps = occurrence.steps.ifEmpty { command.steps },
                participant = SequenceParticipant(sequenceParticipantAlias(label), label, ParticipantKind.PARTICIPANT, system),
                policy = flow.policies.filter { it.command == command.name && it.triggers == occurrence.triggers && it.fromTimerBlock == ("@timer[" in occurrence.key) }
                    .let { candidates -> candidates.firstOrNull { it.sourceRef == occurrence.sourceRef } ?: candidates.firstOrNull() },
                rules = occurrence.rules
            )
        }
    }

    private fun participantOf(command: ZflCommand?): SequenceParticipant {
        val label = command?.service ?: command?.system ?: command?.name ?: "Flow"
        return SequenceParticipant(sequenceParticipantAlias(label), label, ParticipantKind.PARTICIPANT, command?.system)
    }

    private fun participantOf(commandName: String): SequenceParticipant =
        calleeFor(commandName)?.participant ?: participantOf(flow.commands.firstOrNull { it.name == commandName })

    private fun calleeFor(name: String): Exec? {
        val candidates = execs.filter { it.name == name }
        return candidates.firstOrNull { it.triggers.isEmpty() } ?: candidates.firstOrNull() ?: externals[name]
    }

    private fun participantForStart(start: ZflStart): SequenceParticipant {
        val label = start.actor ?: start.timer ?: start.system ?: start.name
        val kind = if (start.actor != null) ParticipantKind.ACTOR else ParticipantKind.PARTICIPANT
        return SequenceParticipant(sequenceParticipantAlias(label), label, kind, if (start.actor != null) null else start.system)
    }

    /** The policy that makes [exec] run on [event]: the one of its own occurrence, else the first listing [event]. */
    private fun policyFor(exec: Exec, event: String): ZflPolicy? =
        exec.policy ?: flow.policies.firstOrNull { it.command == exec.name && event in it.triggers }

    private fun annotated(policy: ZflPolicy?): ZflPolicy? =
        policy?.takeIf { it.title != null || it.actor != null || it.timer != null }

    private fun eventRefs(names: Collection<String>): List<String> =
        names.flatMap { listOf("event:$it", "readModel:$it") }

    private fun participantForActor(name: String) =
        SequenceParticipant(sequenceParticipantAlias(name), name, ParticipantKind.ACTOR)

    /**
     * The messages that make [exec] run because of [event] sent by [sender]. A policy with `@actor`
     * has the actor call the service instead; with `@timer` a note gives the timer; `@title` names the call.
     */
    private fun enter(before: State, sender: SequenceParticipant, exec: Exec, event: String, startOfFlow: Boolean, choiceFrom: Int): Pair<State, SequenceParticipant?> {
        val state = before.copy(entries = before.entries + Entry(exec.name, before.messages.size, before.runs.size, choiceFrom))
        val found = policyFor(exec, event)
        val policy = annotated(found)
        val name = policy?.title ?: exec.name
        val identity = listOfNotNull("command:${exec.name}", found?.let { flowPolicyNodeId(it) }) + eventRefs(listOf(event))
        policy?.actor?.let { actorName ->
            val actor = participantForActor(actorName)
            return state.add(SequenceMessage(actor, exec.participant, name, false, refs = identity, rules = exec.rules)) to actor
        }
        var next = state
        // a timer on the policy that follows a start is noted before the first arrow naming the command
        if (startOfFlow) policy?.timer?.let { next = next.add(timerNote(exec, it, identity)) }
        next = next.add(SequenceMessage(sender, exec.participant, if (startOfFlow) name else event, !startOfFlow, refs = identity, rules = if (startOfFlow) exec.rules else emptyList()))
        if (!startOfFlow) {
            policy?.timer?.let { next = next.add(timerNote(exec, it, identity)) }
            next = next.add(SequenceMessage(exec.participant, exec.participant, name, false, refs = identity, rules = exec.rules))
        }
        return next to null
    }

    private fun timerNote(exec: Exec, timer: String, identity: List<String>) =
        SequenceMessage(exec.participant, exec.participant, "⏳ $timer", false, note = true, refs = identity)

    fun paths(): List<SequencePath> {
        val found = mutableListOf<SequencePath>()
        flow.starts.forEachIndexed { index, start ->
            val startParticipant = participantForStart(start)
            val consumers = execsByTrigger[start.name].orEmpty()
            consumers.forEachIndexed { consumerIndex, exec ->
                var state = State()
                if (consumers.size > 1) state = state.choose(SequenceChoice(exec.name, consumerIndex, consumerIndex == 0))
                val (entered, actor) = enter(state, startParticipant, exec, start.name, true, 0)
                run(exec, entered, start.name).forEach { outcome ->
                    deliver(listOf(outcome.events, outcome.responses), outcome.emitter, answered(outcome, actor), index, start, found, answeredEvents(outcome, actor))
                }
            }
        }
        return found
            .distinctBy { Triple(it.endOutcome, it.messages, it.choices) }
            .sortedWith(
                compareBy<SequencePath> { it.startIndex }
                    .thenBy { it.choices.size }
                    .thenComparator { a, b -> compareRanks(a.choices, b.choices) }
            )
    }

    /** A command entered by a delivery, with what follows it up to the next one; or a cycle already found, which has no [entry]. */
    private class Stretch(val part: SequencePart, val entry: Pair<String, SequenceMessage>?)

    /**
     * The path that ends with [messages], with each cycle once (spec:flows/eventflow#ef-r27); empty when it has none. A turn goes from
     * where a command is entered to where it is entered again the same way: its first entry may have come from outside the cycle,
     * and a command run again from outside it makes no turn. The cycles inside a turn are found first.
     */
    private fun partsOf(state: State, messages: List<SequenceMessage>): List<SequencePart> {
        val entries = state.entries
        if (entries.distinctBy { it.command }.size == entries.size) return emptyList()
        var stretches = entries.mapIndexed { index, entry ->
            val next = entries.getOrNull(index + 1)
            Stretch(
                SequencePart(messages.subList(entry.message, next?.message ?: messages.size), state.choices.subList(entry.choice, next?.choice ?: state.choices.size)),
                entry.command to messages[entry.message],
            )
        }
        while (true) {
            fun again(index: Int): Int? = stretches[index].entry?.let { entry -> (index + 1 until stretches.size).firstOrNull { stretches[it].entry == entry } }
            val ends = stretches.indices.map(::again)
            val first = ends.indices.firstOrNull { index -> ends[index]?.let { end -> (index + 1 until end).none { inner -> ends[inner]?.let { it <= end } == true } } == true } ?: break
            val end = ends[first]!!
            val loop = SequenceLoop(stretches[first].entry!!.first, 1, stretches.subList(first, end).map { it.part })
            val before = stretches.getOrNull(first - 1)?.part?.loop?.let { sameCycle(it, loop) }
            stretches = stretches.take(if (before == null) first else first - 1) + Stretch(SequencePart(loop = before ?: loop), null) + stretches.drop(end)
        }
        if (stretches.none { it.part.loop != null }) return emptyList()
        return listOf(SequencePart(messages.take(entries.first().message), state.choices.take(entries.first().choice))) + stretches.map { it.part }
    }

    /** One cycle for two turns in a row that differ at most in the cycles inside them: the turn that has more; null when they are two cycles. */
    private fun sameCycle(one: SequenceLoop, other: SequenceLoop): SequenceLoop? {
        fun covers(turn: List<SequencePart>, less: List<SequencePart>): Boolean =
            messagesOf(turn) == messagesOf(less) && labelsOf(turn) == labelsOf(less) || without(turn).any { covers(it, less) }
        val turn = if (covers(one.turn, other.turn)) one.turn else if (covers(other.turn, one.turn)) other.turn else return null
        return SequenceLoop(one.command, one.turns + other.turns, turn)
    }

    /** The happy path (D22), or null when the flow has no path. */
    fun happy(paths: List<SequencePath>): SequencePath? {
        val firstStart = paths.minOfOrNull { it.startIndex } ?: return null
        val candidates = paths.filter { it.startIndex == firstStart }
        candidates.firstOrNull { path -> path.choices.all { it.preferred } }?.let { return it }
        flow.end.endOutcomes.keys.forEach { outcome ->
            candidates.filter { it.endOutcome == outcome }.minByOrNull { it.choices.size }?.let { return it }
        }
        return candidates.firstOrNull()
    }

    private fun compareRanks(a: List<SequenceChoice>, b: List<SequenceChoice>): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val c = a[i].rank.compareTo(b[i].rank)
            if (c != 0) return c
        }
        return 0
    }

    private fun deliver(
        batches: List<List<String>>,
        emitter: SequenceParticipant,
        state: State,
        startIndex: Int,
        start: ZflStart,
        out: MutableList<SequencePath>,
        /** Events already drawn as the reply to an actor: a terminal among them is not echoed again. */
        answered: Set<String> = emptySet()
    ) {
        val live = batches.filter { it.isNotEmpty() }
        val head = live.firstOrNull() ?: return
        val terminals = head.filter { it in terminalOutcome }
        if (terminals.isNotEmpty()) {
            val messages = state.messages + terminals.filter { it !in answered }
                .map { SequenceMessage(emitter, emitter, it, true, refs = eventRefs(listOf(it))) }
            out += SequencePath(startIndex, start, terminalOutcome.getValue(terminals.first()), messages, emitter, state.choices, state.runs, terminals.first(), partsOf(state, messages))
            return
        }
        val event = head.first()
        val remaining = listOf(head.drop(1)) + live.drop(1)
        val consumers = execsByTrigger[event].orEmpty()
        if (consumers.isEmpty()) {
            deliver(remaining, emitter, state, startIndex, start, out)
            return
        }
        consumers.forEachIndexed { index, exec ->
            var next = state
            val choiceFrom = state.choices.size
            if (consumers.size > 1) next = next.choose(SequenceChoice(exec.name, index, index == 0))
            val (entered, actor) = enter(next, emitter, exec, event, false, choiceFrom)
            run(exec, entered, event).forEach { outcome ->
                deliver(listOf(outcome.events) + remaining, outcome.emitter, answered(outcome, actor), startIndex, start, out, answeredEvents(outcome, actor))
            }
        }
    }

    /** The state after [outcome], with the answer sent back to the actor of a policy with `@actor`. */
    private fun answered(outcome: Outcome, actor: SequenceParticipant?): State {
        if (actor == null) return outcome.state
        val replied = outcome.events.ifEmpty { outcome.responses }
        val text = replied.joinToString(", ")
        if (text.isBlank()) return outcome.state
        return outcome.state.add(SequenceMessage(outcome.emitter, actor, text, true, refs = eventRefs(replied)))
    }

    /** The names [answered] drew as the reply to the actor. */
    private fun answeredEvents(outcome: Outcome, actor: SequenceParticipant?): Set<String> =
        if (actor == null) emptySet() else outcome.events.ifEmpty { outcome.responses }.toSet()

    /** The commands that run when [event] is emitted, in the flow's order: every policy or timer that lists it. */
    fun consumers(event: String): List<String> = execsByTrigger[event].orEmpty().map { it.name }

    /**
     * The ways [command] can run when [trigger] runs it (null: when it is called), each with the runs of its calls and
     * what it ends with. Its calls are followed, the events it emits are not.
     */
    fun runOutcomes(command: String, trigger: String?): List<SequenceRunOutcome> {
        val exec = execs.firstOrNull { it.name == command && trigger != null && trigger in it.triggers } ?: calleeFor(command)
            ?: return emptyList()
        return runOutcomes(exec, trigger)
    }

    private fun runOutcomes(exec: Exec, trigger: String?): List<SequenceRunOutcome> =
        run(exec, State(), trigger).map { SequenceRunOutcome(it.state.runs, it.events + it.responses, it.state.callers, it.state.marks) }

    /** What a consumer runs, by its id: the occurrences of the commands, then the commands of other systems. */
    private val runnable: List<Exec> = execs + externals.values

    private val consumerList: List<SequenceConsumer> = runnable.mapIndexed { index, exec -> SequenceConsumer(index, exec.name, exec.triggers, exec.policy) }

    /** The occurrences that run when [event] is emitted, one per `when` or `timer` block that lists it, in the flow order. */
    fun consumersOf(event: String): List<SequenceConsumer> = consumerList.filter { event in it.triggers }

    /** Every occurrence of [command], in the flow order. */
    fun consumersOfCommand(command: String): List<SequenceConsumer> = consumerList.filter { it.command == command }

    /** The occurrence a call of [command] runs: its `do` block, else its first one (spec:dsl-kotlin/flow-explorer#fx-g5). */
    fun calledConsumer(command: String): SequenceConsumer? = calleeFor(command)?.let { consumerList[runnable.indexOf(it)] }

    /** The occurrence a `timer` block runs, by the block it comes from. */
    fun timerConsumer(timer: io.zenwave360.language.zfl.semantic.ZflTimer): SequenceConsumer? =
        consumerList.firstOrNull { it.policy?.fromTimerBlock == true && it.policy.sourceRef == timer.sourceRef }
            ?: consumerList.firstOrNull { it.command == timer.command && (timer.after == null || timer.after in it.triggers) }

    /** Every way [consumer] can run when [trigger] runs it, each with the runs of its calls. */
    fun runOutcomes(consumer: SequenceConsumer, trigger: String?): List<SequenceRunOutcome> = runOutcomes(runnable[consumer.id], trigger)

    private fun run(exec: Exec, state: State, trigger: String?): List<Outcome> {
        if (exec.external && answersOf(exec.name) != null) return externalReplies(exec, null, state, trigger)
        val visits = state.visits[exec.name] ?: 0
        if (maxCallDepth != null) {
            if (state.stack.size >= maxCallDepth) {
                depthTruncated = true
                return emptyList()
            }
        } else if (visits >= maxVisitsPerPath) return emptyList()
        val index = state.runs.size
        val started = state.copy(
            visits = state.visits + (exec.name to visits + 1), runs = state.runs + SequenceRun(exec.name, trigger),
            callers = state.callers + state.stack.lastOrNull(), stack = state.stack + index,
        )
        val outcomes = walk(exec.steps, exec.participant, started)
            .ifEmpty { if (silentOutcomes) listOf(Outcome(started, emptyList(), emptyList(), exec.participant)) else emptyList() }
        // a run's result is known once its alternative is, and is recorded on the run
        val finished = outcomes.map { outcome ->
            val runs = outcome.state.runs.toMutableList()
            runs[index] = runs[index].copy(events = outcome.events, responses = outcome.responses, outcome = outcome.label, noop = outcome.noop, asyncCalls = outcome.state.asyncCalls[index].orEmpty())
            outcome.copy(state = outcome.state.copy(runs = runs, stack = state.stack))
        }
        if (maxOutcomes != null && finished.size > maxOutcomes) {
            outcomesTruncated = true
            return finished.take(maxOutcomes)
        }
        return finished
    }

    private fun walk(steps: List<ZflActionStep>, owner: SequenceParticipant, state: State): List<Outcome> {
        val guarded = if (conditions) steps.indexOfFirst { it is ZflNoopStep || it is ZflCallStep || conditionOf(it) != null } else -1
        if (guarded >= 0 && (steps[guarded] as? ZflCallStep)?.async == true) return cut(asyncLine(steps, guarded, owner, state))
        if (guarded >= 0 && (steps[guarded] !is ZflCallStep || conditionOf(steps[guarded]) != null)) return cut(guardedLine(steps, guarded, owner, state))
        val callIndex = steps.indexOfFirst { it is ZflCallStep && !it.async }
        val before = if (callIndex < 0) steps else steps.subList(0, callIndex)
        var base = state
        before.filterIsInstance<ZflCallStep>().forEach { call ->
            base = base.add(SequenceMessage(owner, participantOf(call.action), "async call ${call.target?.command ?: call.action}", false, rules = calleeFor(call.action)?.rules.orEmpty()))
        }
        // a `noop` is noted where it stands: the path that goes on is the one where its condition does not hold (ZFL-X5)
        before.filterIsInstance<ZflNoopStep>().forEach { noop ->
            base = base.add(SequenceMessage(owner, owner, noopLabel(noop), false, note = true))
        }
        val specs = altSpecs(before)
        val preferred = specs.indexOfFirst { !it.failure }.coerceAtLeast(0)
        val results = mutableListOf<Outcome>()
        specs.forEachIndexed { index, spec ->
            val chosen = if (specs.size > 1) base.choose(SequenceChoice(spec.label, index, index == preferred)) else base
            results += Outcome(chosen, spec.events, spec.responses, owner, spec.outcome, spec.failure)
        }
        if (callIndex >= 0) {
            results += call(steps[callIndex] as ZflCallStep, steps.subList(callIndex + 1, steps.size), owner, base)
        }
        return cut(results)
    }

    private fun cut(results: List<Outcome>): List<Outcome> =
        if (maxOutcomes != null && results.size > maxOutcomes) {
            outcomesTruncated = true
            results.take(maxOutcomes)
        } else results

    private fun conditionOf(step: ZflActionStep): ZflCondition? = when (step) {
        is ZflNoopStep -> step.condition
        is ZflCallStep -> step.condition
        is ZflSignalStep -> step.condition
        else -> null
    }

    /**
     * The line [index] of [steps], a `noop` or one with a condition (spec:dsl-kotlin/zfl-language#zfl-x5): what it does where its
     * condition holds, and the lines after it where it does not. The signals before it are alternatives, as before a call.
     */
    private fun guardedLine(steps: List<ZflActionStep>, index: Int, owner: SequenceParticipant, state: State): List<Outcome> {
        val step = steps[index]
        val condition = conditionOf(step)
        val before = steps.subList(0, index).let { if (it.any { step -> step is ZflSignalStep }) walk(it, owner, state) else emptyList() }
        // the events of one `emits A, B` line share its condition
        val next = index + if (step is ZflSignalStep) step.eventCount - step.eventIndex else 1
        val rest = steps.drop(next)
        val line = when (step) {
            is ZflNoopStep -> step.line
            is ZflCallStep -> step.line
            is ZflSignalStep -> step.line
            else -> null
        }
        val taken = when (step) {
            is ZflNoopStep -> listOf(noopExit(state, owner, condition, step.reason, line))
            is ZflCallStep -> call(step, rest, owner, state.decide(condition, true, null, line))
            else -> walk(steps.subList(index, minOf(next, steps.size)).map { (it as ZflSignalStep).copy(condition = null) }, owner, state.decide(condition, true, null, line))
        }
        if (condition == null) return before + taken
        val passed = state.decide(condition, false, null, line)
        return before + taken + walk(rest, owner, passed).ifEmpty { listOf(Outcome(passed, emptyList(), emptyList(), owner)) }
    }

    /** The `async call` at [index] of [steps]: it is sent with what the command emits, and ends it unless [linesAfterAsyncCall]. */
    private fun asyncLine(steps: List<ZflActionStep>, index: Int, owner: SequenceParticipant, state: State): List<Outcome> {
        val call = steps[index] as ZflCallStep
        val sent = state.send(SequenceAsyncCall(call.action, call.line))
        val lines = steps.take(index) + if (linesAfterAsyncCall) steps.drop(index + 1) else emptyList()
        return walk(lines, owner, sent).ifEmpty { listOf(Outcome(sent, emptyList(), emptyList(), owner)) }
    }

    private fun noopExit(state: State, owner: SequenceParticipant, condition: ZflCondition?, reason: String?, line: Int?): Outcome {
        val noop = SequenceNoop(reason, condition?.text, line)
        return Outcome(state.decide(condition, true, noop, line), emptyList(), emptyList(), owner, noop = noop)
    }

    /**
     * The replies of a `call … returns` (spec:dsl-kotlin/flow-explorer#fx-r15): a failure (`@failure` in the flow, one of the ZDL, or an
     * answer an `on` handles that the ZDL does not say is a success) is a branch without the state read; any other is not one, the call
     * answers with the member.
     */
    private fun readReplies(call: ZflCallStep, member: String, callee: Exec, sent: State, replies: List<Outcome>): List<Outcome> {
        if (replies.isEmpty()) return replies
        val known = answersOf(callee.name)
        fun handled(name: String) = call.handlers.any { it.endOutcome == name }
        val (failed, answered) = replies.partition { reply ->
            reply.failure || reply.responses.any { known?.kindOf(it) == ZdlAnswerKind.FAILURE } ||
                (reply.events + reply.responses).any { handled(it) && known?.kindOf(it) != ZdlAnswerKind.SUCCESS }
        }
        val index = sent.runs.size
        // the member is an answer by its type, also when the command does not list it
        val brought = listOf(member).filter { known?.kindOf(it) == ZdlAnswerKind.SUCCESS }
        val read = answered.map { reply ->
            // a success that an `on` handles is not a failure: the member is read and the `on` fires
            if ((reply.events + reply.responses).any(::handled)) return@map reply
            val success = reply.responses.filter { known?.kindOf(it) == ZdlAnswerKind.SUCCESS }
            val runs = reply.state.runs.toMutableList().also { it[index] = it[index].copy(responses = emptyList(), unheard = (it[index].unheard + success).ifEmpty { if (reply.events.isEmpty() && reply.responses.isEmpty() && reply.noop == null) brought else emptyList() }) }
            reply.copy(state = reply.state.copy(runs = runs), responses = emptyList())
        }.distinctBy { it.state.runs to it.state.marks }.ifEmpty {
            val run = SequenceRun(callee.name, null, unheard = brought)
            val answer = SequenceAnswer(sent.stack.last(), index + 1, index, silent = false, member = null).takeIf { mayStaySilent(callee.name) }
            listOf(Outcome(sent.copy(runs = sent.runs + run, callers = sent.callers + sent.stack.lastOrNull(), marks = sent.marks + listOfNotNull(answer)), emptyList(), emptyList(), callee.participant))
        }
        fun mark(reply: Outcome, lost: Boolean) =
            reply.copy(state = reply.state.copy(marks = reply.state.marks + SequenceRead(sent.stack.last(), reply.state.runs.size, member, lost)))
        return read.map { mark(it, false) } + failed.map { mark(it, true) }
    }

    /** True when [count] outcomes were produced already and [maxOutcomes] says to produce no more: the expansion stops while it is generated. */
    private fun spent(count: Int): Boolean {
        if (maxOutcomes == null || count < maxOutcomes) return false
        outcomesTruncated = true
        return true
    }

    /** The replies where the command called does nothing: it runs as in [replies] up to where that is known, and nothing comes back. */
    private fun silentReplies(call: ZflCallStep, sent: State, replies: List<Outcome>): List<Outcome> = replies.filter { it.noop == null }.map { reply ->
        val mark = SequenceAnswer(sent.stack.last(), reply.state.runs.size, sent.runs.size, silent = true, member = call.returns)
        val runs = reply.state.runs.toMutableList().also { it[sent.runs.size] = it[sent.runs.size].copy(unheard = emptyList()) }
        Outcome(reply.state.copy(runs = runs, marks = reply.state.marks + mark), emptyList(), emptyList(), reply.emitter)
    }.distinctBy { it.state.runs to it.state.marks }

    /**
     * What a command of another system answers: what an `on` of the [call] handles, and every other way its ZDL says it may fail or succeed, that no
     * `on` hears: the same as a command of the flow that declares them (spec:dsl-kotlin/flow-explorer#fx-r15). A success not heard keeps its
     * events, which say what row it took. An `on` the method cannot answer is none of them. An `async call`, null, has no `on`. Where the
     * ZDL is not known, every `on` is a failure.
     */
    private fun externalReplies(callee: Exec, call: ZflCallStep?, sent: State, trigger: String? = null): List<Outcome> {
        fun reply(responses: List<String>, failure: Boolean, unheard: List<String> = emptyList()) = Outcome(
            sent.copy(runs = sent.runs + SequenceRun(callee.name, trigger, responses = responses, unheard = unheard), callers = sent.callers + sent.stack.lastOrNull()),
            emptyList(), responses, callee.participant, failure = failure,
        )
        val handled = call?.handlers.orEmpty().map { it.endOutcome }.distinct()
        val known = answersOf(callee.name) ?: return listOf(reply(emptyList(), failure = false)) + handled.map { reply(listOf(it), failure = true) }
        val answered = handled.filter { known.kindOf(it) != ZdlAnswerKind.UNKNOWN }
        return known.unansweredSuccesses(answered).map { reply(emptyList(), failure = false, unheard = it) } +
            answered.map { reply(listOf(it), failure = known.kindOf(it) != ZdlAnswerKind.SUCCESS) } + known.unansweredFailures(answered).map { reply(it, failure = true) }
    }

    /**
     * The [replies] of a command of the flow without the ones its ZDL method cannot answer (spec:dsl-kotlin/zfl-language#zfl-x8). A success that
     * no other of them answers takes their place: the method still gives it, and the flow does not hear it. What a command emits stays.
     */
    private fun answerable(callee: Exec, sent: State, replies: List<Outcome>): List<Outcome> {
        val known = answersOf(callee.name) ?: return replies
        val (unknown, kept) = replies.partition { reply -> reply.events.isEmpty() && reply.responses.isNotEmpty() && reply.responses.all { known.kindOf(it) == ZdlAnswerKind.UNKNOWN } }
        if (unknown.isEmpty()) return replies
        val unheard = known.unansweredSuccesses(kept.flatMap { it.events + it.responses })
        return kept + unknown.flatMap { reply ->
            unheard.map { way ->
                val runs = reply.state.runs.toMutableList().also { it[sent.runs.size] = it[sent.runs.size].copy(responses = emptyList(), unheard = way, outcome = null) }
                Outcome(reply.state.copy(runs = runs), emptyList(), emptyList(), reply.emitter)
            }
        }.distinctBy { it.state.runs to it.state.marks }
    }

    private fun call(
        call: ZflCallStep,
        rest: List<ZflActionStep>,
        owner: SequenceParticipant,
        state: State
    ): List<Outcome> {
        val callee = calleeFor(call.action)
        // `call X returns M` (ZFL-X6): the arrow says what the call brings
        val name = call.target?.command ?: call.action
        val label = call.returns?.let { "$name returns $it" } ?: name
        val sent = state.add(SequenceMessage(owner, participantOf(call.action), label, false, refs = listOf("command:${call.action}"), rules = callee?.rules.orEmpty()))
        if (callee == null) return walk(rest, owner, sent)
        val ran = if (callee.external) externalReplies(callee, call, sent) else answerable(callee, sent, run(callee, sent, null))
        val silentToo = conditions && mayStaySilent(callee.name)
        val heard = if (!silentToo) ran else ran.map { reply ->
            if (reply.noop != null) reply
            else reply.copy(state = reply.state.copy(marks = reply.state.marks + SequenceAnswer(sent.stack.last(), reply.state.runs.size, sent.runs.size, silent = false, member = null)))
        }
        val replies = (if (conditions && call.returns != null) readReplies(call, call.returns, callee, sent, heard) else heard) +
            if (silentToo) silentReplies(call, sent, ran) else emptyList()
        // a call that brings a member answers with data, not with an event; a `noop` of the callee answers nothing:
        // in both the caller goes on (ZFL-X5, ZFL-X6)
        if (replies.isEmpty() && (call.returns != null || callee.steps.any { it is ZflNoopStep })) {
            val noted = callee.steps.filterIsInstance<ZflNoopStep>()
                .fold(sent) { acc, noop -> acc.add(SequenceMessage(callee.participant, callee.participant, noopLabel(noop), false, note = true)) }
            return walk(rest, owner, noted)
        }
        val several = replies.size > 1
        val restEmits = rest.any { it is ZflSignalStep && (it.emits || it.response) }
        // with only `noop` lines after the call, the command ends with what the call emits where none of them applies, as without them (spec:dsl-kotlin/flow-explorer#fx-r15)
        val onlyNoops = conditions && rest.isNotEmpty() && rest.all { it is ZflNoopStep }
        val results = mutableListOf<Outcome>()
        replies.forEach { reply ->
            if (spent(results.size)) return@forEach
            val single = when {
                reply.events.size == 1 -> reply.events.single()
                reply.events.isEmpty() && reply.responses.size == 1 -> reply.responses.single()
                else -> null
            }
            val text = single ?: reply.events.joinToString(", ")
            if (text.isBlank()) {
                // nothing to handle, the caller goes on
                if (conditions || callee.external) {
                    results += walk(rest, owner, reply.state).ifEmpty { if (silentOutcomes) listOf(Outcome(reply.state, emptyList(), emptyList(), owner)) else emptyList() }
                }
                return@forEach
            }
            val replied = reply.state.add(
                SequenceMessage(reply.emitter, owner, text, true, refs = eventRefs(reply.events.ifEmpty { reply.responses }))
            )
            val handlers = if (single == null) emptyList() else call.handlers.filter { it.endOutcome == single }
            if (handlers.isEmpty()) {
                val continued = walk(rest, owner, replied)
                if (continued.isEmpty() && !restEmits && reply.events.isNotEmpty()) {
                    results += Outcome(replied, reply.events, emptyList(), owner, reply.label)
                } else if (continued.isEmpty() && silentOutcomes) {
                    results += Outcome(replied, emptyList(), emptyList(), owner)
                } else {
                    results += if (!onlyNoops) continued else continued.map { if (it.noop == null) it.copy(events = reply.events, label = reply.label) else it }
                }
                return@forEach
            }
            handlers.forEach { handler ->
                if (spent(results.size)) return@forEach
                val signal = handler.signal
                val action = handler.action
                if (signal != null && signal.noop && conditions) {
                    results += noopExit(replied, owner, null, signal.noopReason, handler.line)
                } else if (signal != null) {
                    var next = replied
                    val outcome = signal.outcome
                    if (several && outcome != null && next.choices.isNotEmpty()) {
                        next = next.copy(choices = next.choices.dropLast(1) + next.choices.last().copy(label = outcome))
                    }
                    val failure = signal.options.containsKey("failure")
                    results += if (signal.response && !signal.emits) {
                        Outcome(next, emptyList(), signal.events, owner, outcome, failure)
                    } else {
                        Outcome(next, signal.events, emptyList(), owner, outcome, failure)
                    }
                } else if (action != null) {
                    results += call(
                        handler.chainedCall ?: ZflCallStep(action),
                        rest,
                        owner,
                        replied
                    )
                }
            }
        }
        return results
    }

    private fun noopLabel(noop: ZflNoopStep): String =
        listOfNotNull("noop", noop.condition?.let { "when ${it.text}" }, noop.reason?.let { "($it)" }).joinToString(" ")

    /** Emissions sharing an `@outcome` are one alternative; any other emission or response is its own. */
    private fun altSpecs(steps: List<ZflActionStep>): List<AltSpec> {
        val specs = mutableListOf<AltSpec>()
        val byOutcome = mutableMapOf<String, Int>()
        var lastLine: Int? = null
        steps.filterIsInstance<ZflSignalStep>().filter { it.emits || it.response }.forEach { step ->
            val outcome = step.options["outcome"]
            val failure = step.options.containsKey("failure")
            if (step.emits && outcome != null) {
                val existing = byOutcome[outcome]
                if (existing != null) {
                    val spec = specs[existing]
                    specs[existing] = spec.copy(events = spec.events + step.endOutcome, failure = spec.failure || failure)
                } else {
                    byOutcome[outcome] = specs.size
                    specs += AltSpec(outcome, listOf(step.endOutcome), emptyList(), failure, outcome)
                }
            } else if (step.emits) {
                if (emitLinesTogether && step.eventIndex > 0 && lastLine != null) {
                    specs[lastLine!!] = specs[lastLine!!].copy(events = specs[lastLine!!].events + step.endOutcome, failure = specs[lastLine!!].failure || failure)
                } else {
                    lastLine = specs.size
                    specs += AltSpec(step.endOutcome, listOf(step.endOutcome), emptyList(), failure)
                }
            } else {
                specs += AltSpec(outcome ?: step.endOutcome, emptyList(), listOf(step.endOutcome), failure, outcome)
            }
        }
        return specs
    }
}

