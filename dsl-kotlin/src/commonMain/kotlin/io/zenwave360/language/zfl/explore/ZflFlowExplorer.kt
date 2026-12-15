package io.zenwave360.language.zfl.explore

import io.zenwave360.language.eventflow.view.FlowGraph
import io.zenwave360.language.eventflow.view.SequenceConsumer
import io.zenwave360.language.eventflow.view.SequenceRun
import io.zenwave360.language.eventflow.view.SequenceRunOutcome
import io.zenwave360.language.eventflow.view.ZflSequencePaths
import io.zenwave360.language.eventflow.view.ZflToFlowGraphTransformer
import io.zenwave360.language.eventflow.view.flowPolicyNodeId
import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.zdl.statemachine.ZdlTransition
import io.zenwave360.language.zfl.semantic.ZflActionStep
import io.zenwave360.language.zfl.semantic.ZflCallStep
import io.zenwave360.language.zfl.semantic.ZflFlow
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
        private val checks: List<ZflExplorationCheck> = (if (enabled.isEmpty()) emptyList() else listOf(ZflBuiltInChecks(flow, enabled))) + custom
        private val rawLifecycles = ZflLifecycles(flow, flow.view?.members.orEmpty(), zdls)
        private val inferred = flow.view == null && semantics.implicitView == ImplicitView.SERVICE_AGGREGATES
        private val lifecycles = if (inferred) ZflLifecycles(flow, rawLifecycles.inferredMembers(), zdls) else rawLifecycles
        private val tracked: List<Tracked> = lifecycles.members.values.toList()
        private val names: List<String> = tracked.map { it.member.aggregate }
        private val indexOf: Map<String, Int> = names.withIndex().associate { it.value to it.index }
        private val runner = ZflSequencePaths(
            flow, silentOutcomes = true, maxCallDepth = semantics.callDepth, maxOutcomes = semantics.stateCap, emitLinesTogether = true,
        )
        private val graph: FlowGraph = ZflToFlowGraphTransformer().transform(ZflSemanticModel(listOf(flow), emptyMap(), emptyMap()))
        private val graphNodes: Set<String> = graph.nodes.map { it.id }.toSet()
        private val graphEdges: Map<Pair<String, String>, List<String>> = graph.edges.groupBy({ it.source to it.target }, { it.id })
        private val endEvents: Set<String> = flow.end.endOutcomes.values.flatten().toSet()
        private val legacyTime = Regex("""\bafter\s+(\w+)(\s+and\s+not\s+(.+))?$""")

        private class Outcomes(val list: List<SequenceRunOutcome>, val depthCut: Boolean, val outcomesCut: Boolean)

        private val outcomes = mutableMapOf<Pair<Int, String?>, Outcomes>()
        private val known = mutableMapOf<Int, SequenceConsumer>()
        private val consumerCache = mutableMapOf<String, List<SequenceConsumer>>()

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

        /** The line of a ZDL element: the location of [path], else of the nearest enclosing one, else of [fallback]. */
        private fun zdlLine(system: String?, path: String, fallback: String? = null): Int? {
            val model = system?.let { zdls[it] } ?: return null
            for (start in listOfNotNull(path, fallback)) {
                var candidate = start
                while (candidate.isNotEmpty()) {
                    (model.getLocations()[candidate] as? IntArray)?.let { return it.getOrNull(2) }
                    candidate = candidate.substringBeforeLast('.', "")
                }
            }
            return null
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
                found += ZflExplorationFinding(ZflExplorationChecks.E6, message, line, emptyList(), subject, system)
            }
            tracked.forEach { member ->
                val name = member.member.aggregate
                val system = lifecycles.systemOf(name)
                member.machine.states.filter { name to it !in reachedStates }.forEach {
                    add(zdlLine(system, "enums.${member.machine.enumName}.values.$it", member.machine.path), "$name state $it is never reached", "state:$name.$it", system)
                }
                member.machine.transitions.filter { !it.aggregate && it.path !in usedRows && flow.commands.any { c -> c.name == it.method } }.forEach {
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
                    if (command.name !in ranCommands) add(lineOfCommand(command.name), "${command.name} is never run", "do:${command.name}")
                } else blocks.filter { it.id !in ranConsumers }.forEach {
                    add(it.policy?.sourceRef?.line ?: lineOfCommand(command.name), "when ${it.triggers.joinToString(", ")} do ${command.name} is never run", "when:${it.id}")
                }
            }
            flow.timers.withIndex().filter { it.index !in firedTimers }.forEach { add(it.value.sourceRef.line, "the timer of ${it.value.command} never fires", "timer:${it.index}") }
            flow.commands.filter { it.name in ranCommands }.forEach { command ->
                callSteps(command.name).flatMap { call -> call.handlers.map { call.action to it } }.distinctBy { it.first to it.second.endOutcome }
                    .filter { (action, handler) -> "${command.name}|$action|${handler.endOutcome}" !in reachedOn }
                    .forEach { (action, handler) -> add(handler.line ?: lineOfCommand(command.name), "on ${handler.endOutcome} after call $action in ${command.name} is never reached", "on:${command.name}|$action|${handler.endOutcome}") }
            }
            return found.sortedWith(compareBy({ it.line ?: 0 }, { it.subject.orEmpty() }))
        }

        /** FX-S9: one information per cycle of the policy graph that ran. */
        private fun loopNotes(): List<String> = flow.commands.filter { it.name in ranCommands }.map { cycleOf(it.name) }.filter { it.isNotEmpty() }.distinct()
            .map { ring -> ring.sortedWith(compareBy({ lineOfCommand(it) ?: 0 }, { it })) }.map { ring ->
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

        private data class Pend(val event: String, val consumer: Int)

        /**
         * The rest of one run of a command whose rows chain, to go on in a later step (spec:dsl-kotlin/flow-explorer#fx-g9): the
         * outcome and the run of it that stopped, the member it changes, the rows of that run already taken, which runs of the
         * outcome were silent and which already emitted their events (each command emits at the step of its own last row).
         */
        private class Cont(
            val member: Int, val command: String, val consumer: SequenceConsumer?, val trigger: String?, val option: Int, val runIndex: Int,
            val line: Int?, val used: List<String>, val silent: Set<Int>, val done: Set<Int>,
        ) {
            /** What tells two continuations apart, built once: a state key and the order of continuations use it for every successor. */
            val key: String = "$member:$command:${consumer?.id}:$trigger:$option:$runIndex:$line:$used:${silent.sorted()}:${done.sorted()}"
            override fun equals(other: Any?) = other is Cont && other.key == key
            override fun hashCode() = key.hashCode()
        }

        /** timers: 0 idle, 1 armed, 2 spent (fired, or disarmed by an `unless` event): a timer fires at most once. */
        private class St(
            val members: List<List<String>>,
            val pending: List<Pend>,
            val timers: List<Int>,
            val ends: List<String>,
            val counts: List<Pair<String, Int>>,
            val conts: List<Cont> = emptyList(),
        ) {
            val key: String = buildString {
                members.forEach { append(it.joinToString(",")).append('|') }
                append('#').append(pending.joinToString(",") { it.event + ">" + it.consumer })
                append('#').append(timers.joinToString(""))
                append('#').append(ends.joinToString(","))
                append('#').append(counts.joinToString(",") { it.first + "=" + it.second })
                append('#').append(conts.joinToString(";") { it.key })
            }
        }

        private class Builder(s: St) {
            val members = s.members.map { it.toList() }.toMutableList()
            val pending = s.pending.toMutableList()
            val timers = s.timers.toMutableList()
            val ends = s.ends.toMutableSet()
            val counts = s.counts.toMap().toMutableMap()
            val conts = s.conts.toMutableList()
        }

        private fun Builder.build(): St = St(
            members.map { it }, pending.sortedWith(pendingOrder), timers.toList(), ends.sorted(),
            counts.entries.sortedBy { it.key }.map { it.key to it.value }, conts.sortedBy { it.key },
        )

        private val pendingOrder = compareBy<Pend>({ lineOfConsumer(it) }, { it.event }, { it.consumer })

        private fun lineOfConsumer(p: Pend): Int = known[p.consumer]?.let { it.policy?.sourceRef?.line ?: lineOfCommand(it.command) } ?: 0

        private fun render(state: List<String>, member: Tracked): String =
            if (member.member.many) state.sorted().joinToString(", ", "[", "]").takeIf { state.isNotEmpty() } ?: NONE
            else state.single()

        private fun members(s: St): Map<String, String> = names.indices.associate { names[it] to render(s.members[it], tracked[it]) }

        // ---- reading the flow

        private fun consumersOf(event: String): List<SequenceConsumer> = consumerCache.getOrPut(event) {
            runner.consumersOf(event).filterNot { it.policy?.fromTimerBlock == true }.also { list -> list.forEach { known[it.id] = it } }
        }

        private fun outcomesOf(consumer: SequenceConsumer, trigger: String?, reasons: Reasons): List<SequenceRunOutcome> {
            val found = outcomes.getOrPut(consumer.id to trigger) {
                runner.depthTruncated = false
                runner.outcomesTruncated = false
                Outcomes(runner.runOutcomes(consumer, trigger), runner.depthTruncated, runner.outcomesTruncated)
            }
            if (found.depthCut) reasons.add("callDepth", "calls deeper than ${semantics.callDepth} not followed, in ${consumer.command}", lineOfCommand(consumer.command))
            if (found.outcomesCut) reasons.add("outcomes", "the outcomes of ${consumer.command} were cut at ${semantics.stateCap}", lineOfCommand(consumer.command))
            return found.list
        }

        private fun lineOfCommand(command: String): Int? =
            flow.commands.firstOrNull { it.name == command }?.let { it.occurrences.firstOrNull()?.sourceRef?.line ?: it.sourceRef.line }

        private fun asyncCalls(command: String): List<Int?> {
            fun scan(steps: List<ZflActionStep>): List<ZflCallStep> = steps.filterIsInstance<ZflCallStep>().flatMap { call ->
                listOfNotNull(call.takeIf { it.async }) + call.handlers.flatMap { handler -> handler.chainedCall?.let { scan(listOf(it)) }.orEmpty() }
            }
            val flowCommand = flow.commands.firstOrNull { it.name == command } ?: return emptyList()
            return (scan(flowCommand.steps) + flowCommand.occurrences.flatMap { scan(it.steps) }).distinct()
                .map { it.sourceRef?.line ?: lineOfCommand(command) }
        }

        /** For each command, the commands it can lead to through its events and calls, as a closure (spec:dsl-kotlin/flow-explorer#fx-s9). */
        private fun cycleReach(): Map<String, Set<String>> {
            val direct: Map<String, Set<String>> = flow.commands.associate { command ->
                val consumers = runner.consumersOfCommand(command.name).ifEmpty { listOf(null) }
                command.name to consumers.flatMap { consumer ->
                    val trigger = consumer?.triggers?.firstOrNull()
                    (consumer?.let { runner.runOutcomes(it, trigger) } ?: runner.runOutcomes(command.name, null)).flatMap { outcome ->
                        outcome.events.flatMap { event -> runner.consumersOf(event).map { it.command } } + outcome.runs.drop(1).map { it.command }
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
        private fun cycleOf(command: String): Set<String> {
            val reach = cycles[command] ?: return emptySet()
            if (command !in reach) return emptySet()
            return reach.filter { other -> command in cycles[other].orEmpty() }.toSet() + command
        }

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
            val reasons = Reasons()
            staticReasons(reasons)
            val startState = initial(start, reasons)
            val states = mutableListOf<St>()
            val ids = hashMapOf<String, Int>()
            val expanded = mutableListOf<Boolean>()
            val steps = mutableListOf<ZflExploredStep>()
            val seenSteps = hashSetOf<String>()
            val reachedBy = hashMapOf<String, Int>()
            var cut = false

            fun idOf(i: Int) = "s$i"
            val blocked = mutableListOf<ZflBlockedDelivery>()
            states += startState
            ids[startState.key] = 0
            expanded += false
            var next = 0
            while (next < states.size && !cut) {
                val from = next++
                val s = states[from]
                for (action in actions(s)) {
                    lastBlocked = null
                    val made = successors(s, action, reasons)
                    lastBlocked?.let { (command, ring) ->
                        blocked += ZflBlockedDelivery(idOf(from), command, ring.sortedWith(compareBy({ lineOfCommand(it) ?: 0 }, { it })), ring.mapNotNull { lineOfCommand(it) }.minOrNull())
                    }
                    for (successor in made) {
                        val known = ids[successor.state.key]
                        if (known == null && states.size >= semantics.stateCap) {
                            cut = true
                            break
                        }
                        val to = known ?: states.size
                        if (known == null) {
                            ids[successor.state.key] = to
                            states += successor.state
                            expanded += false
                            reachedBy[idOf(to)] = steps.size
                        }
                        // a step already recorded between the same two states is not recorded again
                        if (!seenSteps.add("$from>$to>${successor.signature}") && known != null) continue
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
                    idOf(i), members(s), s.pending.map { ZflPendingDelivery(it.event, known.getValue(it.consumer).command) },
                    s.timers.withIndex().filter { it.value == 1 }.map { timerDefs[it.index].describe }, s.ends, atRest(s), expanded[i],
                    names.indices.associate { names[it] to s.members[it] },
                    continuations = s.conts.map { "${it.command} on ${names[it.member]} (${render(s.members[it.member], tracked[it.member])})" },
                )
            }
            states.forEach { s -> names.indices.forEach { i -> s.members[i].forEach { reachedStates += names[i] to it } } }
            states.forEach { s -> s.ends.forEach { reachedEnds += it } }
            val draft = ZflStartExploration(
                start.name, start.sourceRef.line, ZflExplorationResult.INCOMPLETE, incomplete, plain, steps, cut, emptyList(),
                checksRun, startStep, reachedBy, blocked,
            )
            // one finding per check, line and subject, with the shortest trace: the lowest state, as ids follow the breadth-first order
            val all = checks.flatMap { it.check(draft) }
            val raw = all.sortedBy { (it.step?.from ?: it.state).drop(1).toIntOrNull() ?: Int.MAX_VALUE }
                .distinctBy { Triple(it.check, it.line, it.subject) }.sortedWith(compareBy({ it.check }, { it.line ?: 0 }, { it.subject.orEmpty() }))
            val findings = raw.map { found ->
                // a step finding shows the violating step: the shortest way to where it starts, then that step
                val trace = found.step?.let { draft.traceTo(it.from) + ZflTraceStep(it.to, it) } ?: draft.traceTo(found.state)
                ZflExplorationFinding(found.check, found.message, found.line, trace, found.subject)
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
            val builder = Builder(St(members, emptyList(), timerDefs.map { 0 }, emptyList(), emptyList()))
            armAt(builder)
            emit(builder, listOf(start.name), reasons)
            return builder.build()
        }

        // ---- steps

        private sealed interface Action {
            data class Deliver(val delivery: Pend) : Action
            data class Fire(val timer: Int) : Action
            data class Continue(val cont: Cont) : Action
        }

        private fun actions(s: St): List<Action> =
            s.pending.distinct().map { Action.Deliver(it) } + s.conts.distinct().map { Action.Continue(it) } + s.timers.withIndex().filter { it.value == 1 }.map { Action.Fire(it.index) }

        private class Successor(val state: St, val step: ZflExploredStep, val signature: String)

        /** A run that stopped after the first of its rows, with more to run in a later step (spec:dsl-kotlin/flow-explorer#fx-g9). */
        private class Pause(val runIndex: Int, val member: Int, val used: List<String>)

        /** [silent] are the runs of the step that did nothing, outside the `from` of their rows; [pause] is where the step stopped. */
        private class Branch(
            val members: List<List<String>>, val assumed: List<String>, val silent: Set<Int> = emptySet(), val found: List<ZflStepFinding> = emptyList(),
            val pause: Pause? = null,
        )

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
            when (action) {
                is Action.Deliver -> {
                    consumer = known.getValue(action.delivery.consumer)
                    trigger = action.delivery.event
                    kind = ZflStepKind.DELIVERY
                    line = consumer.policy?.sourceRef?.line ?: lineOfCommand(consumer.command)
                    timerLabel = null
                    base.pending.remove(action.delivery)
                }
                is Action.Fire -> {
                    val timer = timerDefs[action.timer]
                    consumer = timer.consumer
                    trigger = timer.after
                    kind = ZflStepKind.TIMER
                    line = timer.line
                    timerLabel = timer.label
                    base.timers[action.timer] = 2
                    if (action.timer < blockTimers.size) firedTimers += action.timer
                }
                is Action.Continue -> error("handled above")
            }
            val command = consumer?.command
            var options: List<IndexedValue<SequenceRunOutcome>> =
                (if (consumer != null) outcomesOf(consumer, trigger, reasons).ifEmpty { listOf(SequenceRunOutcome(emptyList(), emptyList())) }
                else listOf(SequenceRunOutcome(emptyList(), listOfNotNull((action as Action.Fire).let { timerDefs[it.timer].startEvent })))).withIndex().toList()

            // a command in a cycle runs `retryBound` times; past it only outcomes that leave the cycle run (spec:dsl-kotlin/flow-explorer#fx-s9)
            val ring = command?.let { cycleOf(it) }.orEmpty()
            if (command != null && ring.isNotEmpty()) {
                val ran = base.counts[command] ?: 0
                if (ran >= semantics.retryBound) {
                    options = options.filter { leaves(it.value, ring) }
                    if (options.isEmpty()) {
                        reasons.add("retryBound", "no outcome of $command leaves its cycle after ${semantics.retryBound} runs", lineOfCommand(command))
                        lastBlocked = command to ring
                        return emptyList()
                    }
                    ring.forEach { base.counts.remove(it) }
                } else base.counts[command] = ran + 1
            }
            val result = mutableListOf<Successor>()
            val baseState = base.build()
            options.forEach { (optionIndex, option) ->
                option.runs.forEach { run -> asyncCalls(run.command).forEach { reasons.add("asyncCall", "async call not explored, in ${run.command}", it) } }
                applyRuns(base.members, option, line, reasons).forEach { branch ->
                    result += succeed(baseState, s, branch, option, optionIndex, consumer, trigger, kind, command, timerLabel, line, emptySet(), 0, reasons)
                }
            }
            return result
        }

        /**
         * The successor a [branch] of an outcome makes: the events of the runs that finished at this step (all of them unless a run
         * stopped for its next row), and a continuation for the run that stopped. A command emits at the step of its own last row.
         */
        private fun succeed(
            baseState: St, from: St, branch: Branch, option: SequenceRunOutcome, optionIndex: Int, consumer: SequenceConsumer?, trigger: String?,
            kind: ZflStepKind, command: String?, timerLabel: String?, line: Int?, done: Set<Int>, firstRun: Int, reasons: Reasons,
        ): Successor {
            val builder = Builder(baseState)
            builder.members.indices.forEach { builder.members[it] = branch.members[it] }
            val pause = branch.pause
            val finishing = finishing(option, branch).filter { it !in done }
            val events = if (option.runs.isEmpty()) option.events else eventsOf(option, finishing)
            if (pause != null) {
                builder.conts += Cont(pause.member, option.runs[pause.runIndex].command, consumer, trigger, optionIndex, pause.runIndex, line, pause.used, branch.silent, done + finishing)
            }
            armAt(builder)
            emit(builder, events, reasons)
            val state = builder.build()
            consumer?.let { ranConsumers += it.id }
            val unconsumed = finishing.flatMap { unconsumedEvents(option.runs[it].command, option.runs[it].events, lineOfRun(it, option, line)) }
            val found = branch.found + calleeFindings(option, branch) + unconsumed
            val last = pause?.runIndex ?: (option.runs.size - 1)
            val ran = option.runs.slice(firstRun..maxOf(firstRun, last).coerceAtMost(option.runs.size - 1)).takeIf { option.runs.isNotEmpty() }.orEmpty()
            val idRuns = if (pause == null && firstRun == 0) option.runs else finishing.map { option.runs[it] }
            val step = step(kind, command, timerLabel, if (kind == ZflStepKind.CONTINUATION) null else trigger, line, events, branch.assumed, from, state, ran, idRuns, consumer, found)
            return Successor(state, step, step.signature())
        }

        /**
         * The runs of an outcome that are finished with at this step: the ones that did their work and went on (not silent, not under
         * a silent one), and, when a run stopped for its next row, only those before it that are not its callers.
         */
        private fun finishing(option: SequenceRunOutcome, branch: Branch): List<Int> {
            val kept = keptRuns(option, branch)
            val at = branch.pause?.runIndex ?: return kept
            return kept.filter { it < at && !isUnder(at, it, option) }
        }

        /** The events of [indexes] of an outcome, and the responses of the command itself. */
        private fun eventsOf(option: SequenceRunOutcome, indexes: List<Int>): List<String> =
            indexes.flatMap { index -> option.runs[index].events + if (option.callers.getOrNull(index) == null) option.runs[index].responses else emptyList() }.distinct()

        /**
         * The next row of a run whose rows chain, in a step of its own (spec:dsl-kotlin/flow-explorer#fx-g9): the row whose `from`
         * holds the member's state now, which may no longer be the state the first row left (another step came between). When none
         * holds, the run is silent: nothing changes, its events and those of its callers are never emitted, and the step says so as
         * E5. Else the run's own events come with its last row, and the runs after it in the outcome go on from there.
         */
        private fun continuation(s: St, cont: Cont, reasons: Reasons): List<Successor> {
            val base = Builder(s)
            base.conts.remove(cont)
            val baseState = base.build()
            val consumer = cont.consumer ?: return emptyList()
            val all = outcomesOf(consumer, cont.trigger, reasons).ifEmpty { listOf(SequenceRunOutcome(emptyList(), emptyList())) }
            val option = all[cont.option]
            val run = option.runs[cont.runIndex]
            val (member, transitions) = lifecycles.transitions(run.command) ?: return emptyList()
            val name = names[cont.member]
            val current = s.members[cont.member]
            fun rowsAt(state: String) = transitions.filter { !it.creating && it.path !in cont.used && state in it.from }
            val moved = current.map { state -> rowsAt(state).takeIf { it.isNotEmpty() }?.let { rowTargets(state, it, transitions, cont.used, run, member, name) } }
            val line = lineOfRun(cont.runIndex, option, cont.line)
            val branches: List<Branch> = if (moved.all { it == null }) {
                val shown = current.sorted().joinToString(" or ").ifEmpty { NONE }
                val rest = transitions.filter { !it.creating && it.path !in cont.used }.flatMap { it.from }.distinct().joinToString(", ")
                val found = ZflStepFinding(ZflExplorationChecks.E5, "the next row of ${run.command} found $name in $shown, outside every from: $rest", line, name)
                listOf(
                    Branch(
                        s.members, listOf("continuation: ${run.command} on $name in $shown; no row applies, no state change, its events are not emitted"),
                        cont.silent + cont.runIndex, listOf(found),
                    ),
                )
            } else {
                combine(current, null, moved).map { (instances, assumptions, pending) ->
                    Branch(
                        s.members.toMutableList().also { it[cont.member] = instances }, assumptions, cont.silent, emptyList(),
                        pending?.let { Pause(cont.runIndex, cont.member, it) },
                    )
                }
            }
            return branches.flatMap { branch -> applyRuns(branch, option, cont.line, reasons, cont.runIndex + 1) }.map { branch ->
                succeed(baseState, s, branch, option, cont.option, consumer, cont.trigger, ZflStepKind.CONTINUATION, run.command, null, cont.line, cont.done, cont.runIndex, reasons)
            }
        }

        /** An outcome leaves the cycle when nothing it emits or calls leads back into [ring]. */
        private fun leaves(option: SequenceRunOutcome, ring: Set<String>): Boolean =
            option.events.none { event -> runner.consumersOf(event).any { it.command in ring } } && option.runs.drop(1).none { it.command in ring }

        private fun ZflExploredStep.signature() = listOf(kind, command, timer, trigger, emits, assumed, outcomes, diff, flowNodes).joinToString("|")

        /** The runs of a step that did their work and went on: not silent, not under a silent one, not a caller of a silent one. */
        private fun keptRuns(option: SequenceRunOutcome, branch: Branch): List<Int> {
            val dropped = mutableSetOf<Int>()
            option.runs.indices.forEach { index ->
                if (index in branch.silent) {
                    var at: Int? = index
                    while (at != null) {
                        dropped += at
                        at = option.callers.getOrNull(at)
                    }
                }
            }
            option.runs.indices.forEach { index -> if (skipped(index, option, branch.silent)) dropped += index }
            return option.runs.indices.filter { it !in dropped }
        }

        /**
         * A run is skipped when a run that called it, at any depth, is silent, or when a sibling before it, or one of the calls
         * under that sibling, was silent: the caller does not go on to its next line.
         */
        private fun skipped(index: Int, option: SequenceRunOutcome, silent: Set<Int>): Boolean {
            var node: Int = index
            while (true) {
                val parent = option.callers.getOrNull(node)
                if (parent != null && parent in silent) return true
                val current = node
                if (option.callers.indices.any { sibling -> sibling < current && option.callers[sibling] == parent && stopped(sibling, option, silent) }) return true
                node = parent ?: return false
            }
        }

        private fun stopped(index: Int, option: SequenceRunOutcome, silent: Set<Int>): Boolean =
            index in silent || silent.any { under -> isUnder(under, index, option) }

        private fun isUnder(index: Int, ancestor: Int, option: SequenceRunOutcome): Boolean {
            var at = option.callers.getOrNull(index)
            while (at != null) {
                if (at == ancestor) return true
                at = option.callers.getOrNull(at)
            }
            return false
        }

        private fun step(
            kind: ZflStepKind, command: String?, timer: String?, trigger: String?, line: Int?, emits: List<String>, assumed: List<String>,
            from: St, to: St, runs: List<SequenceRun>, emittedRuns: List<SequenceRun>, consumer: SequenceConsumer?, found: List<ZflStepFinding>,
        ): ZflExploredStep {
            val diff = names.indices.filter { from.members[it] != to.members[it] }
                .associate { names[it] to render(from.members[it], tracked[it]) + "→" + render(to.members[it], tracked[it]) }
            val (nodes, edges) = flowIds(command, trigger, runs, emittedRuns, consumer?.policy)
            val (outcomes, assumptions) = assumed.distinct().partition { it.startsWith(OUTCOME_NOTE) }
            return ZflExploredStep("", "", kind, command, trigger, line, emits, assumptions, diff, nodes, edges, timer, found.distinct(), outcomes.map { it.removePrefix(OUTCOME_NOTE) })
        }

        // ---- lifecycle effects

        private fun applyRuns(members: List<List<String>>, option: SequenceRunOutcome, topLine: Int?, reasons: Reasons): List<Branch> =
            applyRuns(Branch(members, emptyList()), option, topLine, reasons, 0)

        /** Applies the runs of [option] from [from] on, until one stops for the next of its rows (spec:dsl-kotlin/flow-explorer#fx-g9). */
        private fun applyRuns(initial: Branch, option: SequenceRunOutcome, topLine: Int?, reasons: Reasons, from: Int): List<Branch> {
            var branches = listOf(initial)
            for (index in from until option.runs.size) {
                val run = option.runs[index]
                val line = lineOfRun(index, option, topLine)
                branches = branches.flatMap { branch ->
                    // a run stopped for its next row holds the ones after it; a command that a silent run called does not run
                    if (branch.pause != null || skipped(index, option, branch.silent)) listOf(branch) else applyRun(branch, run, index, line)
                }.distinctBy { it.members.toString() + it.assumed + it.silent + it.pause?.runIndex + it.pause?.used }
            }
            branches.forEach { branch ->
                val last = branch.pause?.runIndex ?: (option.runs.size - 1)
                option.runs.forEachIndexed { index, run -> if (index in from..last && !skipped(index, option, branch.silent) && index !in branch.silent) markRan(index, run, option) }
            }
            return branches
        }

        /** The line of a run: the when or timer for the command itself, the call line for a command that another called. */
        private fun lineOfRun(index: Int, option: SequenceRunOutcome, topLine: Int?): Int? {
            val caller = option.callers.getOrNull(index) ?: return topLine
            return callSteps(option.runs[caller].command).firstOrNull { it.action == option.runs[index].command }?.line ?: lineOfCommand(option.runs[caller].command)
        }

        private fun callSteps(command: String): List<ZflCallStep> {
            fun scan(steps: List<ZflActionStep>): List<ZflCallStep> = steps.filterIsInstance<ZflCallStep>().flatMap { call ->
                listOf(call) + call.handlers.flatMap { handler -> handler.chainedCall?.let { scan(listOf(it)) }.orEmpty() }
            }
            val flowCommand = flow.commands.firstOrNull { it.name == command } ?: return emptyList()
            return scan(flowCommand.steps) + flowCommand.occurrences.flatMap { scan(it.steps) }
        }

        private fun markRan(index: Int, run: SequenceRun, option: SequenceRunOutcome) {
            ranCommands += run.command
            val caller = option.callers.getOrNull(index) ?: return
            val reply = run.events + run.responses
            callSteps(option.runs[caller].command).filter { it.action == run.command }.forEach { call ->
                call.handlers.filter { it.endOutcome in reply }.forEach { handler -> reachedOn += "${option.runs[caller].command}|${call.action}|${handler.endOutcome}" }
            }
        }

        /** E7: an on of a call handles a response the callee does not declare. */
        private fun calleeFindings(option: SequenceRunOutcome, branch: Branch): List<ZflStepFinding> = option.runs.indices.flatMap { index ->
            val caller = option.callers.getOrNull(index) ?: return@flatMap emptyList()
            if (skipped(index, option, branch.silent) || index in branch.silent) return@flatMap emptyList()
            val callee = flow.commands.firstOrNull { it.name == option.runs[index].command } ?: return@flatMap emptyList()
            val declared = callee.responses.toSet() + callee.emits.map { it.eventName } + callee.occurrences.flatMap { o -> o.responses.map { it.name } + o.emissions.map { it.eventName } }
            callSteps(option.runs[caller].command).filter { it.action == callee.name }.flatMap { call ->
                call.handlers.filter { it.endOutcome !in declared }.map {
                    ZflStepFinding(ZflExplorationChecks.E7, "${option.runs[caller].command} handles ${it.endOutcome}, which ${callee.name} does not declare", it.line ?: lineOfCommand(option.runs[caller].command), "on:${it.endOutcome}")
                }
            }
        }

        private fun unconsumedEvents(command: String, events: List<String>, line: Int?): List<ZflStepFinding> = events.filter { event ->
            event !in endEvents && runner.consumersOf(event).isEmpty() && timerDefs.none { event in it.unless }
        }.map { event -> ZflStepFinding(ZflExplorationChecks.E7, "$event is emitted and nothing consumes it", emitLine(command, event) ?: line, "emit:$event") }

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

        /** [used] are the rows run when others follow in later steps (spec:dsl-kotlin/flow-explorer#fx-g9); null when this is the last. */
        private class Target(val state: String, val assumption: String?, val used: List<String>? = null, val outcome: String? = null)

        private fun applyRun(branch: Branch, run: SequenceRun, runIndex: Int, line: Int?): List<Branch> {
            val (member, transitions) = lifecycles.transitions(run.command) ?: return listOf(branch)
            val index = indexOf[member.member.aggregate] ?: return listOf(branch)
            val name = member.member.aggregate
            val current = branch.members[index]
            fun with(state: List<String>, assumption: List<String>, silent: Boolean = false, found: ZflStepFinding? = null, pending: List<String>? = null) =
                Branch(
                    branch.members.toMutableList().also { it[index] = state }, branch.assumed + assumption,
                    if (silent) branch.silent + runIndex else branch.silent, branch.found + listOfNotNull(found),
                    pending?.let { Pause(runIndex, index, it) },
                )
            fun outside(state: String, rows: List<ZdlTransition>): ZflStepFinding =
                if (state == NONE && rows.none { it.creating }) ZflStepFinding(ZflExplorationChecks.E8, "${run.trigger ?: "a call"} runs ${run.command}, which leaves only ${rows.flatMap { it.from }.distinct().joinToString(", ")}, on $name that does not exist yet", line, name)
                else ZflStepFinding(ZflExplorationChecks.E5, "${run.command} reached while $name is $state, outside every from: ${rows.flatMap { if (it.creating) listOf(NONE) else it.from }.distinct().joinToString(", ")}", line, name)

            if (!member.member.many) {
                val state = current.single()
                val targets = targetsFor(state, transitions, run, member, name, allowOverwrite = true)
                if (targets == null) {
                    declaredRejection(state, transitions.first().outcomes)?.takeIf { semantics.outsideFromSyntax == OutsideFromSyntax.OUTCOMES }?.let { rejection ->
                        // its events are emitted when the flow's branch emits them; otherwise the run does nothing (spec:dsl-kotlin/command-outcomes#co-r10)
                        val emits = run.events.isNotEmpty() && rejection.events.containsAll(run.events)
                        return listOf(with(current, listOf("rejected: ${run.command} on $name in $state${rejection.error?.let { " ($it)" }.orEmpty()}, declared", OUTCOME_NOTE + outcomeLabel(run.command, rejection)), silent = !emits))
                    }
                    val creatingOnly = transitions.all { it.creating }
                    val label = if (creatingOnly) "createWhenExists" else "outsideFrom"
                    return listOf(with(current, listOf("$label: ${run.command} on $name in $state; no state change, no event"), silent = true, found = if (creatingOnly) null else outside(state, transitions)))
                }
                return targets.map { with(listOf(it.state), listOfNotNull(it.assumption, it.outcome?.let { o -> OUTCOME_NOTE + o }), pending = it.used) }
            }

            // a `[]` member: a creating row adds an instance, any other applies to every instance in one of its `from` states
            val created = if (transitions.any { it.creating }) targetsFor(NONE, transitions, run, member, name, allowOverwrite = false) else null
            val moved = current.map { targetsFor(it, transitions, run, member, name, allowOverwrite = false) }
            if (created == null && moved.all { it == null }) {
                val where = current.sorted().joinToString(", ").ifEmpty { NONE }
                // spec:dsl-kotlin/command-outcomes#co-r10: every instance in a state the method declares a rejection for
                val rejections = current.map { declaredRejection(it, transitions.first().outcomes) }
                if (current.isNotEmpty() && rejections.all { it != null } && semantics.outsideFromSyntax == OutsideFromSyntax.OUTCOMES) {
                    val errors = rejections.mapNotNull { it?.error }.distinct().joinToString(", ")
                    val emits = run.events.isNotEmpty() && rejections.all { it!!.events.containsAll(run.events) }
                    val labels = rejections.map { OUTCOME_NOTE + outcomeLabel(run.command, it!!) }.distinct()
                    return listOf(with(current, listOf("rejected: ${run.command} on a $name in $where${if (errors.isEmpty()) "" else " ($errors)"}, declared") + labels, silent = !emits))
                }
                return listOf(with(current, listOf("outsideFrom: ${run.command} on a $name in $where; no state change, no event"), silent = true, found = outside(if (current.isEmpty()) NONE else where, transitions)))
            }
            return combine(current, created, moved).map { (instances, assumptions, pending) -> with(instances, assumptions, pending = pending) }
        }

        /**
         * One outcome for every instance of a `[]` member that moves: the distinct states they can reach, each a branch, with what the
         * picked targets assumed and, when some picked row is followed by another, the rows taken so far (the whole member then
         * waits for its next row as one unit).
         */
        private fun combine(current: List<String>, created: List<Target>?, moved: List<List<Target>?>): List<Triple<List<String>, List<String>, List<String>?>> {
            val labels = (created.orEmpty() + moved.flatMap { it.orEmpty() }).map { it.state }.distinct()
            return labels.map { label ->
                fun pick(options: List<Target>) = options.firstOrNull { it.state == label } ?: options.first()
                val picked = listOfNotNull(created?.let(::pick)) + moved.mapNotNull { it?.let(::pick) }
                val instances = current.mapIndexed { i, state -> moved[i]?.let { pick(it).state } ?: state } + listOfNotNull(created?.let { pick(it).state })
                val pending = picked.mapNotNull { it.used }.flatten().distinct().takeIf { picked.any { target -> target.used != null } }
                Triple(instances.sorted(), picked.mapNotNull { it.assumption } + picked.mapNotNull { it.outcome?.let { o -> OUTCOME_NOTE + o } }.distinct(), pending)
            }
        }

        private fun applicable(row: ZdlTransition, state: String, allowOverwrite: Boolean) =
            if (row.creating) state == NONE || (allowOverwrite && semantics.createWhenExists == CreateWhenExists.OVERWRITE) else state in row.from

        /** The states a command can take [state] to, or null when no row applies (spec:dsl-kotlin/flow-explorer#fx-s5). */
        private fun targetsFor(
            state: String, transitions: List<ZdlTransition>, run: SequenceRun, member: Tracked, name: String, allowOverwrite: Boolean,
        ): List<Target>? {
            if (semantics.rowChaining == RowChaining.CHAINED) {
                var frontier = listOf(Target(state, null))
                var any = false
                transitions.forEach { row ->
                    frontier = frontier.flatMap { target ->
                        if (!applicable(row, target.state, allowOverwrite)) listOf(target)
                        else {
                            any = true
                            val others = transitions.filter { it !== row }
                            pick(target.state, listOf(row), run, member, name) { next -> others.any { !it.creating && next in it.from } }.map { picked ->
                                usedRows += takenRows(listOf(row), picked.state).map { it.path }
                                Target(picked.state, picked.assumption ?: target.assumption)
                            }
                        }
                    }
                }
                return if (any) frontier.distinctBy { it.state to it.assumption } else null
            }
            val rows = transitions.filter { applicable(it, state, allowOverwrite) }
            if (rows.isEmpty()) return null
            return rowTargets(state, rows, transitions, emptyList(), run, member, name)
        }

        /** The rows of [rows] that lead to [state]: the ones whose `to` has it, or that have none; all of them when the state is named by the event. */
        private fun takenRows(rows: List<ZdlTransition>, state: String): List<ZdlTransition> =
            rows.filter { it.to.isEmpty() || state in it.to }.ifEmpty { rows }

        /**
         * The targets of the [rows] that apply at [state] (spec:dsl-kotlin/flow-explorer#fx-s5). Under `rowChaining=steps` a target that
         * another row, one not taken here nor in [usedBefore], leaves carries the rows taken so far in `used`: the next of them
         * runs in a later step (spec:dsl-kotlin/flow-explorer#fx-g9).
         */
        private fun rowTargets(
            state: String, rows: List<ZdlTransition>, transitions: List<ZdlTransition>, usedBefore: List<String>, run: SequenceRun, member: Tracked, name: String,
        ): List<Target> {
            fun follows(next: String) = transitions.any { other -> !other.creating && other.path !in usedBefore && other !in takenRows(rows, next) && next in other.from }
            val picked = pick(state, rows, run, member, name, ::follows)
            return picked.map { target ->
                val taken = takenRows(rows, target.state)
                taken.forEach { usedRows += it.path }
                val used = (usedBefore + taken.map { it.path }).distinct()
                if (semantics.rowChaining == RowChaining.STEPS && transitions.any { !it.creating && it.path !in used && target.state in it.from }) Target(target.state, target.assumption, used, target.outcome)
                else target
            }
        }

        /**
         * The row whose `to` names a state the run matches wins; else the state the run's events name, as an assumption (only with
         * `targetState=rowThenName`, which also applies to a row with a single `to`); a row `to` that no event names is kept, as an
         * assumption, and several of them stay possible, each a branch chosen without data. The state an earlier row of a chain
         * leaves for another row to take ([follows]) is the row's own, as declared.
         */
        private fun pick(start: String, rows: List<ZdlTransition>, run: SequenceRun, member: Tracked, name: String, follows: (String) -> Boolean = { false }): List<Target> {
            val runNames = (listOfNotNull(run.outcome) + run.events + run.responses).map(::normalizedName)
            if (rows.all { it.to.isEmpty() }) return listOf(Target(start, null))
            selectedRejection(start, rows.first().outcomes, run.events)?.let { return listOf(Target(start, null, outcome = outcomeLabel(run.command, it))) }
            val candidates = rows.flatMap { it.to.ifEmpty { listOf(start) } }.distinct()
            if (semantics.rowChaining != RowChaining.ALTERNATIVES && candidates.all(follows)) return candidates.map { Target(it, null) }
            outcomeChoices(start, candidates, rows.first().outcomes, run.events)?.let { declared ->
                return declared.map { (state, outcome) -> Target(state, null, outcome = outcomeLabel(run.command, outcome)) }.distinctBy { it.state to it.outcome }
            }
            val named = rows.filter { row -> row.to.any { nameMatches(it, runNames) } }
            if (named.isNotEmpty()) return named.flatMap { longestMatches(it.to, runNames) }.distinct().map { Target(it, null) }
            if (semantics.targetState == TargetState.ROW_THEN_NAME) {
                val byName = longestMatches(member.machine.states, runNames)
                if (byName.isNotEmpty()) {
                    return byName.map { Target(it, "namedByEvent: ${run.command} $name $start→$it, a state no row of ${run.command} names") }
                }
            }
            if (candidates.size == 1) return listOf(Target(candidates.single(), null))
            return candidates.map { Target(it, "open: ${run.command} $name $start→$it chosen without data") }
        }

        // ---- events and timers

        private fun emit(builder: Builder, events: List<String>, reasons: Reasons) {
            // the timers are decided on the whole set of events of the step, so an event that disarms one does so in any order
            val all = events.toSet()
            timerDefs.forEachIndexed { i, timer ->
                val disarms = timer.unless.any { it in all }
                if (builder.timers[i] == 0 && timer.after in all) builder.timers[i] = if (disarms) 2 else 1
                else if (builder.timers[i] == 1 && disarms) builder.timers[i] = 2
            }
            events.forEach { event ->
                if (event in endEvents) builder.ends += event
                consumersOf(event).forEach { consumer ->
                    val join = consumer.policy?.takeIf { it.joinGroups.isNotEmpty() }
                    if (join != null) {
                        reasons.add("join", "`and` join not explored, in ${join.command}", join.sourceRef.line)
                        return@forEach
                    }
                    repeat(if (semantics.delivery == Delivery.AT_LEAST_ONCE) 2 else 1) { builder.pending += Pend(event, consumer.id) }
                }
            }
        }

        /** A `timer at Aggregate.field` is armed once the member holding the field exists, and never again (spec:dsl-kotlin/flow-explorer#fx-g7). */
        private fun armAt(builder: Builder) {
            timerDefs.forEachIndexed { i, timer ->
                val index = timer.at?.substringBefore('.')?.let { indexOf[it] } ?: return@forEachIndexed
                if (builder.timers[i] == 0 && builder.members[index].any { it != NONE }) builder.timers[i] = 1
            }
        }

        // ---- the EventFlow graph ids a step crosses

        private val flowIdsCache = HashMap<List<Any?>, Pair<List<String>, List<String>>>()

        /** [runs] are the commands the step ran, [emittedRuns] the ones whose events it emits. */
        private fun flowIds(command: String?, trigger: String?, runs: List<SequenceRun>, emittedRuns: List<SequenceRun>, policy: ZflPolicy?): Pair<List<String>, List<String>> =
            flowIdsCache.getOrPut(listOf(command, trigger, runs, emittedRuns, policy?.sourceRef?.line)) { computeFlowIds(command, trigger, runs, emittedRuns, policy) }

        private fun computeFlowIds(command: String?, trigger: String?, runs: List<SequenceRun>, emittedRuns: List<SequenceRun>, policy: ZflPolicy?): Pair<List<String>, List<String>> {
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
            val ran = runs.map { it.command }.distinct().ifEmpty { listOfNotNull(command) }
            ran.forEach { node("command:$it") }
            ran.forEachIndexed { i, caller -> ran.drop(i + 1).forEach { callee -> edge("command:$caller", "command:$callee") } }
            emittedRuns.forEach { run ->
                (run.events + run.responses).distinct().forEach { event ->
                    val outcome = node("event:$event")
                    val readModel = node("readModel:$event")
                    edge("command:${run.command}", outcome)
                    edge("command:${run.command}", readModel)
                    edge(readModel, outcome)
                }
            }
            return nodes.toList() to edges.toList()
        }
    }

    companion object {
        const val NONE = "none"
    }
}
