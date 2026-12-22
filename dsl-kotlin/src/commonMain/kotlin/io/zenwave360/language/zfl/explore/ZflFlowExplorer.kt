package io.zenwave360.language.zfl.explore

import io.zenwave360.language.eventflow.view.FlowGraph
import io.zenwave360.language.eventflow.view.SequenceConsumer
import io.zenwave360.language.eventflow.view.SequenceDecision
import io.zenwave360.language.eventflow.view.SequenceNoop
import io.zenwave360.language.eventflow.view.SequenceRun
import io.zenwave360.language.eventflow.view.SequenceRunOutcome
import io.zenwave360.language.eventflow.view.ZflSequencePaths
import io.zenwave360.language.eventflow.view.ZflToFlowGraphTransformer
import io.zenwave360.language.eventflow.view.flowPolicyNodeId
import io.zenwave360.language.eventflow.view.noopExits
import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.zfl.explore.CommandSteps.Branch
import io.zenwave360.language.zfl.explore.CommandSteps.Change
import io.zenwave360.language.zfl.explore.CommandSteps.Companion.GONE
import io.zenwave360.language.zfl.explore.CommandSteps.Pause
import io.zenwave360.language.zfl.explore.CommandSteps.Plan
import io.zenwave360.language.zfl.semantic.ZflActionStep
import io.zenwave360.language.zfl.semantic.ZflCallStep
import io.zenwave360.language.zfl.semantic.ZflCondition
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.ZflNoopStep
import io.zenwave360.language.zfl.semantic.ZflPolicy
import io.zenwave360.language.zfl.semantic.ZflSignalStep
import io.zenwave360.language.zfl.semantic.ZflSemanticModel
import io.zenwave360.language.zfl.semantic.ZflStart

/**
 * Explores the control of one instance of a flow, breadth first from each `start`, over every order in which its pending
 * deliveries and armed timers can happen (spec:dsl-kotlin/flow-explorer#fx-r1, spec:dsl-kotlin/flow-explorer#fx-r5). It reads
 * the resolved ZFL and the ZDL of each system, by system name, as [io.zenwave360.language.zfl.walk.ZflLifecycleWalker] does
 * (spec:dsl-kotlin/flow-explorer#fx-r2), and the order of the lines of a command from [ZflSequencePaths].
 *
 * A state is the state of each view member with a lifecycle, the pending deliveries, the timers, the ends reached and the
 * retry counters (spec:dsl-kotlin/flow-explorer#fx-r4); two states that differ only in the order of a multiset are one.
 * Successors come in a stable order, so the same input gives the same states, ids and output on the JVM and on JS.
 *
 * An event is delivered once to each `when` that names it, each with its own body (spec:dsl-kotlin/flow-explorer#fx-s2), and a
 * timer runs the body of its own `timer` block. A `start` with `@time("… after E and not A or B")` is a timer of the other
 * starts' explorations, armed by E and disarmed by A and B (spec:dsl-kotlin/flow-explorer#fx-s8, `legacyTime=afterPattern`).
 * With `unlessRace=true` a timer an `unless` event cancelled may still fire once (spec:dsl-kotlin/flow-explorer#fx-r16).
 *
 * An `and` join takes its events one delivery at a time and runs its command with the one that completes it
 * (spec:dsl-kotlin/flow-explorer#fx-s10); an `async call` is pending work of its own (spec:dsl-kotlin/flow-explorer#fx-s3).
 *
 * The conditions of a command are evaluated on the state at their line, and a `noop` is a step that changes nothing
 * (spec:dsl-kotlin/flow-explorer#fx-r15).
 *
 * [checks] run on each finished start (spec:dsl-kotlin/flow-explorer#fx-r6); without any, a complete exploration answers
 * [ZflExplorationResult.EXPLORED] and says that no check ran.
 */
