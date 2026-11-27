package io.zenwave360.language.zfl.explore

import io.zenwave360.language.eventflow.view.FlowGraph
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
        private val runner = ZflSequencePaths(flow, semantics.callDepth, silentOutcomes = true)
        private val graph: FlowGraph = ZflToFlowGraphTransformer().transform(ZflSemanticModel(listOf(flow), emptyMap(), emptyMap()))
        private val graphNodes: Set<String> = graph.nodes.map { it.id }.toSet()
        private val graphEdges: Map<Pair<String, String>, List<String>> = graph.edges.groupBy({ it.source to it.target }, { it.id })
        private val endEvents: Set<String> = flow.end.endOutcomes.values.flatten().toSet()
        private val outcomes = mutableMapOf<Pair<String, String?>, List<SequenceRunOutcome>>()
        private val consumerCache = mutableMapOf<String, List<String>>()
        private val timerLabels: List<String> = flow.timers.map { it.command + (it.after?.let { event -> " after $event" } ?: it.at?.let { at -> " at $at" }.orEmpty()) }
        private val cyclic: Set<String> by lazy { commandsInCycles() }
        private val legacyTime = Regex("""\bafter\s+(\w+)(\s+and\s+not\s+.+)?$""")

        fun explore(): ZflExploration {
            val notes = buildList {
                if (inferred) add("No view: the members are the aggregates with a lifecycle that the commands change, ${names.joinToString().ifEmpty { "none" }}.")
                flow.view?.members?.filter { it.aggregate !in indexOf }?.forEach { add("${it.aggregate} has no lifecycle in the ZDLs: not tracked.") }
            }
            val starts = flow.starts.map { exploreStart(it) }
            return ZflExploration(flow.name, flow.view?.name, names, semantics.differences(), starts, notes)
        }

        // ---- the state

        private data class Pend(val event: String, val command: String)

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
                append('#').append(pending.joinToString(",") { it.event + ">" + it.command })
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

        private val pendingOrder = compareBy<Pend>({ lineOfConsumer(it) }, { it.event }, { it.command })

        private fun lineOfConsumer(p: Pend): Int =
            flow.policies.firstOrNull { it.command == p.command && p.event in it.triggers }?.sourceRef?.line
                ?: flow.commands.firstOrNull { it.name == p.command }?.sourceRef?.line ?: 0

        private fun render(state: List<String>, member: Tracked): String =
            if (member.member.many) state.sorted().joinToString(", ", "[", "]").takeIf { state.isNotEmpty() } ?: NONE
            else state.single()

        private fun members(s: St): Map<String, String> = names.indices.associate { names[it] to render(s.members[it], tracked[it]) }

        // ---- reading the flow

        private fun consumersOf(event: String): List<String> = consumerCache.getOrPut(event) {
            runner.consumers(event).distinct().filterNot { command -> flow.timers.any { it.after == event && it.command == command } }
        }

        private fun outcomesOf(command: String, trigger: String?) = outcomes.getOrPut(command to trigger) { runner.runOutcomes(command, trigger) }

        private fun policyOf(command: String, trigger: String?): ZflPolicy? =
            flow.policies.firstOrNull { it.command == command && trigger != null && trigger in it.triggers && !it.fromTimerBlock }
                ?: flow.policies.firstOrNull { it.command == command && trigger != null && trigger in it.triggers }

        private fun lineOfCommand(command: String): Int? =
            flow.commands.firstOrNull { it.name == command }?.let { it.occurrences.firstOrNull()?.sourceRef?.line ?: it.sourceRef.line }

        private fun joinPolicy(event: String, command: String): ZflPolicy? {
            val policies = flow.policies.filter { it.command == command && event in it.triggers && !it.fromTimerBlock }
            return policies.firstOrNull { it.joinGroups.isNotEmpty() }?.takeIf { policies.all { p -> p.joinGroups.isNotEmpty() } }
        }

        private fun asyncCalls(command: String): List<Int?> {
            fun scan(steps: List<ZflActionStep>): List<ZflCallStep> = steps.filterIsInstance<ZflCallStep>().flatMap { call ->
                listOfNotNull(call.takeIf { it.async }) + call.handlers.flatMap { handler -> handler.chainedCall?.let { scan(listOf(it)) }.orEmpty() }
            }
            val flowCommand = flow.commands.firstOrNull { it.name == command } ?: return emptyList()
            return (scan(flowCommand.steps) + flowCommand.occurrences.flatMap { scan(it.steps) }).distinct()
                .map { it.sourceRef?.line ?: lineOfCommand(command) }
        }

        /** The commands that can run again through the policies and timers of the flow (spec:dsl-kotlin/flow-explorer#fx-s9). */
        private fun commandsInCycles(): Set<String> {
            val successors: Map<String, Set<String>> = flow.commands.associate { command ->
                val triggers = flow.policies.filter { it.command == command.name }.flatMap { it.triggers }.distinct().ifEmpty { listOf(null) }
                command.name to triggers.flatMap { trigger -> runner.runOutcomes(command.name, trigger) }.flatMap { outcome ->
                    outcome.events.flatMap { runner.consumers(it) } + outcome.runs.drop(1).map { it.command }
                }.toSet()
            }
            return successors.keys.filter { start ->
                val seen = mutableSetOf<String>()
                val queue = ArrayDeque(successors[start].orEmpty())
                while (queue.isNotEmpty()) {
                    val next = queue.removeFirst()
                    if (next == start) return@filter true
                    if (seen.add(next)) queue += successors[next].orEmpty()
                }
                false
            }.toSet()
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
                expanded[from] = true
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
                        } else if (!seenSteps.add("$from>$to>${successor.signature}")) continue
                        seenSteps += "$from>$to>${successor.signature}"
                        steps += successor.step.copy(from = idOf(from), to = idOf(to))
                    }
                    if (cut) break
                }
            }
            if (cut) reasons.add("stateCap", "stopped at ${semantics.stateCap} states", null)

            val exploredStates = states.mapIndexed { i, s ->
                ZflExploredState(
                    idOf(i), members(s), s.pending.map { ZflPendingDelivery(it.event, it.command) },
                    s.timers.withIndex().filter { it.value == 1 }.map { timerLabels[it.index] }, s.ends, atRest(s), expanded[i],
                )
            }
            val startStep = ZflExploredStep(
                "s0", "s0", ZflStepKind.START, null, start.name, start.sourceRef.line, listOf(start.name), emptyList(), emptyMap(),
                listOf("event:${start.name}").filter { it in graphNodes }, graphEdges["event:${start.name}" to "event:${start.name}"].orEmpty(),
            )
            val incomplete = reasons.all.values.toList()
            val draft = ZflStartExploration(
                start.name, start.sourceRef.line, ZflExplorationResult.INCOMPLETE, incomplete, exploredStates, steps, cut, emptyList(),
                checks.isNotEmpty(), startStep, reachedBy,
            )
            val findings = checks.flatMap { it.check(draft) }.map { ZflExplorationFinding(it.check, it.message, it.line, draft.traceTo(it.state)) }
            val result = when {
                incomplete.isNotEmpty() -> ZflExplorationResult.INCOMPLETE
                checks.isEmpty() -> ZflExplorationResult.EXPLORED
                findings.isEmpty() -> ZflExplorationResult.OK
                else -> ZflExplorationResult.VIOLATIONS
            }
            return draft.copy(result = result, findings = findings)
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
            val builder = Builder(St(members, emptyList(), flow.timers.map { 0 }, emptyList(), emptyList()))
            emit(builder, listOf(start.name), reasons)
            armAt(builder)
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

        private class Branch(val members: List<List<String>>, val assumed: List<String>)

        private fun successors(s: St, action: Action, reasons: Reasons): List<Successor> {
            val (command, trigger, kind, line) = when (action) {
                is Action.Deliver -> Quad(action.delivery.command, action.delivery.event, ZflStepKind.DELIVERY, policyOf(action.delivery.command, action.delivery.event)?.sourceRef?.line ?: lineOfCommand(action.delivery.command))
                is Action.Fire -> flow.timers[action.timer].let { Quad(it.command, it.after, ZflStepKind.TIMER, it.sourceRef.line) }
            }
            val base = Builder(s)
            when (action) {
                is Action.Deliver -> base.pending.remove(action.delivery)
                is Action.Fire -> base.timers[action.timer] = 2
            }
            val dropped = command in cyclic && (s.counts.toMap()[command] ?: 0) >= semantics.retryBound
            if (dropped) {
                val state = base.also { armAt(it) }.build()
                val step = step(kind, command, trigger, line, emptyList(), listOf("retryBound: $command not run again, it ran ${semantics.retryBound} times in a cycle"), s, state, emptyList(), action)
                return listOf(Successor(state, step, step.signature()))
            }
            if (command in cyclic) base.counts[command] = (base.counts[command] ?: 0) + 1
            val options = outcomesOf(command, trigger).ifEmpty { listOf(SequenceRunOutcome(emptyList(), emptyList())) }
            val result = mutableListOf<Successor>()
            options.forEach { option ->
                option.runs.forEach { run -> asyncCalls(run.command).forEach { reasons.add("asyncCall", "async call not explored, in ${run.command}", it) } }
                applyRuns(base.members, option.runs, reasons).forEach { branch ->
                    val builder = Builder(base.build())
                    builder.members.indices.forEach { builder.members[it] = branch.members[it] }
                    val silent = option.runs.firstOrNull()?.let { run -> silentTop(run, branch) } == true
                    val emits = if (silent) emptyList() else option.events
                    emit(builder, emits, reasons)
                    armAt(builder)
                    val state = builder.build()
                    val step = step(kind, command, trigger, line, emits, branch.assumed, s, state, option.runs, action)
                    result += Successor(state, step, step.signature())
                }
            }
            return result
        }

        private data class Quad(val command: String, val trigger: String?, val kind: ZflStepKind, val line: Int?)

        private fun ZflExploredStep.signature() = listOf(kind, command, trigger, emits, assumed, diff, flowNodes).joinToString("|")

        /** The first run of a step was silent: it carries the assumption that names it. */
        private fun silentTop(run: SequenceRun, branch: Branch) =
            branch.assumed.any { it.startsWith("outsideFrom: ${run.command} ") || it.startsWith("createWhenExists: ${run.command} ") }

        private fun step(
            kind: ZflStepKind, command: String, trigger: String?, line: Int?, emits: List<String>, assumed: List<String>,
            from: St, to: St, runs: List<SequenceRun>, action: Action,
        ): ZflExploredStep {
            val diff = names.indices.filter { from.members[it] != to.members[it] }
                .associate { names[it] to render(from.members[it], tracked[it]) + "→" + render(to.members[it], tracked[it]) }
            val (nodes, edges) = flowIds(command, trigger, runs, action)
            return ZflExploredStep("", "", kind, command, trigger, line, emits, assumed.distinct(), diff, nodes, edges)
        }

        // ---- lifecycle effects

        private fun applyRuns(members: List<List<String>>, runs: List<SequenceRun>, reasons: Reasons): List<Branch> {
            var branches = listOf(Branch(members, emptyList()))
            for ((index, run) in runs.withIndex()) {
                branches = branches.flatMap { applyRun(it, run) }.distinctBy { it.members.toString() + it.assumed }
                // a command outside its `from` does nothing, and neither do the calls it would have made
                if (index == 0 && branches.all { silentTop(run, it) }) break
            }
            return branches
        }

        private class Target(val state: String, val assumption: String?)

        private fun applyRun(branch: Branch, run: SequenceRun): List<Branch> {
            val (member, transitions) = lifecycles.transitions(run.command) ?: return listOf(branch)
            val index = indexOf[member.member.aggregate] ?: return listOf(branch)
            val name = member.member.aggregate
            val current = branch.members[index]
            fun with(state: List<String>, assumption: List<String>) =
                Branch(branch.members.toMutableList().also { it[index] = state }, branch.assumed + assumption)

            if (!member.member.many) {
                val state = current.single()
                val targets = targetsFor(state, transitions, run, member, name, allowOverwrite = true)
                if (targets == null) {
                    val creatingOnly = transitions.all { it.creating }
                    val label = if (creatingOnly) "createWhenExists" else "outsideFrom"
                    return listOf(with(current, listOf("$label: ${run.command} on $name in $state; no state change, no event")))
                }
                return targets.map { with(listOf(it.state), listOfNotNull(it.assumption)) }
            }

            // a `[]` member: a creating row adds an instance, any other applies to every instance in one of its `from` states
            val created = if (transitions.any { it.creating }) targetsFor(NONE, transitions, run, member, name, allowOverwrite = false) else null
            val moved = current.map { targetsFor(it, transitions, run, member, name, allowOverwrite = false) }
            if (created == null && moved.all { it == null }) {
                val where = current.sorted().joinToString(", ").ifEmpty { NONE }
                return listOf(with(current, listOf("outsideFrom: ${run.command} on a $name in $where; no state change, no event")))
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
                flow.timers.forEachIndexed { i, timer ->
                    if (timer.after == event && builder.timers[i] == 0) builder.timers[i] = 1
                    else if (event in timer.unless && builder.timers[i] == 1) builder.timers[i] = 2
                }
                consumersOf(event).forEach { command ->
                    val join = joinPolicy(event, command)
                    if (join != null) {
                        reasons.add("join", "`and` join not explored, in ${join.command}", join.sourceRef.line)
                        return@forEach
                    }
                    if (semantics.legacyTime == LegacyTime.AFTER_PATTERN) {
                        policyOf(command, event)?.takeIf { !it.fromTimerBlock && it.timer?.let(legacyTime::containsMatchIn) == true }?.let {
                            reasons.add("legacyTime", "@time(\"${it.timer}\") reads as a timer after an event, not explored", it.sourceRef.line)
                        }
                    }
                    repeat(if (semantics.delivery == Delivery.AT_LEAST_ONCE) 2 else 1) { builder.pending += Pend(event, command) }
                }
            }
        }

        /** A `timer at Aggregate.field` is armed once the member holding the field exists, and never again (spec:dsl-kotlin/flow-explorer#fx-g7). */
        private fun armAt(builder: Builder) {
            flow.timers.forEachIndexed { i, timer ->
                val index = timer.at?.substringBefore('.')?.let { indexOf[it] } ?: return@forEachIndexed
                if (builder.timers[i] == 0 && builder.members[index].any { it != NONE }) builder.timers[i] = 1
            }
        }

        // ---- the EventFlow graph ids a step crosses

        private fun flowIds(command: String, trigger: String?, runs: List<SequenceRun>, action: Action): Pair<List<String>, List<String>> {
            val nodes = linkedSetOf<String>()
            val edges = linkedSetOf<String>()
            fun node(id: String) = id.takeIf { it in graphNodes }?.also { nodes += it }
            fun edge(source: String?, target: String?) {
                if (source != null && target != null) edges += graphEdges[source to target].orEmpty()
            }
            val triggerNode = trigger?.let { node("event:$it") }
            val policy = trigger?.let { event ->
                when (action) {
                    is Action.Fire -> flow.policies.firstOrNull { it.fromTimerBlock && it.command == command && event in it.triggers }
                    is Action.Deliver -> policyOf(command, event)
                }
            }
            val policyNode = policy?.let { node(flowPolicyNodeId(it)) }
            val commandNode = node("command:$command")
            if (policyNode != null) {
                edge(triggerNode, policyNode)
                edge(policyNode, commandNode)
            } else edge(triggerNode, commandNode)
            val ran = runs.map { it.command }.distinct().ifEmpty { listOf(command) }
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
