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
) {

    fun explore(model: ZflSemanticModel, zdls: Map<String, ZdlModel>): List<ZflExploration> = model.flows.map { explore(it, zdls) }

    fun explore(flow: ZflFlow, zdls: Map<String, ZdlModel>): ZflExploration = FlowRun(semantics, checks, flow, zdls).explore()

    private class FlowRun(val semantics: Semantics, val checks: List<ZflExplorationCheck>, val flow: ZflFlow, zdls: Map<String, ZdlModel>) {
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

        fun explore(): ZflExploration {
            val notes = buildList {
                if (inferred) add("No view: the members are the aggregates with a lifecycle that the commands change, ${names.joinToString().ifEmpty { "none" }}.")
                flow.view?.members?.filter { it.aggregate !in indexOf }?.forEach { add("${it.aggregate} has no lifecycle in the ZDLs: not tracked.") }
                add("A command with several possible target states moves every instance of a [] member to the same one.")
            }
            val starts = flow.starts.map { exploreStart(it) }
            return ZflExploration(flow.name, flow.view?.name, names, semantics.differences(), starts, notes)
        }

        // ---- the state

        private data class Pend(val event: String, val consumer: Int)

        /** timers: 0 idle, 1 armed, 2 spent (fired, or disarmed by an `unless` event): a timer fires at most once. */
        private class St(
            val members: List<List<String>>,
            val pending: List<Pend>,
            val timers: List<Int>,
            val ends: List<String>,
            val counts: List<Pair<String, Int>>,
        ) {
            val key: String = buildString {
                members.forEach { append(it.joinToString(",")).append('|') }
                append('#').append(pending.joinToString(",") { it.event + ">" + it.consumer })
                append('#').append(timers.joinToString(""))
                append('#').append(ends.joinToString(","))
                append('#').append(counts.joinToString(",") { it.first + "=" + it.second })
            }
        }

        private class Builder(s: St) {
            val members = s.members.map { it.toList() }.toMutableList()
            val pending = s.pending.toMutableList()
            val timers = s.timers.toMutableList()
            val ends = s.ends.toMutableSet()
            val counts = s.counts.toMap().toMutableMap()
        }

        private fun Builder.build(): St = St(
            members.map { it }, pending.sortedWith(pendingOrder), timers.toList(), ends.sorted(),
            counts.entries.sortedBy { it.key }.map { it.key to it.value },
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
            states += startState
            ids[startState.key] = 0
            expanded += false
            var next = 0
            while (next < states.size && !cut) {
                val from = next++
                val s = states[from]
                for (action in actions(s)) {
                    for (successor in successors(s, action, reasons)) {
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
                        } else if (seenSteps.contains("$from>$to>${successor.signature}")) continue
                        seenSteps += "$from>$to>${successor.signature}"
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
                )
            }
            val draft = ZflStartExploration(
                start.name, start.sourceRef.line, ZflExplorationResult.INCOMPLETE, incomplete, plain, steps, cut, emptyList(),
                checks.isNotEmpty(), startStep, reachedBy,
            )
            val findings = checks.flatMap { it.check(draft) }.map { ZflExplorationFinding(it.check, it.message, it.line, draft.traceTo(it.state)) }
            val result = when {
                incomplete.isNotEmpty() -> ZflExplorationResult.INCOMPLETE
                checks.isEmpty() -> ZflExplorationResult.EXPLORED
                findings.isEmpty() -> ZflExplorationResult.OK
                else -> ZflExplorationResult.VIOLATIONS
            }
            // the verdict is a property of a state at rest: a finding anchored on any other state is not a bad state at rest
            val bad = findings.map { it.trace.last().state }.toSet()
            val judged = if (checks.isEmpty()) plain else plain.map { if (it.atRest) it.copy(verdict = if (it.id in bad) "bad" else "good") else it }
            return draft.copy(result = result, findings = findings, states = judged)
        }

        private fun atRest(s: St) = s.pending.isEmpty() && s.timers.none { it == 1 }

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
        }

        private fun actions(s: St): List<Action> =
            s.pending.distinct().map { Action.Deliver(it) } + s.timers.withIndex().filter { it.value == 1 }.map { Action.Fire(it.index) }

        private class Successor(val state: St, val step: ZflExploredStep, val signature: String)

        /** [silent] are the runs of the step that did nothing, outside the `from` of their rows. */
        private class Branch(val members: List<List<String>>, val assumed: List<String>, val silent: Set<Int> = emptySet())

        private fun successors(s: St, action: Action, reasons: Reasons): List<Successor> {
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
                }
            }
            val command = consumer?.command
            var options: List<SequenceRunOutcome> =
                if (consumer != null) outcomesOf(consumer, trigger, reasons).ifEmpty { listOf(SequenceRunOutcome(emptyList(), emptyList())) }
                else listOf(SequenceRunOutcome(emptyList(), listOfNotNull((action as Action.Fire).let { timerDefs[it.timer].startEvent })))

            // a command in a cycle runs `retryBound` times; past it only outcomes that leave the cycle run (spec:dsl-kotlin/flow-explorer#fx-s9)
            val ring = command?.let { cycleOf(it) }.orEmpty()
            if (command != null && ring.isNotEmpty()) {
                val ran = base.counts[command] ?: 0
                if (ran >= semantics.retryBound) {
                    options = options.filter { option -> leaves(option, ring) }
                    if (options.isEmpty()) {
                        reasons.add("retryBound", "no outcome of $command leaves its cycle after ${semantics.retryBound} runs", lineOfCommand(command))
                        return emptyList()
                    }
                    ring.forEach { base.counts.remove(it) }
                } else base.counts[command] = ran + 1
            }
            val result = mutableListOf<Successor>()
            options.forEach { option ->
                option.runs.forEach { run -> asyncCalls(run.command).forEach { reasons.add("asyncCall", "async call not explored, in ${run.command}", it) } }
                applyRuns(base.members, option, reasons).forEach { branch ->
                    val builder = Builder(base.build())
                    builder.members.indices.forEach { builder.members[it] = branch.members[it] }
                    val emits = emitted(option, branch)
                    armAt(builder)
                    emit(builder, emits, reasons)
                    val state = builder.build()
                    val step = step(kind, command, timerLabel, trigger, line, emits, branch.assumed, s, state, option.runs, consumer)
                    result += Successor(state, step, step.signature())
                }
            }
            return result
        }

        /** An outcome leaves the cycle when nothing it emits or calls leads back into [ring]. */
        private fun leaves(option: SequenceRunOutcome, ring: Set<String>): Boolean =
            option.events.none { event -> runner.consumersOf(event).any { it.command in ring } } && option.runs.drop(1).none { it.command in ring }

        private fun ZflExploredStep.signature() = listOf(kind, command, timer, trigger, emits, assumed, diff, flowNodes).joinToString("|")

        /**
         * What a step emits: the events of every run that did its work, a callee's too, and the responses of the command itself.
         * A run that was silent drops what it would have emitted, what its callees emitted and what its callers went on to emit
         * (spec:dsl-kotlin/flow-explorer#fx-s6); a callee under a silent run does not run at all.
         */
        private fun emitted(option: SequenceRunOutcome, branch: Branch): List<String> {
            if (option.runs.isEmpty()) return option.events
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
            return option.runs.withIndex().filter { it.index !in dropped }
                .flatMap { (index, run) -> run.events + if (option.callers.getOrNull(index) == null) run.responses else emptyList() }.distinct()
        }

        /** A run is skipped when one of the runs that called it, at any depth, is silent. */
        private fun skipped(index: Int, option: SequenceRunOutcome, silent: Set<Int>): Boolean {
            var at = option.callers.getOrNull(index)
            while (at != null) {
                if (at in silent) return true
                at = option.callers.getOrNull(at)
            }
            return false
        }

        private fun step(
            kind: ZflStepKind, command: String?, timer: String?, trigger: String?, line: Int?, emits: List<String>, assumed: List<String>,
            from: St, to: St, runs: List<SequenceRun>, consumer: SequenceConsumer?,
        ): ZflExploredStep {
            val diff = names.indices.filter { from.members[it] != to.members[it] }
                .associate { names[it] to render(from.members[it], tracked[it]) + "→" + render(to.members[it], tracked[it]) }
            val (nodes, edges) = flowIds(command, trigger, runs, consumer?.policy)
            return ZflExploredStep("", "", kind, command, trigger, line, emits, assumed.distinct(), diff, nodes, edges, timer)
        }

        // ---- lifecycle effects

        private fun applyRuns(members: List<List<String>>, option: SequenceRunOutcome, reasons: Reasons): List<Branch> {
            var branches = listOf(Branch(members, emptyList()))
            option.runs.forEachIndexed { index, run ->
                branches = branches.flatMap { branch ->
                    // a command that a silent run called does not run
                    if (skipped(index, option, branch.silent)) listOf(branch) else applyRun(branch, run, index)
                }.distinctBy { it.members.toString() + it.assumed + it.silent }
            }
            return branches
        }

        private class Target(val state: String, val assumption: String?)

        private fun applyRun(branch: Branch, run: SequenceRun, runIndex: Int): List<Branch> {
            val (member, transitions) = lifecycles.transitions(run.command) ?: return listOf(branch)
            val index = indexOf[member.member.aggregate] ?: return listOf(branch)
            val name = member.member.aggregate
            val current = branch.members[index]
            fun with(state: List<String>, assumption: List<String>, silent: Boolean = false) =
                Branch(branch.members.toMutableList().also { it[index] = state }, branch.assumed + assumption, if (silent) branch.silent + runIndex else branch.silent)

            if (!member.member.many) {
                val state = current.single()
                val targets = targetsFor(state, transitions, run, member, name, allowOverwrite = true)
                if (targets == null) {
                    val label = if (transitions.all { it.creating }) "createWhenExists" else "outsideFrom"
                    return listOf(with(current, listOf("$label: ${run.command} on $name in $state; no state change, no event"), silent = true))
                }
                return targets.map { with(listOf(it.state), listOfNotNull(it.assumption)) }
            }

            // a `[]` member: a creating row adds an instance, any other applies to every instance in one of its `from` states
            val created = if (transitions.any { it.creating }) targetsFor(NONE, transitions, run, member, name, allowOverwrite = false) else null
            val moved = current.map { targetsFor(it, transitions, run, member, name, allowOverwrite = false) }
            if (created == null && moved.all { it == null }) {
                val where = current.sorted().joinToString(", ").ifEmpty { NONE }
                return listOf(with(current, listOf("outsideFrom: ${run.command} on a $name in $where; no state change, no event"), silent = true))
            }
            // one outcome for every instance that moves: the distinct states they can reach, each a branch
            val labels = (created.orEmpty() + moved.flatMap { it.orEmpty() }).map { it.state }.distinct()
            return labels.map { label ->
                fun pick(options: List<Target>) = options.firstOrNull { it.state == label } ?: options.first()
                val picked = listOfNotNull(created?.let(::pick)) + moved.mapNotNull { it?.let(::pick) }
                val instances = current.mapIndexed { i, state -> moved[i]?.let { pick(it).state } ?: state } + listOfNotNull(created?.let { pick(it).state })
                with(instances.sorted(), picked.mapNotNull { it.assumption })
            }
        }

        private fun applicable(row: ZdlTransition, state: String, allowOverwrite: Boolean) =
            if (row.creating) state == NONE || (allowOverwrite && semantics.createWhenExists == CreateWhenExists.OVERWRITE) else state in row.from

        /** The states a command can take [state] to, or null when no row applies (spec:dsl-kotlin/flow-explorer#fx-s5). */
        private fun targetsFor(state: String, transitions: List<ZdlTransition>, run: SequenceRun, member: Tracked, name: String, allowOverwrite: Boolean): List<Target>? {
            if (semantics.rowChaining == RowChaining.CHAINED) {
                var frontier = listOf(Target(state, null))
                var any = false
                transitions.forEach { row ->
                    frontier = frontier.flatMap { target ->
                        if (!applicable(row, target.state, allowOverwrite)) listOf(target)
                        else {
                            any = true
                            pick(target.state, listOf(row), run, member, name).map { Target(it.state, it.assumption ?: target.assumption) }
                        }
                    }
                }
                return if (any) frontier.distinctBy { it.state to it.assumption } else null
            }
            val rows = transitions.filter { applicable(it, state, allowOverwrite) }
            return if (rows.isEmpty()) null else pick(state, rows, run, member, name)
        }

        /**
         * The row whose `to` names a state the run matches wins; else the state the run's events name, as an assumption (only
         * with `targetState=rowThenName`); else every `to` stays possible, each a branch chosen without data.
         */
        private fun pick(start: String, rows: List<ZdlTransition>, run: SequenceRun, member: Tracked, name: String): List<Target> {
            val runNames = (listOfNotNull(run.outcome) + run.events + run.responses).map(::normalizedName)
            val candidates = rows.flatMap { it.to.ifEmpty { listOf(start) } }.distinct()
            if (candidates.size == 1) return listOf(Target(candidates.single(), null))
            val named = rows.filter { row -> row.to.any { nameMatches(it, runNames) } }
            if (named.isNotEmpty()) return named.flatMap { longestMatches(it.to, runNames) }.distinct().map { Target(it, null) }
            if (semantics.targetState == TargetState.ROW_THEN_NAME) {
                val byName = longestMatches(member.machine.states, runNames)
                if (byName.isNotEmpty()) {
                    return byName.map { Target(it, "namedByEvent: ${run.command} $name $start→$it, a state no row of ${run.command} names") }
                }
            }
            return candidates.map { Target(it, "open: ${run.command} $name $start→$it chosen without data") }
        }

        // ---- events and timers

        private fun emit(builder: Builder, events: List<String>, reasons: Reasons) {
            events.forEach { event ->
                if (event in endEvents) builder.ends += event
                timerDefs.forEachIndexed { i, timer ->
                    if (timer.after == event && builder.timers[i] == 0) builder.timers[i] = 1
                    else if (event in timer.unless && builder.timers[i] == 1) builder.timers[i] = 2
                }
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

        private fun flowIds(command: String?, trigger: String?, runs: List<SequenceRun>, policy: ZflPolicy?): Pair<List<String>, List<String>> {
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
            runs.forEach { run ->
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