class ZflFlowExplorer(
    private val semantics: Semantics = Semantics(),
    private val checks: List<ZflExplorationCheck> = emptyList(),
    /** The built-in checks of FX-R6 to run, by id; none to explore without checking. */
    private val enabled: Set<String> = ZflExplorationChecks.ALL,
    /** At most one per flow, keyed by the hash of its `rules` (spec:dsl-kotlin/flow-explorer#fx-r8); v1 only says what it did with it. */
    private val dataExtension: DataExtension? = null,
) {

    fun explore(model: ZflSemanticModel, zdls: Map<String, ZdlModel>): List<ZflExploration> = model.flows.map { explore(it, zdls) }

    fun explore(flow: ZflFlow, zdls: Map<String, ZdlModel>): ZflExploration = FlowRun(semantics, checks, enabled, flow, zdls, dataExtension).explore()

    private class FlowRun(val semantics: Semantics, custom: List<ZflExplorationCheck>, val enabled: Set<String>, val flow: ZflFlow, val zdls: Map<String, ZdlModel>, val dataExtension: DataExtension?) {
        private val checks: List<ZflExplorationCheck> = (if (enabled.isEmpty()) emptyList() else listOf(ZflBuiltInChecks(flow, enabled, semantics.halfJoinAtRest))) + custom
        private val rawLifecycles = ZflLifecycles(flow, flow.view?.members.orEmpty(), zdls)
        private val inferred = flow.view == null && semantics.implicitView == ImplicitView.SERVICE_AGGREGATES
        private val lifecycles = if (inferred) ZflLifecycles(flow, rawLifecycles.inferredMembers(), zdls) else rawLifecycles
        private val engine = CommandSteps(semantics, flow, lifecycles)
        private val tracked: List<Tracked> = engine.tracked
        private val names: List<String> = engine.names
        private val indexOf: Map<String, Int> = engine.indexOf
        private val many: List<Boolean> = tracked.map { it.member.many }
        private val runner = ZflSequencePaths(
            flow, silentOutcomes = true, maxCallDepth = semantics.callDepth, maxOutcomes = semantics.stateCap, emitLinesTogether = true, conditions = true,
            linesAfterAsyncCall = semantics.afterAsyncCall == AfterAsyncCall.SAME_STEP, mayStaySilent = { lifecycles.transitions(it) != null }, answersOf = lifecycles::answers,
        )
        private val graph: FlowGraph = ZflToFlowGraphTransformer().transform(ZflSemanticModel(listOf(flow), emptyMap(), emptyMap()))
        private val graphNodes: Set<String> = graph.nodes.map { it.id }.toSet()
        private val graphEdges: Map<Pair<String, String>, List<String>> = graph.edges.groupBy({ it.source to it.target }, { it.id })
        private val endEvents: Set<String> = flow.end.endOutcomes.values.flatten().toSet()
        private val legacyTime = Regex("""\bafter\s+(\w+)(\s+and\s+not\s+(.+))?$""")

        private inner class Outcomes(val list: List<SequenceRunOutcome>, val depthCut: Boolean, val outcomesCut: Boolean) {
            val plans: List<Plan> by lazy { list.map { engine.Plan(it) } }
        }

        private val outcomes = mutableMapOf<Pair<Int, String?>, Outcomes>()
        private val known = mutableMapOf<Int, SequenceConsumer>()
        private val consumerCache = mutableMapOf<String, List<SequenceConsumer>>()
        /** The consumers that are an `and` join, and the events some join names. */
        private val joins: List<SequenceConsumer> = flow.commands.flatMap { runner.consumersOfCommand(it.name) }.filter { it.policy?.joinGroups.orEmpty().isNotEmpty() }
        private val joinEvents: Set<String> = joins.flatMap { it.triggers }.toSet()

        /** A timer of one exploration: a `timer` block, or a `start` read as a timer (spec:dsl-kotlin/flow-explorer#fx-g12). */
        private class TimerDef(
            val label: String,
            val after: String?,
            val at: String?,
            val unless: List<String>,
            val consumer: SequenceConsumer?,
            /** The `start` event a timer made of a start emits when it fires. */
            val startEvent: String?,
            val line: Int?,
            val describe: String,
        )

        private val blockTimers: List<TimerDef> = flow.timers.map {
            TimerDef(it.command, it.after, it.at, it.unless, runner.timerConsumer(it), null, it.sourceRef.line, it.command + (it.after?.let { event -> " after $event" } ?: it.at?.let { at -> " at $at" }.orEmpty()))
        }.let { timers ->
            // two timers of one command and event are told apart by their line (spec:dsl-kotlin/flow-explorer#fx-r17)
            timers.map { timer ->
                if (timers.count { it.describe == timer.describe } < 2) timer
                else TimerDef(timer.label, timer.after, timer.at, timer.unless, timer.consumer, timer.startEvent, timer.line, "${timer.describe} (line ${timer.line})")
            }
        }
        private var timerDefs: List<TimerDef> = blockTimers

        private fun legacyTimersOf(start: ZflStart): List<TimerDef> =
            if (semantics.legacyTime != LegacyTime.AFTER_PATTERN) emptyList()
            else flow.starts.filter { it !== start }.mapNotNull { other ->
                val match = other.timer?.let { legacyTime.find(it) } ?: return@mapNotNull null
                val after = match.groupValues[1]
                val unless = match.groupValues[3].split(Regex("""\s+or\s+|\s*,\s*""")).map { it.trim() }.filter { it.isNotEmpty() }
                TimerDef(other.name, after, null, unless, null, other.name, other.sourceRef.line, "${other.name} after $after")
            }

        private val cycles: Map<String, Set<String>> by lazy { cycleReach() }

        // what the explorations of all the starts reached, for E6
        private val reachedStates = mutableSetOf<Pair<String, String>>()
        private val reachedEnds = mutableSetOf<String>()
        private val usedRows = mutableSetOf<String>()
        private val ranCommands = mutableSetOf<String>()
        private val ranConsumers = mutableSetOf<Int>()
        private val firedTimers = mutableSetOf<Int>()
        private val reachedOn = mutableSetOf<String>()
        private val reachedNoops = mutableSetOf<Pair<String, SequenceNoop>>()
        /** The lines of the `on { … }` and `on rules(x)` that some step found holding, by command. */
        private val reachedConditions = mutableSetOf<Pair<String, Int?>>()

        /** The line of a ZDL element: the one of [path], else of the nearest enclosing one, else of [fallback]. */
        private fun zdlLine(system: String?, path: String, fallback: String? = null): Int? {
            val model = system?.let { zdls[it] } ?: return null
            return model.lineOf(path) ?: fallback?.let(model::lineOf)
        }

        /** E6: what no trace of any start reached. It says nothing while a start is incomplete, as that start may reach it. */
        private fun neverReached(starts: List<ZflStartExploration>, notes: MutableList<String>): List<ZflExplorationFinding> {
            if (starts.isEmpty()) return emptyList()
            if (starts.any { it.result == ZflExplorationResult.INCOMPLETE }) {
                notes += "E6 was not evaluated: a start is incomplete, so what the traces did not reach is not known."
                return emptyList()
            }
            val found = mutableListOf<ZflExplorationFinding>()
            fun add(line: Int?, message: String, subject: String, system: String? = null) {
                found += ZflExplorationFinding(ZflExplorationChecks.E6, message, line, emptyList(), subject, system, ZflFindingStories.neverReached(message, subject))
            }
            tracked.forEach { member ->
                val name = member.member.aggregate
                val system = lifecycles.systemOf(name)
                member.machine.states.filter { name to it !in reachedStates }.forEach {
                    add(zdlLine(system, "enums.${member.machine.enumName}.values.$it", member.machine.path), "$name state $it is never reached", "state:$name.$it", system)
                }
                member.machine.transitions.filter { !it.aggregate && it.path !in usedRows && lifecycles.runs(it, system) }.forEach {
                    add(zdlLine(system, it.path, member.machine.path), "$name: the @transition of ${it.method} from ${it.from.joinToString(", ").ifEmpty { NONE }} to ${it.to.joinToString(", ").ifEmpty { "(same)" }} is never taken", "row:${it.path}", system)
                }
            }
            flow.end.outcomes.filter { outcome -> outcome.events.none { it in reachedEnds } }.forEach {
                add(it.variants.firstOrNull()?.sourceRef?.line, "end ${it.name} is never reached", "end:${it.name}")
            }
            flow.commands.forEach { command ->
                // a block is a `when` that delivers to the command, or the `do` of a command that is only called
                val blocks = runner.consumersOfCommand(command.name).filter { it.policy?.fromTimerBlock != true && it.triggers.isNotEmpty() }
                if (blocks.isEmpty()) {
                    if (command.name !in ranCommands) add(engine.lineOfCommand(command.name), "${command.name} is never run", "do:${command.name}")
                } else blocks.filter { it.id !in ranConsumers }.forEach {
                    add(it.policy?.sourceRef?.line ?: engine.lineOfCommand(command.name), "when ${it.triggers.joinToString(", ")} do ${command.name} is never run", "when:${it.id}")
                }
            }
            flow.timers.withIndex().filter { it.index !in firedTimers }.forEach { add(it.value.sourceRef.line, "the timer of ${it.value.command} never fires", "timer:${it.index}") }
            flow.commands.filter { it.name in ranCommands }.forEach { command ->
                engine.callSteps(command.name).flatMap { call -> call.handlers.map { call.action to it } }.distinctBy { it.first to it.second.endOutcome }
                    .filter { (action, handler) -> "${command.name}|$action|${handler.endOutcome}" !in reachedOn }
                    .forEach { (action, handler) -> add(handler.line ?: engine.lineOfCommand(command.name), "on ${handler.endOutcome} after call $action in ${command.name} is never reached", "on:${command.name}|$action|${handler.endOutcome}") }
            }
            flow.commands.filter { it.name in ranCommands }.forEach { command ->
                val dead = linesAfterAsync(command.name)
                dead.forEach { (line, call) -> add(line, "the line after async call ${call.action} in ${command.name} never runs: the async call ends the step", "afterAsync:${command.name}|$line") }
                conditionedLines(command.name).filter { (line, _) -> command.name to line !in reachedConditions && dead.none { it.first == line } }.forEach { (line, text) ->
                    add(line ?: engine.lineOfCommand(command.name), "$text in ${command.name} is never reached", "condition:${command.name}|$line")
                }
                val noops = noopsOf(command.name).filter { noop -> dead.none { it.first == noop.line } }
                noops.filter { command.name to it !in reachedNoops }.forEach {
                    add(it.line ?: engine.lineOfCommand(command.name), "${noopText(it)} in ${command.name} is never reached", "noop:${command.name}|${it.line}|${it.condition.orEmpty()}")
                }
                if (command.name !in engine.passed && noops.all { it.condition != null } && noops.any { command.name to it in reachedNoops }) {
                    add(engine.lineOfCommand(command.name), "${command.name} never does anything: its noop conditions hold in every state it is reached in", "noops:${command.name}")
                }
            }
            return found.sortedWith(compareBy({ it.line ?: 0 }, { it.subject.orEmpty() }))
        }

        private fun noopText(noop: SequenceNoop) = "noop" + noop.reason?.let { "(\"$it\")" }.orEmpty() + noop.condition?.let { " on $it" }.orEmpty()

        /** Every `noop` written in [command], those of its `on` lines included. */
        private fun noopsOf(command: String): List<SequenceNoop> =
            (linesOf(command).filterIsInstance<ZflNoopStep>().map { SequenceNoop(it.reason, it.condition?.text, it.line) } +
                engine.callSteps(command).flatMap { it.handlers }.filter { it.signal?.noop == true }.map { SequenceNoop(it.signal?.noopReason, null, it.line) }).distinct()

        /** The lines of [command] that call or emit on a condition, each with its text. */
        private fun conditionedLines(command: String): List<Pair<Int?, String>> {
            fun on(condition: ZflCondition) = if (condition.rule != null) "on ${condition.text}" else "on { ${condition.text} }"
            val steps = linesOf(command)
            return steps.mapNotNull { step ->
                when (step) {
                    is ZflCallStep -> step.condition?.let { step.line to "${on(it)} ${if (step.async) "async call" else "call"} ${step.action}" }
                    is ZflSignalStep -> step.condition?.takeIf { step.eventIndex == 0 }?.let { condition ->
                        val events = steps.filterIsInstance<ZflSignalStep>().filter { it.line == step.line }.map { it.endOutcome }.distinct().joinToString(", ")
                        step.line to "${on(condition)} ${listOfNotNull("emits".takeIf { step.emits }, "response".takeIf { step.response }).joinToString(" ")} $events"
                    }
                    else -> null
                }
            }.distinct()
        }

        /** With `afterAsyncCall=unreachable`, the lines after an `async call` of [command], each with that call (spec:dsl-kotlin/flow-explorer#fx-b2). */
        private fun linesAfterAsync(command: String): List<Pair<Int, ZflCallStep>> {
            if (semantics.afterAsyncCall != AfterAsyncCall.UNREACHABLE) return emptyList()
            val found = flow.commands.firstOrNull { it.name == command } ?: return emptyList()
            return found.occurrences.map { it.steps }.ifEmpty { listOf(found.steps) }.flatMap { steps ->
                val index = steps.indexOfFirst { it is ZflCallStep && it.async }
                if (index < 0) emptyList() else steps.drop(index + 1).mapNotNull { step ->
                    val line = when (step) {
                        is ZflCallStep -> step.line
                        is ZflNoopStep -> step.line
                        is ZflSignalStep -> step.line
                        else -> null
                    }
                    line?.let { it to steps[index] as ZflCallStep }
                }
            }.distinctBy { it.first }
        }

        /** The lines of every block of [command]. */
        private fun linesOf(command: String): List<ZflActionStep> =
            flow.commands.firstOrNull { it.name == command }?.let { found -> found.occurrences.flatMap { it.steps }.ifEmpty { found.steps } }.orEmpty()

        /** FX-S9: one information per cycle of the policy graph that ran. */
        private fun loopNotes(): List<String> = flow.commands.filter { it.name in ranCommands }.map { cycleOf(it.name) }.filter { it.isNotEmpty() }.distinct()
            .map { ring -> ring.sortedWith(compareBy({ engine.lineOfCommand(it) ?: 0 }, { it })) }.map { ring ->
                "Information: ${ring.joinToString(" → ")} loops with no bound in the model; explored up to ${semantics.retryBound}"
            }

        fun explore(): ZflExploration {
            val notes = buildList<String> {
                if (inferred) add("No view: the members are the aggregates with a lifecycle that the commands change, ${names.joinToString().ifEmpty { "none" }}.")
                flow.view?.members?.filter { it.aggregate !in indexOf }?.forEach { add("${it.aggregate} has no lifecycle in the ZDLs: not tracked.") }
                add("A command with several possible target states moves every instance of a [] member to the same one.")
                dataExtension?.let { add(ZflRulesHash.note(flow, it)) }
            }.toMutableList()
            val starts = flow.starts.map { exploreStart(it) }
            val findings = if (ZflExplorationChecks.E6 in enabled) neverReached(starts, notes) else emptyList()
            return ZflExploration(flow.name, flow.view?.name, names, semantics.differences(), starts, notes + loopNotes(), findings)
        }

        // ---- the state

        /** An event to deliver to a consumer or, with no [event], an `async call` of [caller] at [line] to run. */
        private data class Pend(val event: String?, val consumer: Int, val caller: String? = null, val line: Int? = null)

        /**
         * The rest of a command, to go on in a later step: the next row of the run [owner], whose rows chain
         * (spec:dsl-kotlin/flow-explorer#fx-g9; the [member] it changes and the rows [used] already), or what follows a stale read
         * (spec:dsl-kotlin/flow-explorer#fx-s17; no [member]). It keeps the outcome and the operation [op] of its [Plan] that stopped.
         * [fork] is the operation, and the run it is of, up to where the outcomes that agree with this one are all still possible:
         * a condition not evaluated yet, or the end of the read. [silent] and [noops] are the runs that did nothing, [muted] the ones that only answered, [done] the ones
         * that already emitted their events (each command emits at the step of its own last row). [changes] are the ones a `noop` may
         * still undo, in order, and [held] the runs that finished and emit nothing until then (spec:dsl-kotlin/flow-explorer#fx-r16).
         * An instance of a `[]` member in [changes] is its place in the state the continuation is of ([settle]).
         */
        private inner class Cont(
            val member: Int?, val command: String, val consumer: SequenceConsumer?, val trigger: String?, val option: Int, val op: Int, val owner: Int,
            val fork: Pair<Int, Int>?, val line: Int?, val used: List<String>, val silent: Set<Int>, val muted: Set<Int>, val noops: Set<Int>, val done: Set<Int>,
            val reads: Map<Pair<Int, Int>, List<String>?>, val leaving: Boolean,
            /** The command whose `async call` runs this one, if one does. */
            val caller: String?,
            val changes: List<Change>,
            val held: Set<Int>,
        ) {
            private fun text(changes: String) = "$member:$command:${consumer?.id}:$trigger:$option:$op:$owner:$fork:$line:$used:${silent.sorted()}:${muted.sorted()}:${noops.sorted()}:${done.sorted()}:" +
                reads.entries.sortedWith(compareBy({ it.key.first }, { it.key.second })).joinToString(",") { "${it.key}=${it.value}" } + ":$leaving:$caller" + changes
            /** What tells two continuations apart, built once: a state key and the order of continuations use it for every successor. */
            val key: String = text(if (changes.isEmpty() && held.isEmpty()) "" else ":$changes:${held.sorted()}")
            /** The [key] whatever the places of the instances. */
            val shape: String by lazy { text(":" + changes.map { change -> "${change.run} ${change.member} ${change.moves.map { "${it.from}→${it.to}" }.sorted()}" } + ":${held.sorted()}") }
            /** Whether it follows instances of a `[]` member, which it may set back. */
            val follows: Boolean = changes.any { many[it.member] }
            /** What it did to each instance of [of], by place. */
            fun marks(of: Int): Map<Int, String> = changes.withIndex().filter { it.value.member == of }.flatMap { (at, change) -> change.moves.map { it.instance to "$at ${it.from}→${it.to}" } }
                .groupBy({ it.first }, { it.second }).mapValues { it.value.toString() }
            /** The same with each instance where [place] says it is now; it no longer follows the ones that are nowhere. */
            fun moved(place: (Int, Int) -> Int?) = Cont(
                member, command, consumer, trigger, option, op, owner, fork, line, used, silent, muted, noops, done, reads, leaving, caller,
                changes.map { change -> change.copy(moves = change.moves.mapNotNull { move -> place(change.member, move.instance)?.let { move.copy(instance = it) } }.sortedBy { it.instance }) }.filter { it.moves.isNotEmpty() },
                held,
            )
            override fun equals(other: Any?) = other is Cont && other.key == key
            override fun hashCode() = key.hashCode()
        }

        /**
         * timers: 0 idle, 1 armed, 2 spent (fired, or disarmed by an `unless` event), 3 cancelled by an `unless` event but still able
         * to fire (spec:dsl-kotlin/flow-explorer#fx-r16): a timer fires at most once. rules: the branch each `on rules(x)` keeps.
         * joins: per `and` join, how many events each group has and has not used, [FIRED] once it has fired for good.
         */
        private class St(
            val members: List<List<String>>,
            val pending: List<Pend>,
            val timers: List<Int>,
            val ends: List<String>,
            val counts: List<Pair<String, Int>>,
            val conts: List<Cont> = emptyList(),
            val rules: List<Pair<String, Boolean>> = emptyList(),
            val joins: List<List<Int>> = emptyList(),
        ) {
            private val hash = listOf(members, pending, timers, ends, counts, conts, rules, joins).hashCode()
            override fun hashCode() = hash
            override fun equals(other: Any?) = this === other || other is St && hash == other.hash && members == other.members && pending == other.pending && timers == other.timers &&
                ends == other.ends && counts == other.counts && conts == other.conts && rules == other.rules && joins == other.joins
        }

        /** A state in the making. Its lists are the ones of the state it starts from, in their order, until one changes. */
        private class Builder(
            var members: List<List<String>>, var pending: List<Pend>, var timers: List<Int>, var ends: List<String>, var counts: List<Pair<String, Int>>, var conts: List<Cont>,
            var rules: List<Pair<String, Boolean>>, var joins: List<List<Int>>,
        ) {
            constructor(s: St) : this(s.members, s.pending, s.timers, s.ends, s.counts, s.conts, s.rules, s.joins)

            fun copy() = Builder(members, pending, timers, ends, counts, conts, rules, joins)
            fun build() = St(members, pending, timers, ends, counts, conts, rules, joins)
        }

        private val pendingOrder = compareBy<Pend>({ it.line ?: lineOfConsumer(it) }, { it.event }, { it.consumer }, { it.caller })

        private fun Builder.send(added: List<Pend>) {
            if (added.isNotEmpty()) pending = (pending + added).sortedWith(pendingOrder)
        }

        private fun lineOfConsumer(p: Pend): Int = known[p.consumer]?.let { it.policy?.sourceRef?.line ?: engine.lineOfCommand(it.command) } ?: 0

        private fun render(state: List<String>, member: Tracked): String =
            if (member.member.many) state.sorted().joinToString(", ", "[", "]").takeIf { state.isNotEmpty() } ?: NONE
            else state.single()

        private val shown = HashMap<List<List<String>>, Map<String, String>>()

        private fun members(s: St): Map<String, String> = shown.getOrPut(s.members) { names.indices.associate { names[it] to render(s.members[it], tracked[it]) } }

        // ---- reading the flow

        private fun consumersOf(event: String): List<SequenceConsumer> = consumerCache.getOrPut(event) {
            runner.consumersOf(event).filterNot { it.policy?.fromTimerBlock == true }.also { list -> list.forEach { known[it.id] = it } }
        }

        private val noOutcome = Outcomes(listOf(SequenceRunOutcome(emptyList(), emptyList())), false, false)

        private fun outcomesOf(consumer: SequenceConsumer, trigger: String?, reasons: Reasons): Outcomes {
            val found = outcomes.getOrPut(consumer.id to trigger) {
                runner.depthTruncated = false
                runner.outcomesTruncated = false
                Outcomes(runner.runOutcomes(consumer, trigger), runner.depthTruncated, runner.outcomesTruncated)
            }
            if (found.depthCut) reasons.add("callDepth", "calls deeper than ${semantics.callDepth} not followed, in ${consumer.command}", engine.lineOfCommand(consumer.command))
            if (found.outcomesCut) reasons.add("outcomes", "the outcomes of ${consumer.command} were cut at ${semantics.stateCap}", engine.lineOfCommand(consumer.command))
            return if (found.list.isEmpty()) noOutcome else found
        }

        /** For each command, the commands it can lead to through its events and calls, as a closure (spec:dsl-kotlin/flow-explorer#fx-s9). */
        private fun cycleReach(): Map<String, Set<String>> {
            val direct: Map<String, Set<String>> = flow.commands.associate { command ->
                val consumers = runner.consumersOfCommand(command.name).ifEmpty { listOf(null) }
                command.name to consumers.flatMap { consumer ->
                    val trigger = consumer?.triggers?.firstOrNull()
                    (consumer?.let { runner.runOutcomes(it, trigger) } ?: runner.runOutcomes(command.name, null)).flatMap { outcome ->
                        outcome.events.flatMap { event -> runner.consumersOf(event).map { it.command } } + outcome.runs.drop(1).map { it.command } + outcome.runs.flatMap { run -> run.asyncCalls.map { it.action } }
                    }
                }.toSet()
            }
            return direct.keys.associateWith { start ->
                val seen = linkedSetOf<String>()
                val queue = ArrayDeque(direct[start].orEmpty())
                while (queue.isNotEmpty()) {
                    val next = queue.removeFirst()
                    if (seen.add(next)) queue += direct[next].orEmpty()
                }
                seen
            }
        }

        /** The commands that are in one cycle with [command], itself included; empty when it is in none. */
        private fun cycleOf(command: String): Set<String> = rings.getOrPut(command) {
            val reach = cycles[command].orEmpty()
            if (command !in reach) emptySet() else reach.filter { other -> command in cycles[other].orEmpty() }.toSet() + command
        }

        private val rings = mutableMapOf<String, Set<String>>()

        // ---- one start

        private class Reasons {
            val all = linkedMapOf<Triple<String, String, Int?>, ZflIncompleteReason>()
            fun add(kind: String, detail: String, line: Int?) {
                all.getOrPut(Triple(kind, detail, line)) { ZflIncompleteReason(kind, detail, line) }
            }
        }

        private fun staticReasons(reasons: Reasons) {
            semantics.unsupported().forEach { reasons.add("switch", "$it is not explored by this version", null) }
            if (flow.view == null && semantics.implicitView == ImplicitView.OFF) reasons.add("noView", "the flow has no view and implicitView is off", flow.sourceRef?.line)
            flow.timers.forEach { timer ->
                val aggregate = timer.at?.substringBefore('.')
                if (aggregate != null && aggregate !in indexOf) reasons.add("timerAt", "timer at $aggregate: $aggregate has no lifecycle", timer.sourceRef.line)
            }
        }

        private fun exploreStart(start: ZflStart): ZflStartExploration {
            timerDefs = blockTimers + legacyTimersOf(start)
            effects.clear()
            val reasons = Reasons()
            staticReasons(reasons)
            val startState = initial(start, reasons)
            val states = mutableListOf<St>()
            val ids = hashMapOf<St, Int>()
            val expanded = mutableListOf<Boolean>()
            val steps = mutableListOf<ZflExploredStep>()
            val seenSteps = hashSetOf<Triple<Int, Int, Signature>>()
            val reachedBy = hashMapOf<String, Int>()
            var cut = false

            fun idOf(i: Int) = "s$i"
            val blocked = mutableListOf<ZflBlockedDelivery>()
            states += startState
            ids[startState] = 0
            expanded += false
            var next = 0
            while (next < states.size && !cut) {
                val from = next++
                val s = states[from]
                for (action in actions(s)) {
                    lastBlocked = null
                    val made = successors(s, action, reasons)
                    lastBlocked?.let { (command, ring) ->
                        blocked += ZflBlockedDelivery(idOf(from), command, ring.sortedWith(compareBy({ engine.lineOfCommand(it) ?: 0 }, { it })), ring.mapNotNull { engine.lineOfCommand(it) }.minOrNull())
                    }
                    for (successor in made) {
                        val known = ids[successor.state]
                        if (known == null && states.size >= semantics.stateCap) {
                            cut = true
                            break
                        }
                        val to = known ?: states.size
                        if (known == null) {
                            ids[successor.state] = to
                            states += successor.state
                            expanded += false
                            reachedBy[idOf(to)] = steps.size
                        }
                        // a step already recorded between the same two states is not recorded again
                        if (!seenSteps.add(Triple(from, to, successor.signature)) && known != null) continue
                        steps += successor.step.copy(from = idOf(from), to = idOf(to))
                    }
                    if (cut) break
                }
                // a state is expanded once every successor of it was generated
                if (!cut) expanded[from] = true
            }
            if (cut) reasons.add("stateCap", "stopped at ${semantics.stateCap} states", null)

            val startStep = ZflExploredStep(
                "s0", "s0", ZflStepKind.START, null, start.name, start.sourceRef.line, listOf(start.name), emptyList(), emptyMap(),
                listOf("event:${start.name}").filter { it in graphNodes }, graphEdges["event:${start.name}" to "event:${start.name}"].orEmpty(),
            )
            val incomplete = reasons.all.values.toList()
            val plain = states.mapIndexed { i, s ->
                ZflExploredState(
                    idOf(i), members(s), s.pending.mapNotNull { pend -> pend.event?.let { known.getValue(pend.consumer).let { consumer -> ZflPendingDelivery(it, consumer.command, consumer.policy?.sourceRef?.line) } } },
                    s.timers.withIndex().filter { it.value == 1 }.map { timerDefs[it.index].describe }, s.ends, atRest(s), expanded[i],
                    names.indices.associate { names[it] to s.members[it] },
                    continuations = s.conts.map { describe(it, s) },
                    cancelledTimers = s.timers.withIndex().filter { it.value == 3 }.map { timerDefs[it.index].describe },
                    asyncCalls = s.pending.filter { it.event == null }.map { known.getValue(it.consumer).command },
                    pendingAsyncCalls = s.pending.filter { it.event == null }.map { ZflPendingAsyncCall(known.getValue(it.consumer).command, it.caller, it.line) },
                    halfJoins = joins.indices.mapNotNull { halfJoin(joins[it], s.joins[it]) },
                    spentTimers = s.timers.withIndex().filter { it.value == 2 }.map { timerDefs[it.index].describe },
                    retries = s.counts.filter { it.second > 0 }.toMap(),
                    chosen = s.conts.map { chosen(it, s) },
                    rules = s.rules.associate { it.first to if (it.second) "holds" else "does not hold" },
                    joinCounts = joins.indices.mapNotNull { joinCount(joins[it], s.joins[it]) },
                )
            }
            states.map { it.members }.distinct().forEach { members -> names.indices.forEach { i -> members[i].forEach { reachedStates += names[i] to it } } }
            states.forEach { s -> s.ends.forEach { reachedEnds += it } }
            val draft = ZflStartExploration(
                start.name, start.sourceRef.line, ZflExplorationResult.INCOMPLETE, incomplete, plain, steps, cut, emptyList(),
                checksRun, startStep, reachedBy, blocked,
                memberInfo = tracked.map { ZflMemberInfo(it.member.aggregate, it.member.many, it.machine.states) },
            )
            // one finding per check, line and subject, with the shortest trace: the lowest state, as ids follow the breadth-first order
            val all = checks.flatMap { it.check(draft) }
            val raw = all.sortedBy { (it.step?.from ?: it.state).drop(1).toIntOrNull() ?: Int.MAX_VALUE }
                .distinctBy { Triple(it.check, it.line, it.subject) }.sortedWith(compareBy({ it.check }, { it.line ?: 0 }, { it.subject.orEmpty() }))
            val onRules = onlyOnRules(all, draft)
            val findings = raw.map { found ->
                // a step finding shows the violating step: the shortest way to where it starts, then that step
                val trace = found.step?.let { draft.traceTo(it.from) + ZflTraceStep(it.to, it) } ?: draft.traceTo(found.state)
                val onRule = onRules[Triple(found.check, found.line, found.subject)]
                ZflExplorationFinding(
                    found.check, found.message + onRule.orEmpty(), found.line, trace, found.subject,
                    story = ZflFindingStories.tell(found.check, found.message, found.story, trace, onRule != null),
                )
            }
            val result = when {
                incomplete.isNotEmpty() -> ZflExplorationResult.INCOMPLETE
                !checksRun -> ZflExplorationResult.EXPLORED
                findings.isEmpty() -> ZflExplorationResult.OK
                else -> ZflExplorationResult.VIOLATIONS
            }
            // the verdict is a property of a state at rest: a finding anchored on any other state is not a bad state at rest
            // (before the findings are reduced to one per anchor, so a state at rest keeps its verdict when another trace shows the same finding)
            val bad = all.filter { it.atRest }.map { it.state }.toSet()
            val judged = if (!checksRun) plain else plain.map { if (it.atRest) it.copy(verdict = if (it.id in bad) "bad" else "good") else it }
            return draft.copy(result = result, findings = findings, states = judged)
        }

        private fun chosen(cont: Cont, s: St): ZflChosenOutcome {
            val plan = cont.consumer?.let { outcomes[it.id to cont.trigger]?.plans?.getOrNull(cont.option) }
            val option = plan?.option
            val text = plan?.text.orEmpty()
            return ZflChosenOutcome(
                cont.command, cont.option, text, cont.trigger, cont.line, cont.caller, cont.op, cont.used.map { it.substringAfterLast('.').toIntOrNull() ?: 0 },
                option?.let { o -> cont.silent.sorted().map { o.runs[it].command } }.orEmpty(),
                cont.changes.groupBy { it.member }.entries.sortedBy { it.key }.associate { (member, changes) -> names[member] to render(CommandSteps.present(engine.setBack(s.members[member], changes)), tracked[member]) }
                    .filter { (name, state) -> state != render(s.members[indexOf.getValue(name)], tracked[indexOf.getValue(name)]) },
                cont.reads.entries.sortedWith(compareBy({ it.key.first }, { it.key.second })).map { (key, states) ->
                    ZflStaleRead(option?.runs?.get(key.first)?.command ?: cont.command, names[key.second], states?.let { render(it, tracked[key.second]) })
                },
                option?.let { o -> cont.held.sorted().map { o.runs[it].command } }.orEmpty(),
                option?.let { o -> cont.changes.map { change -> "${o.runs[change.run].command}: ${names[change.member]} ${change.moves.joinToString(", ") { move -> "${move.from ?: NONE}→${move.to}" + if (s.members[change.member].size > 1) " #${move.instance + 1}" else "" }}" } }.orEmpty(),
            )
        }

        private fun joinCount(join: SequenceConsumer, counts: List<Int>): ZflJoinCount? =
            if (counts != FIRED && counts.all { it == 0 }) null else ZflJoinCount(join.command, join.policy?.sourceRef?.line, if (counts == FIRED) emptyList() else counts, counts == FIRED)

        private fun describe(cont: Cont, s: St): String =
            if (cont.member != null) "${cont.command} on ${names[cont.member]} (${render(s.members[cont.member], tracked[cont.member])})"
            else "${cont.command} after reading " + readsOf(cont.reads).entries.joinToString(", ") { "${it.key} ${it.value}" }

        private fun readsOf(reads: Map<Pair<Int, Int>, List<String>?>): Map<String, String> =
            reads.entries.mapNotNull { (key, states) -> states?.let { names[key.second] to render(it, tracked[key.second]) } }.toMap()

        /**
         * What the message of a finding adds when every trace to it takes some assumed branch of an `on rules(x)`
         * (spec:dsl-kotlin/flow-explorer#fx-r15): one found whatever branch the rules take does not depend on them.
         */
        private fun onlyOnRules(all: List<ZflCheckFinding>, start: ZflStartExploration): Map<Triple<String, Int?, String?>, String> {
            if (start.steps.none { step -> step.assumed.any(::isRuleNote) }) return emptyMap()
            return all.groupBy { Triple(it.check, it.line, it.subject) }.mapNotNull { (key, found) ->
                val choices = found.map { finding ->
                    val steps = finding.step?.let { start.traceTo(it.from).map { t -> t.step } + it } ?: start.traceTo(finding.state).map { it.step }
                    steps.flatMap { it.assumed }.filter(::isRuleNote).toSet()
                }.distinct()
                if (coversEveryBranch(choices)) null else key to "; only on assumed rule branches: ${choices.minBy { it.size }.joinToString(", ")}"
            }.toMap()
        }

        /** Whether some of [choices] holds whatever branch each rule takes: split on a rule until one asks for nothing more. */
        private fun coversEveryBranch(choices: List<Set<String>>): Boolean {
            if (choices.any { it.isEmpty() }) return true
            val rule = choices.firstOrNull()?.first()?.let(::ruleOf) ?: return false
            return listOf(true, false).map { engine.ruleNote(rule, it) }.all { branch ->
                coversEveryBranch(choices.filter { choice -> choice.none { it != branch && ruleOf(it) == rule } }.map { it - branch }.distinct())
            }
        }

        private fun ruleOf(note: String) = note.removeSuffix(" does not hold").removeSuffix(" holds").removePrefix("rules(").removeSuffix(")")

        private fun isRuleNote(assumption: String) = assumption.startsWith("rules(")

        private val checksRun: Boolean get() = checks.isNotEmpty()

        private fun atRest(s: St) = s.pending.isEmpty() && s.conts.isEmpty() && s.timers.none { it == 1 }

        private fun initial(start: ZflStart, reasons: Reasons): St {
            val members = tracked.map { member ->
                val initial = member.machine.initial
                val name = member.member.aggregate
                when {
                    semantics.initialMembers != InitialMembers.ALL_NONE && name !in lifecycles.created && initial != null -> listOf(initial)
                    member.member.many -> emptyList()
                    else -> listOf(NONE)
                }
            }
            val builder = Builder(St(members, emptyList(), timerDefs.map { 0 }, emptyList(), emptyList(), joins = joins.map { join -> join.policy!!.joinGroups.map { 0 } }))
            armAt(builder)
            emit(builder, listOf(start.name), timerDefs.map { 0 })
            return builder.build()
        }

        // ---- `and` joins

        /** [counts] with one more [event] for [join] (spec:dsl-kotlin/flow-explorer#fx-s10): in order, only the first group that waits takes it. */
        private fun joined(join: SequenceConsumer, counts: List<Int>, event: String): List<Int> {
            if (counts == FIRED) return counts
            val once = semantics.joinFires == JoinFires.ONCE_PER_INSTANCE
            return join.policy!!.joinGroups.mapIndexed { group, events ->
                val takes = event in events && (!semantics.joinOrdered || group == 0 || counts[group - 1] > counts[group])
                if (!takes) counts[group] else if (once) 1 else counts[group] + 1
            }
        }

        private fun halfJoin(join: SequenceConsumer, counts: List<Int>): ZflHalfJoin? {
            if (counts == FIRED || counts.all { it == 0 }) return null
            val (seen, waits) = join.policy!!.joinGroups.indices.partition { counts[it] > 0 }
            fun texts(groups: List<Int>) = groups.map { join.policy.joinGroups[it].joinToString(" or ") }
            return ZflHalfJoin(join.command, join.policy.sourceRef.line, texts(seen), texts(waits))
        }

        /** The step that gives an event to a join that does not run its command with it. */
        private fun waitForJoin(s: St, base: Builder, join: SequenceConsumer, event: String, counts: List<Int>): Successor {
            val state = base.build()
            val waits = join.policy!!.joinGroups.filterIndexed { group, _ -> counts != FIRED && counts[group] == 0 }.joinToString(" and ") { it.joinToString(" or ") }
            val step = step(
                ZflStepKind.DELIVERY, null, null, event, join.policy.sourceRef.line, emptyList(), Branch(s.members, emptyList()), s.members, state.members, Crossed(), join.policy,
                emptyList(), null, null,
            ).copy(command = join.command, join = if (counts == FIRED) "already fired" else "waits for $waits")
            return Successor(state, step, step.signature())
        }

        // ---- steps

        private sealed interface Action {
            data class Deliver(val delivery: Pend) : Action
            data class Fire(val timer: Int) : Action
            data class Continue(val cont: Cont) : Action
        }

        private fun actions(s: St): List<Action> =
            s.pending.distinct().map { Action.Deliver(it) } + s.conts.distinct().map { Action.Continue(it) } + s.timers.withIndex().filter { it.value == 1 || it.value == 3 }.map { Action.Fire(it.index) }

        /** [choice] is the outcome the step took, which it tells when there was another ([telling]). */
        private class Successor(val state: St, val step: ZflExploredStep, val signature: Signature, val choice: ZflStepChoice? = null)

        /** The [successors] of one action with the outcome of each, when they differ in it. Steps that are one in the graph count once. */
        private fun telling(successors: List<Successor>): List<Successor> {
            fun differ(some: List<Successor>) = some.any { it.choice != some.first().choice }
            if (!differ(successors) || !differ(successors.distinctBy { it.state to it.signature })) return successors
            return successors.map { Successor(it.state, it.step.copy(chosen = it.choice), it.signature, it.choice) }
        }

        /**
         * What one outcome of an action does, the same in every state with the same members and rules whatever else is pending there
         * ([EffectKey]): most of the work of a step, done once and then [put] on each of those states. [events] are the ones it
         * emits and [ran] the runs whose `async call`s it sends.
         */
        private class Effect(
            val members: List<List<String>>, /** The [members] as the step left them, each instance in its place. */ val places: List<List<String>>,
            val rules: List<Pair<String, Boolean>>, val cont: Cont?, val events: List<String>, val ran: List<SequenceRun>,
            val step: ZflExploredStep, val signature: Signature, val choice: ZflStepChoice?,
        )

        /** [late] and [leaving] are what an effect needs to know of the timers and the retry counters. */
        private data class EffectKey(val members: List<List<String>>, val rules: List<Pair<String, Boolean>>, val action: Action, val late: Boolean, val leaving: Boolean)

        /** The effects of one start, as its timers are its own. */
        private val effects = HashMap<EffectKey, List<Effect>>()

        /** The successor [effect] makes of the state that [base] is left with once the action is taken from it. */
        private fun put(effect: Effect, base: Builder): Successor {
            val builder = base.copy()
            val conts = if (effect.cont == null) builder.conts else builder.conts + effect.cont
            if (conts.none { it.follows }) {
                builder.members = effect.members
                if (effect.cont != null) builder.conts = conts.sortedBy { it.key }
            } else settle(effect.places, conts).let { (members, settled) ->
                builder.members = members
                builder.conts = settled
            }
            builder.rules = effect.rules
            armAt(builder)
            emit(builder, effect.events, base.timers)
            effect.ran.forEach { send(builder, it) }
            return Successor(builder.build(), effect.step, effect.signature, effect.choice)
        }

        /** Set by [successors] when the retry bound blocks a delivery that no outcome lets leave its cycle: an endless loop of the policies. */
        private var lastBlocked: Pair<String, Set<String>>? = null

        private fun successors(s: St, action: Action, reasons: Reasons): List<Successor> {
            if (action is Action.Continue) return continuation(s, action.cont, reasons)
            val base = Builder(s)
            val consumer: SequenceConsumer?
            val trigger: String?
            val kind: ZflStepKind
            val line: Int?
            val timerLabel: String?
            var late = false
            var caller: String? = null
            when (action) {
                is Action.Deliver -> {
                    consumer = known.getValue(action.delivery.consumer)
                    trigger = action.delivery.event
                    kind = if (trigger != null) ZflStepKind.DELIVERY else ZflStepKind.ASYNC_CALL
                    line = action.delivery.line ?: consumer.policy?.sourceRef?.line ?: engine.lineOfCommand(consumer.command)
                    timerLabel = null
                    caller = action.delivery.caller
                    base.pending -= action.delivery
                    val join = if (trigger != null) joins.indexOfFirst { it.id == consumer.id } else -1
                    if (join >= 0) {
                        val counts = joined(consumer, base.joins[join], trigger!!)
                        val fires = counts != FIRED && counts.all { it > 0 }
                        val left = if (!fires) counts else if (semantics.joinFires == JoinFires.ONCE_PER_INSTANCE) FIRED else counts.map { it - 1 }
                        base.joins = base.joins.toMutableList().also { it[join] = left }
                        if (!fires) return listOf(waitForJoin(s, base, consumer, trigger, counts))
                    }
                }
                is Action.Fire -> {
                    val timer = timerDefs[action.timer]
                    consumer = timer.consumer
                    trigger = timer.after
                    kind = ZflStepKind.TIMER
                    line = timer.line
                    timerLabel = timer.label
                    late = base.timers[action.timer] == 3
                    base.timers = base.timers.toMutableList().also { it[action.timer] = 2 }
                    if (action.timer < blockTimers.size) firedTimers += action.timer
                }
                is Action.Continue -> error("handled above")
            }
            val command = consumer?.command
            val all = if (consumer != null) outcomesOf(consumer, trigger, reasons)
            else Outcomes(listOf(SequenceRunOutcome(emptyList(), listOfNotNull(timerDefs[(action as Action.Fire).timer].startEvent))), false, false)
            val options: List<IndexedValue<SequenceRunOutcome>> = all.list.withIndex().toList()

            // a command in a cycle runs `retryBound` times; past it only outcomes that leave the cycle run (spec:dsl-kotlin/flow-explorer#fx-s9)
            val ring = command?.let { cycleOf(it) }.orEmpty()
            val runs = command?.takeIf { ring.isNotEmpty() }?.let { name -> base.counts.firstOrNull { it.first == name }?.second ?: 0 }
            val leaving = runs != null && runs >= semantics.retryBound
            if (leaving) base.counts = base.counts.filter { it.first !in ring }
            else if (runs != null) base.counts = (base.counts.filter { it.first != command } + (command to runs + 1)).sortedBy { it.first }
            val made = effects.getOrPut(EffectKey(s.members, s.rules, action, late, leaving)) {
                val initial = Branch(s.members, if (late) listOf("unlessRace: the timer fires after an unless event cancelled it") else emptyList(), rules = s.rules.toMap())
                val branches = engine.asDeclared(options.flatMap { (optionIndex, _) -> engine.run(initial, all.plans[optionIndex], line, 0).map { optionIndex to it } })
                branches.filter { (optionIndex, _) -> !leaving || leaves(all.list[optionIndex], ring) }.map { (optionIndex, branch) ->
                    reached(all.plans[optionIndex], branch)
                    effect(s, branch, all.plans, optionIndex, consumer, trigger, kind, command, timerLabel, line, emptySet(), 0, leaving, caller)
                }
            }
            if (leaving && made.isEmpty()) blocked(consumer!!.command, ring, reasons)
            return telling(made.map { put(it, base) })
        }

        private fun blocked(command: String, ring: Set<String>, reasons: Reasons) {
            reasons.add("retryBound", "no outcome of $command leaves its cycle after ${semantics.retryBound} runs", engine.lineOfCommand(command))
            lastBlocked = command to ring
        }

        /**
         * What a [branch] of an outcome does: the events of the runs that finished at this step (all of them unless a run
         * stopped for its next row), and a continuation for the run that stopped. A command emits at the step of its own last row.
         */
        private fun effect(
            from: St, branch: Branch, plans: List<Plan>, optionIndex: Int, consumer: SequenceConsumer?, trigger: String?,
            kind: ZflStepKind, command: String?, timerLabel: String?, line: Int?, done: Set<Int>, firstOp: Int, leaving: Boolean, caller: String?,
        ): Effect {
            val plan = plans[optionIndex]
            val option = plan.option
            val members = tidy(branch.members)
            val rules = if (semantics.ruleChoice == RuleChoice.PER_TRACE) (from.rules.toMap() + branch.rules).toList().sortedBy { it.first } else from.rules
            val pause = branch.pause
            val fork = pause?.let { if (it.member == null) it.op + 1 to it.owner else plan.forkAfter(it.op) }
            // the first of the outcomes that agree so far stands for all of them
            val shared = if (fork == null) optionIndex else plan.prefix(fork).let { prefix -> plans.indexOfFirst { it.prefix(fork) == prefix } }
            val undoing = if (pause == null) emptySet() else mayUndo(plans, shared, consumer, trigger, pause, fork)
            fun undoable(run: Int) = undoing.any { engine.isOwn(run, it, option) }
            // what a `noop` may still undo has not happened yet: its events wait for the end of the command (after a stale read they do not)
            val (held, finishing) = finishing(plan, branch).filter { it !in done }.partition { pause?.member != null && undoable(it) }
            // the response of a command that an async call runs goes nowhere (spec:dsl-kotlin/flow-explorer#fx-b3)
            val events = if (option.runs.isEmpty()) option.events else eventsOf(option, finishing, answers = caller == null)
            val cont = pause?.let {
                Cont(
                    pause.member, option.runs[pause.owner].command, consumer, trigger, shared, pause.op, pause.owner, fork, line, pause.used, branch.silent, branch.muted, branch.noops,
                    done + finishing, branch.reads, leaving, caller, (branch.before + branch.changes).filter { undoable(it.run) }, held.toSet(),
                )
            }
            consumer?.let { ranConsumers += it.id }
            val unconsumed = finishing.flatMap { unconsumedEvents(option.runs[it].command, option.runs[it].events, engine.lineOfRun(it, option, line)) }
            val found = branch.found + calleeFindings(option, branch) + unconsumed
            val resumed = if (firstOp > 0) listOf(plan.ops[firstOp - 1].run) else emptyList()
            val started = plan.ops.subList(firstOp, pause?.let { maxOf(firstOp, it.op + 1) } ?: plan.ops.size).filterIsInstance<OutcomeOp.Enter>().map { it.run }
            val ran = (resumed + started).distinct().filter { !engine.skipped(it, option, branch) }
            val crossed = Crossed(
                ran.map { option.runs[it].command }, ran.filter { it in started }.mapNotNull { run -> option.callers.getOrNull(run)?.let { option.runs[it].command to option.runs[run].command } },
                // the responses of the command itself are events it emits, or go nowhere when an async call runs it
                finishing.map { index -> option.runs[index].let { if (option.callers.getOrNull(index) != null) it else it.copy(events = if (caller == null) it.events + it.responses else it.events, responses = emptyList()) } },
                events,
            )
            val step = step(
                kind, command, timerLabel, if (kind == ZflStepKind.CONTINUATION) null else trigger, line, events, branch, from.members, members, crossed, consumer?.policy?.takeIf { caller == null }, found,
                if (0 in branch.noops) option.runs[0].noop else null, caller,
            )
            return Effect(members, branch.members, rules, cont, events, finishing.map { option.runs[it] }.filter { it.noop == null }, step, step.signature(), command?.let { ZflStepChoice(it, shared, plans[shared].text) })
        }

        /**
         * The [places] of the instances after a step, sorted, and the [conts] with where each one they follow is now. Instances with the
         * same state are in the order of what the continuations did to them, so two states where the same ones may be undone are one state,
         * and an instance that nobody follows is told from another by its state only (spec:dsl-kotlin/flow-explorer#fx-s13).
         */
        private fun settle(places: List<List<String>>, conts: List<Cont>): Pair<List<List<String>>, List<Cont>> {
            val alive = if (places.none { GONE in it }) conts else conts.map { cont -> if (cont.follows) cont.moved { member, at -> at.takeIf { places[member][it] != GONE } } else cont }
            val settled = orders(alive).map { order ->
                val sorted = places.indices.map { member ->
                    if (!many[member]) return@map listOf(0)
                    val marks = order.map { if (it.follows) it.marks(member) else emptyMap() }
                    val text = places[member].indices.map { at -> marks.map { it[at].orEmpty() }.toString() }
                    places[member].indices.filter { places[member][it] != GONE }.sortedWith(compareBy({ places[member][it] }, { text[it] }))
                }
                order.map { cont -> if (cont.follows) cont.moved { member, at -> sorted[member].indexOf(at) } else cont }
            }.minBy { order -> order.joinToString("|") { it.key } }
            return tidy(places) to settled.sortedBy { it.key }
        }

        /** The [conts] in an order that does not depend on the places of the instances: every one, when several differ only in them. */
        private fun orders(conts: List<Cont>): List<List<Cont>> = conts.groupBy { it.shape }.entries.sortedBy { it.key }.fold(listOf(emptyList())) { orders, (_, same) ->
            val ways = if (same.size == 1 || !same.first().follows || same.size > MAX_ALIKE) listOf(same) else permutations(same)
            orders.flatMap { order -> ways.map { order + it } }
        }

        private fun <T> permutations(items: List<T>): List<List<T>> =
            if (items.size < 2) listOf(items) else items.indices.flatMap { at -> permutations(items.filterIndexed { index, _ -> index != at }).map { listOf(items[at]) + it } }

        /** The states of each member, those of a `[]` member sorted. */
        private fun tidy(places: List<List<String>>): List<List<String>> = places.mapIndexed { member, states -> if (many[member]) CommandSteps.present(states).sorted() else states }

        private val undoings = HashMap<List<Any?>, Set<Int>>()

        /** The runs that go on after a [Pause] and may still end in a `noop`. */
        private fun mayUndo(plans: List<Plan>, shared: Int, consumer: SequenceConsumer?, trigger: String?, pause: Pause, fork: Pair<Int, Int>?): Set<Int> =
            undoings.getOrPut(listOf(consumer?.id, trigger, shared, pause.op, fork)) {
                val possible = if (fork == null) listOf(plans[shared]) else plans[shared].prefix(fork).let { prefix -> plans.filter { it.prefix(fork) == prefix } }
                possible.flatMap { plan ->
                    plan.ops.drop(pause.op + 1).filter { op ->
                        (op.run == pause.owner || isUnder(pause.owner, op.run, plan.option)) && ((op as? OutcomeOp.Mark)?.mark as? SequenceDecision)?.let { it.holds && it.noop != null } == true
                    }.map { it.run }
                }.toSet()
            }

        /**
         * The runs of an outcome that are finished with at this step: the ones that did their work ([keptRuns]), and, when the step stopped, only those that had started and are not the run that stopped nor its callers.
         */
        private fun finishing(plan: Plan, branch: Branch): List<Int> {
            val kept = keptRuns(plan.option, branch)
            val pause = branch.pause ?: return kept
            val started = plan.ops.take(pause.op + 1).count { it is OutcomeOp.Enter }
            return kept.filter { it < started && it != pause.owner && !isUnder(pause.owner, it, plan.option) }
        }

        /** The events of [indexes] of an outcome, and the responses of the command itself. */
        private fun eventsOf(option: SequenceRunOutcome, indexes: List<Int>, answers: Boolean): List<String> =
            indexes.flatMap { index -> option.runs[index].events + if (answers && option.callers.getOrNull(index) == null) option.runs[index].responses else emptyList() }.distinct()

        /**
         * The rest of a command in a step of its own: after a row, the next one ([nextRow], spec:dsl-kotlin/flow-explorer#fx-g9), and
         * then the runs after it in the outcome; after a stale read (spec:dsl-kotlin/flow-explorer#fx-s17), the lines after it, whose
         * conditions see the member as it was read.
         */
        private fun continuation(s: St, cont: Cont, reasons: Reasons): List<Successor> {
            val base = Builder(s)
            base.conts -= cont
            val consumer = cont.consumer ?: return emptyList()
            val plans = outcomesOf(consumer, cont.trigger, reasons).plans
            val ring = if (cont.leaving) cycleOf(consumer.command) else emptySet()
            val open = if (cont.fork == null) listOf(cont.option) else plans[cont.option].prefix(cont.fork).let { prefix ->
                plans.indices.filter { plans[it].prefix(cont.fork) == prefix && (ring.isEmpty() || leaves(plans[it].option, ring)) }
            }
            val started = plans[cont.option].ops.take(cont.op + 1).filterIsInstance<OutcomeOp.Enter>().map { it.run }.toSet()
            val initial = Branch(
                s.members, emptyList(), cont.silent, muted = cont.muted, noops = cont.noops, rules = s.rules.toMap(), reads = cont.reads, entered = started, before = cont.changes, held = cont.held,
            )
            fun go(unanswered: Boolean) = engine.asDeclared(open.flatMap { index ->
                val plan = plans[index]
                val branches = if (cont.member == null) listOf(initial) else engine.nextRow(initial, plan.option, cont.op, cont.owner, cont.member, cont.used, cont.line)
                branches.map { if (unanswered) it.copy(unanswered = it.silent - cont.silent) else it }.flatMap { engine.run(it, plan, cont.line, cont.op + 1) }.map { index to it }
            }).map { (index, branch) ->
                reached(plans[index], branch)
                effect(
                    s, branch, plans, index, consumer, cont.trigger, ZflStepKind.CONTINUATION, cont.command, null, cont.line, cont.done, cont.op + 1,
                    cont.leaving, cont.caller,
                )
            }
            // a caller that moved its member for the answer it expected, when a later row of the command called does nothing, emits nothing
            val made = effects.getOrPut(EffectKey(s.members, s.rules, Action.Continue(cont), false, cont.leaving)) {
                go(unanswered = false).ifEmpty { if (cont.leaving) emptyList() else go(unanswered = true) }
            }
            if (cont.leaving && made.isEmpty()) blocked(consumer.command, ring, reasons)
            return telling(made.map { put(it, base) })
        }

        /** An outcome leaves the cycle when nothing it emits or calls leads back into [ring]. */
        private fun leaves(option: SequenceRunOutcome, ring: Set<String>): Boolean =
            option.events.none { event -> runner.consumersOf(event).any { it.command in ring } } && option.runs.drop(1).none { it.command in ring } &&
                option.runs.none { run -> run.asyncCalls.any { it.action in ring } }

        /** What tells two steps between the same states apart. */
        private class Signature(private val parts: List<Any?>) {
            private val hash = parts.hashCode()
            override fun hashCode() = hash
            override fun equals(other: Any?) = this === other || other is Signature && hash == other.hash && parts == other.parts
        }

        private fun ZflExploredStep.signature() = Signature(listOf(kind, command, timer, trigger, emits, assumed, outcomes, diff, flowNodes, noop, reads, join))

        /**
         * The runs of a step that did their work and emit: not silent, not [skipped], and not undone by a `noop` that called them.
         * A silent run does not stop its callers (spec:dsl-kotlin/flow-explorer#fx-r15), unless it is [Branch.unanswered].
         */
        private fun keptRuns(option: SequenceRunOutcome, branch: Branch): List<Int> = option.runs.indices.filter { index ->
            index !in branch.silent && index !in branch.muted && branch.unanswered.none { isUnder(it, index, option) } && !engine.skipped(index, option, branch) &&
                branch.noops.none { isUnder(index, it, option) && !engine.isForeign(index, it, option) }
        }

        private fun step(
            kind: ZflStepKind, command: String?, timer: String?, trigger: String?, line: Int?, emits: List<String>, branch: Branch,
            from: List<List<String>>, to: List<List<String>>, crossed: Crossed, policy: ZflPolicy?, found: List<ZflStepFinding>, noop: SequenceNoop?, caller: String?,
        ): ZflExploredStep {
            val diff = names.indices.filter { from[it] != to[it] }
                .associate { names[it] to render(from[it], tracked[it]) + "→" + render(to[it], tracked[it]) }
            val (nodes, edges) = flowIds(command, trigger, crossed, policy, caller)
            val (outcomes, assumptions) = branch.assumed.distinct().partition { it.startsWith(OUTCOME_NOTE) }
            return ZflExploredStep(
                "", "", kind, command, trigger, line, emits, assumptions, diff, nodes, edges, timer, found.distinct(), outcomes.map { it.removePrefix(OUTCOME_NOTE) },
                noop?.let { ZflStepNoop(it.reason, it.condition, it.line) }, readsOf(branch.reads),
            )
        }

        // ---- lifecycle effects

        /** Notes what a [branch] that is explored reached, for the checks of what never happens. */
        private fun reached(plan: Plan, branch: Branch) {
            val option = plan.option
            val started = plan.ops.take((branch.pause?.op ?: (plan.ops.size - 1)) + 1).count { it is OutcomeOp.Enter }
            option.runs.forEachIndexed { index, run -> if (index < started && !engine.skipped(index, option, branch) && index !in branch.silent) markRan(index, run, option) }
            branch.noops.forEach { index -> option.runs[index].noop?.let { reachedNoops += option.runs[index].command to it } }
            // a row that a `noop` or a caller that did nothing took back was not taken
            branch.rows.filter { (run, _) -> run !in branch.silent && !engine.skipped(run, option, branch) && branch.noops.none { isUnder(run, it, option) && !engine.isForeign(run, it, option) } }
                .forEach { (_, row) -> usedRows += row }
            plan.ops.take((branch.pause?.op ?: (plan.ops.size - 1)) + 1).forEach { op ->
                val decision = (op as? OutcomeOp.Mark)?.mark as? SequenceDecision ?: return@forEach
                if (decision.holds && decision.noop == null && decision.run !in branch.silent && !engine.skipped(decision.run, option, branch)) reachedConditions += option.runs[decision.run].command to decision.line
            }
        }

        private fun markRan(index: Int, run: SequenceRun, option: SequenceRunOutcome) {
            ranCommands += run.command
            val caller = option.callers.getOrNull(index) ?: return
            val reply = run.events + run.responses
            engine.callSteps(option.runs[caller].command).filter { it.action == run.command }.forEach { call ->
                call.handlers.filter { it.endOutcome in reply }.forEach { handler -> reachedOn += "${option.runs[caller].command}|${call.action}|${handler.endOutcome}" }
            }
        }

        /** E7: an on of a call handles a response the callee does not declare. */
        private fun calleeFindings(option: SequenceRunOutcome, branch: Branch): List<ZflStepFinding> = option.runs.indices.flatMap { index ->
            val caller = option.callers.getOrNull(index) ?: return@flatMap emptyList()
            if (engine.skipped(index, option, branch) || index in branch.silent) return@flatMap emptyList()
            val callee = flow.commands.firstOrNull { it.name == option.runs[index].command } ?: return@flatMap emptyList()
            val declared = callee.responses.toSet() + callee.emits.map { it.eventName } + callee.occurrences.flatMap { o -> o.responses.map { it.name } + o.emissions.map { it.eventName } }
            engine.callSteps(option.runs[caller].command).filter { it.action == callee.name }.flatMap { call ->
                call.handlers.filter { it.endOutcome !in declared }.map {
                    ZflStepFinding(ZflExplorationChecks.E7, "${option.runs[caller].command} handles ${it.endOutcome}, which ${callee.name} does not declare", it.line ?: engine.lineOfCommand(option.runs[caller].command), "on:${it.endOutcome}",
                        ZflStoryParts("${option.runs[caller].command} waits for ${it.endOutcome} from ${callee.name}, which never answers it", "an on of a response ${callee.name} declares: ${declared.sorted().joinToString(", ")}"))
                }
            }
        }

        private fun unconsumedEvents(command: String, events: List<String>, line: Int?): List<ZflStepFinding> = events.filter { event ->
            event !in endEvents && runner.consumersOf(event).isEmpty() && timerDefs.none { event in it.unless }
        }.map { event -> ZflStepFinding(ZflExplorationChecks.E7, "$event is emitted and nothing consumes it", emitLine(command, event) ?: line, "emit:$event", ZflStoryParts("$event is emitted by $command and nobody listens", "a `when $event`, or $event as an end")) }

        /** The line of the `emits` of [event] in [command], including the ones of an `on`. */
        private fun emitLine(command: String, event: String): Int? {
            fun scan(steps: List<ZflActionStep>): Int? {
                steps.filterIsInstance<ZflSignalStep>().firstOrNull { it.emits && it.endOutcome == event && it.line != null }?.let { return it.line }
                steps.filterIsInstance<ZflCallStep>().forEach { call ->
                    call.handlers.forEach { handler ->
                        if (handler.signal?.let { it.emits && event in it.events } == true && handler.line != null) return handler.line
                        handler.chainedCall?.let { chained -> scan(listOf(chained))?.let { return it } }
                    }
                }
                return null
            }
            val flowCommand = flow.commands.firstOrNull { it.name == command } ?: return null
            return scan(flowCommand.steps) ?: flowCommand.occurrences.firstNotNullOfOrNull { scan(it.steps) }
        }

        // ---- events and timers

        /** [before] are the timers as the step found them: one the step itself arms and cancels was never scheduled, so it cannot fire late. */
        private fun emit(builder: Builder, events: List<String>, before: List<Int>) {
            if (events.isEmpty()) return
            // the timers are decided on the whole set of events of the step, so an event that disarms one does so in any order
            builder.timers = builder.timers.mapIndexed { i, now ->
                val timer = timerDefs[i]
                val disarms = timer.unless.any { it in events }
                if (now == 0 && timer.after in events) if (disarms) 2 else 1
                else if (now == 1 && disarms) if (semantics.unlessRace && before[i] == 1) 3 else 2
                else now
            }
            val ends = events.filter { it in endEvents && it !in builder.ends }
            if (ends.isNotEmpty()) builder.ends = (builder.ends + ends.distinct()).sorted()
            builder.send(events.flatMap(::deliveriesOf))
        }

        private val deliveries = mutableMapOf<String, List<Pend>>()

        /** What an [event] leaves pending: a delivery to each of its consumers. */
        private fun deliveriesOf(event: String): List<Pend> = deliveries.getOrPut(event) {
            // spec:dsl-kotlin/flow-explorer#fx-a4: whether an event of a join also runs the `when`s that name it alone
            consumersOf(event).filter { consumer -> semantics.joinEventAlsoSingle || event !in joinEvents || joins.any { it.id == consumer.id } }
                .flatMap { consumer -> List(copies) { Pend(event, consumer.id) } }
        }

        /** How many times a message is delivered (spec:dsl-kotlin/flow-explorer#fx-s2), events and async calls alike. */
        private val copies: Int get() = if (semantics.delivery == Delivery.AT_LEAST_ONCE) 2 else 1

        /** The `async call`s of a run that finished. One to a command the flow does not declare runs the rows of its ZDL. */
        private fun send(builder: Builder, run: SequenceRun) = run.asyncCalls.forEach { call ->
            val called = runner.calledConsumer(call.action) ?: return@forEach
            known[called.id] = called
            builder.send(List(copies) { Pend(null, called.id, run.command, call.line) })
        }

        /** A `timer at Aggregate.field` is armed once the member holding the field exists, and never again (spec:dsl-kotlin/flow-explorer#fx-g7). */
        private fun armAt(builder: Builder) {
            if (timerDefs.none { it.at != null }) return
            builder.timers = builder.timers.mapIndexed { i, now ->
                val index = timerDefs[i].at?.substringBefore('.')?.let { indexOf[it] }
                if (now == 0 && index != null && builder.members[index].any { it != NONE }) 1 else now
            }
        }

        // ---- the EventFlow graph ids a step crosses

        private val flowIdsCache = HashMap<List<Any?>, Pair<List<String>, List<String>>>()

        private val noopExits = flow.commands.associate { it.name to it.noopExits() }

        /** The NOOP node of the graph for [noop], the exit written at its line. */
        private fun noopNodeId(command: String, noop: SequenceNoop): String? =
            noopExits[command].orEmpty().let { exits -> exits.firstOrNull { noop.line != null && noop.line in it.lines && it.reason == noop.reason } ?: exits.firstOrNull { it.condition == noop.condition && it.reason == noop.reason } }?.id

        /**
         * What a step did, which is all it lights (spec:dsl-kotlin/flow-explorer#fx-r13): the [commands] it ran, the [calls] it made, by caller and
         * command called, the runs that [finished] in it, with what each emitted and answered, and the [events] it emits.
         */
        private data class Crossed(
            val commands: List<String> = emptyList(), val calls: List<Pair<String, String>> = emptyList(), val finished: List<SequenceRun> = emptyList(), val events: List<String> = emptyList(),
        )

        private fun flowIds(command: String?, trigger: String?, crossed: Crossed, policy: ZflPolicy?, caller: String?): Pair<List<String>, List<String>> =
            flowIdsCache.getOrPut(listOf(command, trigger, crossed, policy?.sourceRef?.line, caller)) { computeFlowIds(command, trigger, crossed, policy, caller) }

        private fun computeFlowIds(command: String?, trigger: String?, crossed: Crossed, policy: ZflPolicy?, caller: String?): Pair<List<String>, List<String>> {
            val nodes = linkedSetOf<String>()
            val edges = linkedSetOf<String>()
            fun node(id: String) = id.takeIf { it in graphNodes }?.also { nodes += it }
            fun edge(source: String?, target: String?) {
                if (source != null && target != null) edges += graphEdges[source to target].orEmpty()
            }
            val triggerNode = trigger?.let { node("event:$it") }
            val policyNode = policy?.let { node(flowPolicyNodeId(it)) }
            val commandNode = command?.let { node("command:$it") }
            if (policyNode != null) {
                edge(triggerNode, policyNode)
                edge(policyNode, commandNode)
            } else edge(triggerNode, commandNode)
            caller?.let { edge("command:$it", commandNode) }
            crossed.commands.forEach { node("command:$it") }
            crossed.calls.forEach { (caller, callee) -> edge("command:$caller", "command:$callee") }
            crossed.finished.forEach { run ->
                val source = "command:${run.command}"
                run.events.distinct().forEach { event ->
                    val outcome = node("event:$event")
                    edge(source, outcome)
                    // an event that is a response too hangs from its read model
                    if (source to "readModel:$event" in graphEdges) {
                        val readModel = node("readModel:$event")
                        edge(source, readModel)
                        edge(readModel, outcome)
                    }
                }
                // what a call answers is not an event, even one of the same name
                run.responses.distinct().forEach { edge(source, node("readModel:$it")) }
                run.noop?.let { noop -> edge("command:${run.command}", noopNodeId(run.command, noop)?.let(::node)) }
            }
            // a `start` read as a timer emits its event with no command
            crossed.events.forEach { node("event:$it") }
            return nodes.toList() to edges.toList()
        }
    }

    companion object {
        const val NONE = "none"

        /** How many continuations that differ only in the instances they follow are put in every order; with more, two equal states may be told apart. */
        private const val MAX_ALIKE = 4

        /** What a join that fired once and for all holds instead of its counts. */
        private val FIRED = listOf(-1)
    }
}
