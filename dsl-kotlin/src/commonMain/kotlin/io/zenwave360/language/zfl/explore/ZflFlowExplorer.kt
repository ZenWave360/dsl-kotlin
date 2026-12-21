package io.zenwave360.language.zfl.explore

import io.zenwave360.language.eventflow.view.FlowGraph
import io.zenwave360.language.eventflow.view.SequenceAnswer
import io.zenwave360.language.eventflow.view.SequenceCallAnswers
import io.zenwave360.language.eventflow.view.SequenceConsumer
import io.zenwave360.language.eventflow.view.SequenceDecision
import io.zenwave360.language.eventflow.view.SequenceMark
import io.zenwave360.language.eventflow.view.SequenceNoop
import io.zenwave360.language.eventflow.view.SequenceRead
import io.zenwave360.language.eventflow.view.SequenceRun
import io.zenwave360.language.eventflow.view.SequenceRunOutcome
import io.zenwave360.language.eventflow.view.ZflSequencePaths
import io.zenwave360.language.eventflow.view.ZflToFlowGraphTransformer
import io.zenwave360.language.eventflow.view.flowPolicyNodeId
import io.zenwave360.language.eventflow.view.noopExits
import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.zdl.statemachine.ZdlCommandOutcome
import io.zenwave360.language.zdl.statemachine.ZdlTransition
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
        private val tracked: List<Tracked> = lifecycles.members.values.toList()
        private val names: List<String> = tracked.map { it.member.aggregate }
        private val indexOf: Map<String, Int> = names.withIndex().associate { it.value to it.index }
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
            val plans: List<Plan> by lazy { list.map { Plan(it) } }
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
        private val answers = DeclaredAnswers(flow)
        private val reachedNoops = mutableSetOf<Pair<String, SequenceNoop>>()
        /** The lines of the `on { … }` and `on rules(x)` that some step found holding, by command. */
        private val reachedConditions = mutableSetOf<Pair<String, Int?>>()
        /** The commands some step ran past their conditions. */
        private val passedCommands = mutableSetOf<String>()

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
            flow.commands.filter { it.name in ranCommands }.forEach { command ->
                val dead = linesAfterAsync(command.name)
                dead.forEach { (line, call) -> add(line, "the line after async call ${call.action} in ${command.name} never runs: the async call ends the step", "afterAsync:${command.name}|$line") }
                conditionedLines(command.name).filter { (line, _) -> command.name to line !in reachedConditions && dead.none { it.first == line } }.forEach { (line, text) ->
                    add(line ?: lineOfCommand(command.name), "$text in ${command.name} is never reached", "condition:${command.name}|$line")
                }
                val noops = noopsOf(command.name).filter { noop -> dead.none { it.first == noop.line } }
                noops.filter { command.name to it !in reachedNoops }.forEach {
                    add(it.line ?: lineOfCommand(command.name), "${noopText(it)} in ${command.name} is never reached", "noop:${command.name}|${it.line}|${it.condition.orEmpty()}")
                }
                if (command.name !in passedCommands && noops.all { it.condition != null } && noops.any { command.name to it in reachedNoops }) {
                    add(lineOfCommand(command.name), "${command.name} never does anything: its noop conditions hold in every state it is reached in", "noops:${command.name}")
                }
            }
            return found.sortedWith(compareBy({ it.line ?: 0 }, { it.subject.orEmpty() }))
        }

        private fun noopText(noop: SequenceNoop) = "noop" + noop.reason?.let { "(\"$it\")" }.orEmpty() + noop.condition?.let { " on $it" }.orEmpty()

        /** Every `noop` written in [command], those of its `on` lines included. */
        private fun noopsOf(command: String): List<SequenceNoop> =
            (linesOf(command).filterIsInstance<ZflNoopStep>().map { SequenceNoop(it.reason, it.condition?.text, it.line) } +
                callSteps(command).flatMap { it.handlers }.filter { it.signal?.noop == true }.map { SequenceNoop(it.signal?.noopReason, null, it.line) }).distinct()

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

        /** An event to deliver to a consumer or, with no [event], an `async call` of [caller] at [line] to run. */
        private data class Pend(val event: String?, val consumer: Int, val caller: String? = null, val line: Int? = null)

        /** What a run did to a [member], by index: each of the [moves] of one row, from the state it found to the one it left; from null for a new instance. */
        private data class Change(val run: Int, val member: Int, val moves: List<Pair<String?, String>>)

        /**
         * The rest of a command, to go on in a later step: the next row of the run [owner], whose rows chain
         * (spec:dsl-kotlin/flow-explorer#fx-g9; the [member] it changes and the rows [used] already), or what follows a stale read
         * (spec:dsl-kotlin/flow-explorer#fx-s17; no [member]). It keeps the outcome and the operation [op] of its [Plan] that stopped.
         * [fork] is the operation, and the run it is of, up to where the outcomes that agree with this one are all still possible:
         * a condition not evaluated yet, or the end of the read. [silent] and [noops] are the runs that did nothing, [muted] the ones that only answered, [done] the ones
         * that already emitted their events (each command emits at the step of its own last row). [changes] are the ones a `noop` may
         * still undo, in order, and [held] the runs that finished and emit nothing until then (spec:dsl-kotlin/flow-explorer#fx-r16).
         */
        private class Cont(
            val member: Int?, val command: String, val consumer: SequenceConsumer?, val trigger: String?, val option: Int, val op: Int, val owner: Int,
            val fork: Pair<Int, Int>?, val line: Int?, val used: List<String>, val silent: Set<Int>, val muted: Set<Int>, val noops: Set<Int>, val done: Set<Int>,
            val reads: Map<Pair<Int, Int>, List<String>?>, val leaving: Boolean,
            /** The command whose `async call` runs this one, if one does. */
            val caller: String?,
            val changes: List<Change>,
            val held: Set<Int>,
        ) {
            /** What tells two continuations apart, built once: a state key and the order of continuations use it for every successor. */
            val key: String = "$member:$command:${consumer?.id}:$trigger:$option:$op:$owner:$fork:$line:$used:${silent.sorted()}:${muted.sorted()}:${noops.sorted()}:${done.sorted()}:" +
                reads.entries.sortedWith(compareBy({ it.key.first }, { it.key.second })).joinToString(",") { "${it.key}=${it.value}" } + ":$leaving:$caller" + (if (changes.isEmpty() && held.isEmpty()) "" else ":$changes:${held.sorted()}")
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

        private fun lineOfConsumer(p: Pend): Int = known[p.consumer]?.let { it.policy?.sourceRef?.line ?: lineOfCommand(it.command) } ?: 0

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
            if (found.depthCut) reasons.add("callDepth", "calls deeper than ${semantics.callDepth} not followed, in ${consumer.command}", lineOfCommand(consumer.command))
            if (found.outcomesCut) reasons.add("outcomes", "the outcomes of ${consumer.command} were cut at ${semantics.stateCap}", lineOfCommand(consumer.command))
            return if (found.list.isEmpty()) noOutcome else found
        }

        private val commandLines: Map<String, Int> by lazy { flow.commands.asReversed().associate { it.name to (it.occurrences.firstOrNull()?.sourceRef?.line ?: it.sourceRef.line) } }

        private fun lineOfCommand(command: String): Int? = commandLines[command]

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
                        blocked += ZflBlockedDelivery(idOf(from), command, ring.sortedWith(compareBy({ lineOfCommand(it) ?: 0 }, { it })), ring.mapNotNull { lineOfCommand(it) }.minOrNull())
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

        /** An outcome as text, the same for a state that goes on with it and for the step that chose it. */
        private fun outcomeText(option: SequenceRunOutcome): String = option.runs.joinToString(" → ") { run ->
            run.command + run.outcome?.let { " [$it]" }.orEmpty() + (run.events + run.responses).takeIf { it.isNotEmpty() }?.joinToString(", ", " (", ")").orEmpty()
        }

        private fun chosen(cont: Cont, s: St): ZflChosenOutcome {
            val plan = cont.consumer?.let { outcomes[it.id to cont.trigger]?.plans?.getOrNull(cont.option) }
            val option = plan?.option
            val text = plan?.text.orEmpty()
            return ZflChosenOutcome(
                cont.command, cont.option, text, cont.trigger, cont.line, cont.caller, cont.op, cont.used.map { it.substringAfterLast('.').toIntOrNull() ?: 0 },
                option?.let { o -> cont.silent.sorted().map { o.runs[it].command } }.orEmpty(),
                cont.changes.groupBy { it.member }.entries.sortedBy { it.key }.associate { (member, changes) -> names[member] to render(setBack(s.members[member], changes), tracked[member]) }
                    .filter { (name, state) -> state != render(s.members[indexOf.getValue(name)], tracked[indexOf.getValue(name)]) },
                cont.reads.entries.sortedWith(compareBy({ it.key.first }, { it.key.second })).map { (key, states) ->
                    ZflStaleRead(option?.runs?.get(key.first)?.command ?: cont.command, names[key.second], states?.let { render(it, tracked[key.second]) })
                },
                option?.let { o -> cont.held.sorted().map { o.runs[it].command } }.orEmpty(),
                option?.let { o -> cont.changes.map { change -> "${o.runs[change.run].command}: ${names[change.member]} ${change.moves.joinToString(", ") { (from, to) -> "${from ?: NONE}→$to" }}" } }.orEmpty(),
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
            return listOf(true, false).map { ruleNote(rule, it) }.all { branch ->
                coversEveryBranch(choices.filter { choice -> choice.none { it != branch && ruleOf(it) == rule } }.map { it - branch }.distinct())
            }
        }

        private fun ruleNote(rule: String, holds: Boolean) = "rules($rule)" + if (holds) " holds" else " does not hold"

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
                ZflStepKind.DELIVERY, null, null, event, join.policy.sourceRef.line, emptyList(), Branch(s.members, emptyList()), s.members, state.members, emptyList(), emptyList(), join.policy,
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
            val members: List<List<String>>, val rules: List<Pair<String, Boolean>>, val cont: Cont?, val events: List<String>, val ran: List<SequenceRun>,
            val step: ZflExploredStep, val signature: Signature, val choice: ZflStepChoice?,
        )

        /** [late] and [leaving] are what an effect needs to know of the timers and the retry counters. */
        private data class EffectKey(val members: List<List<String>>, val rules: List<Pair<String, Boolean>>, val action: Action, val late: Boolean, val leaving: Boolean)

        /** The effects of one start, as its timers are its own. */
        private val effects = HashMap<EffectKey, List<Effect>>()

        /** The successor [effect] makes of the state that [base] is left with once the action is taken from it. */
        private fun put(effect: Effect, base: Builder): Successor {
            val builder = base.copy()
            builder.members = effect.members
            builder.rules = effect.rules
            if (effect.cont != null) builder.conts = (builder.conts + effect.cont).sortedBy { it.key }
            armAt(builder)
            emit(builder, effect.events, base.timers)
            effect.ran.forEach { send(builder, it) }
            return Successor(builder.build(), effect.step, effect.signature, effect.choice)
        }

        private inner class Plan(val option: SequenceRunOutcome) {
            val ops: List<OutcomeOp> = operationsOf(option)
            val text: String by lazy { outcomeText(option) }

            /**
             * What the outcome is up to [fork]: the same for the outcomes that only differ from there on. What a run emits is part of it
             * once the run has moved its member, as it chose the state.
             */
            fun prefix(fork: Pair<Int, Int>): String = ops.take(fork.first).joinToString(";") { op ->
                when (op) {
                    is OutcomeOp.Enter -> if ((op.run == fork.second || isUnder(fork.second, op.run, option)) && !movedBefore(op.run, fork.first)) "open ${option.runs[op.run].command}" else option.runs[op.run].toString()
                    is OutcomeOp.Move -> "move ${op.run}"
                    is OutcomeOp.Mark -> op.mark.toString()
                }
            }

            private fun movedBefore(run: Int, end: Int) = lifecycles.transitions(option.runs[run].command) != null && ops.take(end).any { it is OutcomeOp.Move && it.run == run }

            /** Whether this outcome is one where a run that moved its member before [pause], where it stopped for its next row, did nothing. */
            fun contradicts(pause: Pause): Boolean = pause.member != null && option.marks.any { mark ->
                mark is SequenceAnswer && mark.silent && (mark.callee == pause.owner || isUnder(pause.owner, mark.callee, option) && movedBefore(mark.callee, pause.op))
            }

            /** The first condition or read after [op], with its run: where the outcomes that agree so far part. */
            fun forkAfter(op: Int): Pair<Int, Int>? = (op + 1 until ops.size).firstOrNull { ops[it] is OutcomeOp.Mark }?.let { it to ops[it].run }
        }

        /** A step that stopped at the operation [op], of the run [owner]: at a row another one follows ([member], [used]), or at a stale read. */
        private class Pause(val op: Int, val owner: Int, val member: Int?, val used: List<String>)

        /** [silent] are the runs of the step that did nothing, outside the `from` of their rows; [pause] is where the step stopped. */
        private data class Branch(
            val members: List<List<String>>, val assumed: List<String>, val silent: Set<Int> = emptySet(), val found: List<ZflStepFinding> = emptyList(),
            val pause: Pause? = null,
            /** The runs that ended in a `noop`. */
            val noops: Set<Int> = emptySet(),
            val rules: Map<String, Boolean> = emptyMap(),
            /** What a run read in a step of its own, by run and member; null for a member whose call failed, which was not read. */
            val reads: Map<Pair<Int, Int>, List<String>?> = emptyMap(),
            /** The runs that started, in this step or before. */
            val entered: Set<Int> = emptySet(),
            /** The silent runs no outcome has an answer for: their callers emit nothing and go no further. */
            val unanswered: Set<Int> = emptySet(),
            /** The runs that answered the member of a `call … returns` as it is and did nothing else ([DeclaredAnswer.MEMBER]). */
            val muted: Set<Int> = emptySet(),
            /** For each run that found a state its method declares rejections for, by its place, that state and the rejection, how well the branch is what it declares. */
            val declared: Map<String, DeclaredAnswer> = emptyMap(),
            /** The rows taken, with the run that took each. */
            val rows: List<Pair<Int, String>> = emptyList(),
            /** What the runs changed in this step, in order, and in the steps [before] it: what a `noop` undoes. */
            val changes: List<Change> = emptyList(),
            val before: List<Change> = emptyList(),
            /** The runs that finished in a step before and whose events wait for the end of the command. */
            val held: Set<Int> = emptySet(),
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
            var late = false
            var caller: String? = null
            when (action) {
                is Action.Deliver -> {
                    consumer = known.getValue(action.delivery.consumer)
                    trigger = action.delivery.event
                    kind = if (trigger != null) ZflStepKind.DELIVERY else ZflStepKind.ASYNC_CALL
                    line = action.delivery.line ?: consumer.policy?.sourceRef?.line ?: lineOfCommand(consumer.command)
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
                val branches = asDeclared(options.flatMap { (optionIndex, _) -> run(initial, all.plans[optionIndex], line, reasons, 0).map { optionIndex to it } })
                branches.filter { (optionIndex, _) -> !leaving || leaves(all.list[optionIndex], ring) }.map { (optionIndex, branch) ->
                    reached(all.plans[optionIndex], branch)
                    effect(s, branch, all.plans, optionIndex, consumer, trigger, kind, command, timerLabel, line, emptySet(), 0, leaving, caller)
                }
            }
            if (leaving && made.isEmpty()) blocked(consumer!!.command, ring, reasons)
            return telling(made.map { put(it, base) })
        }

        private fun blocked(command: String, ring: Set<String>, reasons: Reasons) {
            reasons.add("retryBound", "no outcome of $command leaves its cycle after ${semantics.retryBound} runs", lineOfCommand(command))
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
            val rules = if (semantics.ruleChoice == RuleChoice.PER_TRACE) (from.rules.toMap() + branch.rules).toList().sortedBy { it.first } else from.rules
            val pause = branch.pause
            val fork = pause?.let { if (it.member == null) it.op + 1 to it.owner else plan.forkAfter(it.op) }
            // the first of the outcomes that agree so far stands for all of them
            val shared = if (fork == null) optionIndex else plan.prefix(fork).let { prefix -> plans.indexOfFirst { it.prefix(fork) == prefix } }
            val undoing = if (pause == null) emptySet() else mayUndo(plans, shared, consumer, trigger, pause, fork)
            fun undoable(run: Int) = undoing.any { isOwn(run, it, option) }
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
            val unconsumed = finishing.flatMap { unconsumedEvents(option.runs[it].command, option.runs[it].events, lineOfRun(it, option, line)) }
            val found = branch.found + calleeFindings(option, branch) + unconsumed
            val resumed = if (firstOp > 0) listOf(plan.ops[firstOp - 1].run) else emptyList()
            val started = plan.ops.subList(firstOp, pause?.let { maxOf(firstOp, it.op + 1) } ?: plan.ops.size).filterIsInstance<OutcomeOp.Enter>().map { it.run }
            val ran = (resumed + started).distinct().filter { !skipped(it, option, branch) }.map { option.runs[it] }
            val idRuns = if (pause == null && firstOp == 0 && branch.noops.isEmpty() && branch.muted.isEmpty() && branch.silent.none { option.callers.getOrNull(it) != null }) option.runs else finishing.map { option.runs[it] }
            val step = step(
                kind, command, timerLabel, if (kind == ZflStepKind.CONTINUATION) null else trigger, line, events, branch, from.members, branch.members, ran, idRuns, consumer?.policy?.takeIf { caller == null }, found,
                if (0 in branch.noops) option.runs[0].noop else null, caller,
            )
            return Effect(branch.members, rules, cont, events, finishing.map { option.runs[it] }.filter { it.noop == null }, step, step.signature(), command?.let { ZflStepChoice(it, shared, plans[shared].text) })
        }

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
            fun go(unanswered: Boolean) = asDeclared(open.flatMap { index ->
                val plan = plans[index]
                val branches = if (cont.member == null) listOf(initial) else nextRow(s, cont, cont.member, plan.option, initial)
                branches.map { if (unanswered) it.copy(unanswered = it.silent - cont.silent) else it }.flatMap { run(it, plan, cont.line, reasons, cont.op + 1) }.map { index to it }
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

        /**
         * The row whose `from` holds the member's state now, which may no longer be the state the first row left (another step came
         * between). When none holds, the run is silent: nothing changes, its events and those of its callers are never emitted, and
         * the step says so as E5. Else the run's own events come with its last row.
         */
        private fun nextRow(s: St, cont: Cont, index: Int, option: SequenceRunOutcome, initial: Branch): List<Branch> {
            val run = option.runs[cont.owner]
            val (member, transitions) = lifecycles.transitions(run.command) ?: return emptyList()
            val answer = answerOf(option, cont.owner, transitions)
            val name = names[index]
            val current = s.members[index]
            fun rowsAt(state: String) = answer.rows.filter { !it.creating && it.path !in cont.used && state in it.from }
            val moved = current.map { state ->
                rowsAt(state).takeIf { it.isNotEmpty() }?.let { rows ->
                    if (answer.failures != null) failureTargets(state, answer.failures, transitions, cont.used, run.command) else rowTargets(state, rows, answer.rows, cont.used, answer.run, member, name)
                }
            }
            if (moved.all { it == null }) {
                val shown = current.sorted().joinToString(" or ").ifEmpty { NONE }
                val rest = transitions.filter { !it.creating && it.path !in cont.used }.flatMap { it.from }.distinct().joinToString(", ")
                val found = ZflStepFinding(ZflExplorationChecks.E5, "the next row of ${run.command} found $name in $shown, outside every from: $rest", lineOfRun(cont.owner, option, cont.line), name,
                    ZflStoryParts("the next row of ${run.command} finds $name in $shown", "$name in one of $rest"))
                return listOf(
                    initial.copy(
                        assumed = listOf("continuation: ${run.command} on $name in $shown; no row applies, no state change, its events are not emitted"),
                        silent = cont.silent + cont.owner, found = listOf(found),
                    ),
                )
            }
            return combine(current, null, moved).map { to ->
                initial.copy(
                    members = s.members.toMutableList().also { it[index] = to.instances }, assumed = to.assumptions, pause = to.pending?.let { Pause(cont.op, cont.owner, index, it) },
                    rows = to.rows.map { cont.owner to it }, changes = changesOf(cont.owner, index, to.moves),
                )
            }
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
            index !in branch.silent && index !in branch.muted && branch.unanswered.none { isUnder(it, index, option) } && !skipped(index, option, branch) &&
                branch.noops.none { isUnder(index, it, option) && !isForeign(index, it, option) }
        }

        /** Whether the run [index] belongs to another bounded context than the run [caller]: what it did is not undone with the caller. */
        private fun isForeign(index: Int, caller: Int, option: SequenceRunOutcome): Boolean =
            lifecycles.isForeign(option.runs[index].command, option.runs[caller].command)

        /** Whether [index] is the run [run] or one it called, at any depth, in its bounded context: one transaction with it. */
        private fun isOwn(index: Int, run: Int, option: SequenceRunOutcome): Boolean = index == run || isUnder(index, run, option) && !isForeign(index, run, option)

        /**
         * The [branch] without what the run [run] and its calls to its own bounded context changed: in every step for a `noop`
         * ([everyStep]), in this one for a command that does nothing (spec:dsl-kotlin/flow-explorer#fx-r16).
         */
        private fun undo(branch: Branch, run: Int, option: SequenceRunOutcome, everyStep: Boolean): Branch {
            val (before, keptBefore) = branch.before.partition { everyStep && isOwn(it.run, run, option) }
            val (now, kept) = branch.changes.partition { isOwn(it.run, run, option) }
            val members = branch.members.toMutableList()
            (before + now).groupBy { it.member }.forEach { (member, changes) -> members[member] = setBack(members[member], changes) }
            return branch.copy(members = members, before = keptBefore, changes = kept)
        }

        /**
         * The [states] of a member without the [changes] of a command: an instance goes back to what it was before the first of them only
         * when it still has the state the last one left it in; one that another step changed since then stays, as do the others.
         */
        private fun setBack(states: List<String>, changes: List<Change>): List<String> {
            val left = changes.fold(emptyList<Pair<String?, String>>()) { left, change ->
                val open = left.toMutableList()
                val moved = change.moves.map { (from, to) -> open.indexOfFirst { it.second == from }.let { if (it < 0) from else open.removeAt(it).first } to to }
                open + moved
            }
            val others = states.toMutableList()
            val back = left.filter { (_, to) -> others.remove(to) }.mapNotNull { (from, _) -> from }
            return (others + back).sorted()
        }

        private fun changesOf(run: Int, member: Int, moves: List<Pair<String?, String>>): List<Change> =
            moves.filter { (from, to) -> from != to }.let { if (it.isEmpty()) emptyList() else listOf(Change(run, member, it)) }

        /**
         * A run is skipped when a run that called it, at any depth, is silent, unless it is of another bounded context and had run by then,
         * or when a sibling before it, or one of the calls under that sibling, is [Branch.unanswered]. One that finished in a step before did run.
         */
        private fun skipped(index: Int, option: SequenceRunOutcome, branch: Branch): Boolean {
            if (index in branch.held) return false
            var node = index
            while (true) {
                val parent = option.callers.getOrNull(node)
                if (parent != null && parent in branch.silent && !(index in branch.entered && isForeign(index, parent, option))) return true
                val current = node
                if (option.callers.indices.any { sibling -> sibling < current && option.callers[sibling] == parent && stopped(sibling, option, branch.unanswered) }) return true
                node = parent ?: return false
            }
        }

        private fun stopped(index: Int, option: SequenceRunOutcome, unanswered: Set<Int>): Boolean =
            index in unanswered || unanswered.any { under -> isUnder(under, index, option) }

        private fun step(
            kind: ZflStepKind, command: String?, timer: String?, trigger: String?, line: Int?, emits: List<String>, branch: Branch,
            from: List<List<String>>, to: List<List<String>>, runs: List<SequenceRun>, emittedRuns: List<SequenceRun>, policy: ZflPolicy?, found: List<ZflStepFinding>, noop: SequenceNoop?, caller: String?,
        ): ZflExploredStep {
            val diff = names.indices.filter { from[it] != to[it] }
                .associate { names[it] to render(from[it], tracked[it]) + "→" + render(to[it], tracked[it]) }
            val (nodes, edges) = flowIds(command, trigger, runs, emittedRuns, policy, caller)
            val (outcomes, assumptions) = branch.assumed.distinct().partition { it.startsWith(OUTCOME_NOTE) }
            return ZflExploredStep(
                "", "", kind, command, trigger, line, emits, assumptions, diff, nodes, edges, timer, found.distinct(), outcomes.map { it.removePrefix(OUTCOME_NOTE) },
                noop?.let { ZflStepNoop(it.reason, it.condition, it.line) }, readsOf(branch.reads),
            )
        }

        // ---- lifecycle effects

        /** Runs the operations of [plan] from [from] on, until one stops for a later step; a branch whose conditions are not the outcome's is dropped. */
        private fun run(initial: Branch, plan: Plan, topLine: Int?, reasons: Reasons, from: Int): List<Branch> {
            val option = plan.option
            var branches = listOf(initial)
            for (index in from until plan.ops.size) {
                val op = plan.ops[index]
                branches = branches.flatMap { branch ->
                    // a run that stopped holds what comes after it; what a silent run called does not run
                    if (branch.pause != null || halted(op, option, branch)) listOf(branch) else when (op) {
                        is OutcomeOp.Enter -> listOf(branch.copy(entered = branch.entered + op.run))
                        is OutcomeOp.Move -> {
                            passedCommands += option.runs[op.run].command
                            applyRun(branch, option, op.run, index, lineOfRun(op.run, option, topLine))
                        }
                        is OutcomeOp.Mark -> when (val mark = op.mark) {
                            is SequenceDecision -> listOfNotNull(decide(branch, mark, option))
                            is SequenceRead -> listOf(read(branch, mark, option, index))
                            is SequenceAnswer -> listOfNotNull(answer(branch, mark))
                        }
                    }
                }.distinctBy { listOf(it.members, it.assumed, it.silent, it.pause?.op, it.pause?.used, it.noops, it.rules, it.reads, it.muted, it.declared, it.rows, it.changes, it.before) }
            }
            branches = branches.filter { branch -> branch.pause?.let { plan.contradicts(it) } != true }
            return branches
        }

        /** Notes what a [branch] that is explored reached, for the checks of what never happens. */
        private fun reached(plan: Plan, branch: Branch) {
            val option = plan.option
            val started = plan.ops.take((branch.pause?.op ?: (plan.ops.size - 1)) + 1).count { it is OutcomeOp.Enter }
            option.runs.forEachIndexed { index, run -> if (index < started && !skipped(index, option, branch) && index !in branch.silent) markRan(index, run, option) }
            branch.noops.forEach { index -> option.runs[index].noop?.let { reachedNoops += option.runs[index].command to it } }
            // a row that a `noop` or a caller that did nothing took back was not taken
            branch.rows.filter { (run, _) -> run !in branch.silent && !skipped(run, option, branch) && branch.noops.none { isUnder(run, it, option) && !isForeign(run, it, option) } }
                .forEach { (_, row) -> usedRows += row }
            plan.ops.take((branch.pause?.op ?: (plan.ops.size - 1)) + 1).forEach { op ->
                val decision = (op as? OutcomeOp.Mark)?.mark as? SequenceDecision ?: return@forEach
                if (decision.holds && decision.noop == null && decision.run !in branch.silent && !skipped(decision.run, option, branch)) reachedConditions += option.runs[decision.run].command to decision.line
            }
        }

        /**
         * The [branches] of a step, by outcome, without the ones where a command does not do what its ZDL declares for the state it
         * found, when another does (spec:dsl-kotlin/command-outcomes#co-r10).
         */
        private fun asDeclared(branches: List<Pair<Int, Branch>>): List<Pair<Int, Branch>> =
            branches.flatMap { it.second.declared.keys }.distinct().fold(branches) { left, place ->
                val best = left.maxOf { it.second.declared[place] ?: DeclaredAnswer.NONE }
                left.filter { (_, branch) -> (branch.declared[place] ?: best) == best }
            }

        private fun halted(op: OutcomeOp, option: SequenceRunOutcome, branch: Branch): Boolean = op.run in branch.silent || skipped(op.run, option, branch) || when (op) {
            is OutcomeOp.Enter -> false
            is OutcomeOp.Move -> branch.unanswered.any { isUnder(it, op.run, option) }
            is OutcomeOp.Mark -> branch.unanswered.any { it < op.mark.after && isUnder(it, op.run, option) }
        }

        /** Whether a call answered is what this outcome is about, else null. A command that did nothing brings a member that is `none`. */
        private fun answer(branch: Branch, answer: SequenceAnswer): Branch? {
            if (answer.callee in branch.silent != answer.silent) return null
            val member = answer.member?.takeIf { answer.silent }?.let { indexOf[it] } ?: return branch
            return branch.copy(reads = branch.reads + ((answer.run to member) to listOf(NONE)))
        }

        /**
         * A line with a condition, on the state the step has at that point (spec:dsl-kotlin/flow-explorer#fx-r15): null when the
         * condition is not what this outcome is about. A `noop` undoes what its command changed in its bounded context. A
         * rule is a choice, and so is a condition on a member with no lifecycle: both ways are explored, as an assumption.
         */
        private fun decide(branch: Branch, decision: SequenceDecision, option: SequenceRunOutcome): Branch? {
            val condition = decision.condition
            val rule = condition?.rule
            var next = branch
            if (rule != null) {
                if ((branch.rules[rule] ?: decision.holds) != decision.holds) return null
                next = branch.copy(rules = branch.rules + (rule to decision.holds), assumed = branch.assumed + ruleNote(rule, decision.holds))
            } else if (condition != null) {
                val holds = holds(condition, decision.run, branch)
                if (holds == null) next = branch.copy(assumed = branch.assumed + ("condition: ${condition.text}" + if (decision.holds) " holds" else " does not hold"))
                else if (holds != decision.holds) return null
            }
            if (decision.noop == null || !decision.holds) return next
            return undo(next, decision.run, option, everyStep = true).copy(noops = branch.noops + decision.run)
        }

        /**
         * Whether [condition] holds for the run [run], every instance of a `[]` member unless it says `any`
         * (spec:dsl-kotlin/zfl-language#zfl-x5); null when it depends on a member that is not tracked. Nothing holds on a member whose
         * call failed, as it was not read.
         */
        private fun holds(condition: ZflCondition, run: Int, branch: Branch): Boolean? {
            val (known, unknown) = condition.states.partition { it.member in indexOf }
            val holds = known.all { wanted ->
                val index = indexOf.getValue(wanted.member)
                val read = run to index
                if (read in branch.reads && branch.reads[read] == null) return@all false
                val instances = branch.reads[read] ?: branch.members[index]
                if (wanted.any) instances.any { it in wanted.states } != wanted.not
                else instances.ifEmpty { listOf(NONE) }.all { (it in wanted.states) != wanted.not }
            }
            return if (holds && unknown.isNotEmpty()) null else holds
        }

        /** A `call … returns`: the member is read in this step or, for one of another bounded context with `crossContextRead=stale`, the read ends the step. */
        private fun read(branch: Branch, read: SequenceRead, option: SequenceRunOutcome, op: Int): Branch {
            val member = indexOf[read.member] ?: return branch
            val key = read.run to member
            if (read.failed) return branch.copy(reads = branch.reads + (key to null))
            val system = flow.commands.firstOrNull { it.name == option.runs[read.run].command }?.system
            if (semantics.crossContextRead == CrossContextRead.ATOMIC || system == lifecycles.systemOf(read.member)) return branch.copy(reads = branch.reads - key)
            return branch.copy(reads = branch.reads + (key to branch.members[member]), pause = Pause(op, read.run, null, emptyList()))
        }

        /** The line of a run: the when or timer for the command itself, the call line for a command that another called. */
        private fun lineOfRun(index: Int, option: SequenceRunOutcome, topLine: Int?): Int? {
            val caller = option.callers.getOrNull(index) ?: return topLine
            return callSteps(option.runs[caller].command).firstOrNull { it.action == option.runs[index].command }?.line ?: lineOfCommand(option.runs[caller].command)
        }

        private val callStepsOf = mutableMapOf<String, List<ZflCallStep>>()

        private fun callSteps(command: String): List<ZflCallStep> = callStepsOf.getOrPut(command) {
            fun scan(steps: List<ZflActionStep>): List<ZflCallStep> = steps.filterIsInstance<ZflCallStep>().flatMap { call ->
                listOf(call) + call.handlers.flatMap { handler -> handler.chainedCall?.let { scan(listOf(it)) }.orEmpty() }
            }
            flow.commands.firstOrNull { it.name == command }?.let { found -> scan(found.steps) + found.occurrences.flatMap { scan(it.steps) } }.orEmpty()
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
            if (skipped(index, option, branch) || index in branch.silent) return@flatMap emptyList()
            val callee = flow.commands.firstOrNull { it.name == option.runs[index].command } ?: return@flatMap emptyList()
            val declared = callee.responses.toSet() + callee.emits.map { it.eventName } + callee.occurrences.flatMap { o -> o.responses.map { it.name } + o.emissions.map { it.eventName } }
            callSteps(option.runs[caller].command).filter { it.action == callee.name }.flatMap { call ->
                call.handlers.filter { it.endOutcome !in declared }.map {
                    ZflStepFinding(ZflExplorationChecks.E7, "${option.runs[caller].command} handles ${it.endOutcome}, which ${callee.name} does not declare", it.line ?: lineOfCommand(option.runs[caller].command), "on:${it.endOutcome}",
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

        /** [used] are the rows run when others follow in later steps (spec:dsl-kotlin/flow-explorer#fx-g9); null when this is the last. [rows] are the ones taken here. */
        private class Target(val state: String, val assumption: String?, val used: List<String>? = null, val outcome: String? = null, val rows: List<String> = emptyList())

        private fun applyRun(branch: Branch, option: SequenceRunOutcome, runIndex: Int, op: Int, line: Int?): List<Branch> {
            val run = option.runs[runIndex]
            val (member, transitions) = lifecycles.transitions(run.command) ?: return listOf(branch)
            val index = indexOf[member.member.aggregate] ?: return listOf(branch)
            val name = member.member.aggregate
            val current = branch.members[index]
            fun with(
                state: List<String>, assumption: List<String>, silent: Boolean = false, found: ZflStepFinding? = null, pending: List<String>? = null, rows: List<String> = emptyList(),
                moves: List<Pair<String?, String>> = current.zip(state),
            ): Branch {
                // outside its `from` a command does nothing: the calls it made to its own bounded context in this step are undone with it
                val done = if (silent) undo(branch, runIndex, option, everyStep = false)
                else branch.copy(members = branch.members.toMutableList().also { it[index] = state }, changes = branch.changes + changesOf(runIndex, index, moves))
                return done.copy(
                    assumed = branch.assumed + assumption, silent = if (silent) branch.silent + runIndex else branch.silent, found = branch.found + listOfNotNull(found),
                    pause = pending?.let { Pause(op, runIndex, index, it) }, rows = branch.rows + rows.map { runIndex to it },
                )
            }
            val answer = answerOf(option, runIndex, transitions)
            // a command of another system that answers a failure does what its `@failure` says (spec:dsl-kotlin/zfl-language#zfl-x8)
            // where one of its rows applies; elsewhere it does what its ZDL declares, as any other
            if (answer.failures != null && transitions.any { row -> if (row.creating) member.member.many || current.single() == NONE else current.any { it in row.from } }) {
                val failed = current.map { state -> if (transitions.none { applicable(it, state, allowOverwrite = false) }) null else failureTargets(state, answer.failures, transitions, emptyList(), run.command) }
                return combine(current, null, failed).map { with(it.instances, it.assumptions, pending = it.pending, rows = it.rows, moves = it.moves) }.ifEmpty { listOf(with(current, emptyList())) }
            }
            val answering = answer.run
            val rows = answer.rows
            /** The run finds states that its method declares [rejections] for: it does what they declare, and else nothing (spec:dsl-kotlin/command-outcomes#co-r10). */
            fun rejected(rejections: List<ZdlCommandOutcome>, where: String): List<Branch> {
                val answer = rejections.minOf { answers.of(it, option, runIndex) }
                val errors = rejections.mapNotNull { it.error }.distinct().joinToString(", ")
                val labels = rejections.map { OUTCOME_NOTE + outcomeLabel(run.command, it) }.distinct()
                val note = "rejected: ${run.command} on $where${if (errors.isEmpty()) "" else " ($errors)"}, declared"
                val made = with(current, listOf(note) + labels, silent = answer == DeclaredAnswer.NONE)
                return listOf(
                    made.copy(
                        muted = if (answer == DeclaredAnswer.MEMBER) made.muted + runIndex else made.muted,
                        declared = made.declared + ("${answers.place(option, runIndex)} in $current ${rejections.map { it.path }}" to answer),
                    ),
                )
            }
            fun outside(state: String, rows: List<ZdlTransition>): ZflStepFinding =
                if (state == NONE && rows.none { it.creating }) ZflStepFinding(ZflExplorationChecks.E8, "${run.trigger ?: "a call"} runs ${run.command}, which leaves only ${rows.flatMap { it.from }.distinct().joinToString(", ")}, on $name that does not exist yet", line, name,
                    ZflStoryParts("${run.trigger ?: "a call"} runs ${run.command} on $name before it exists", "$name created first: ${run.command} leaves only ${rows.flatMap { it.from }.distinct().joinToString(", ")}"))
                else ZflStepFinding(ZflExplorationChecks.E5, "${run.command} reached while $name is $state, outside every from: ${rows.flatMap { if (it.creating) listOf(NONE) else it.from }.distinct().joinToString(", ")}", line, name,
                    ZflStoryParts("${run.command} runs while $name is $state", "$name in one of ${rows.flatMap { if (it.creating) listOf(NONE) else it.from }.distinct().joinToString(", ")}"))

            if (!member.member.many) {
                val state = current.single()
                val targets = targetsFor(state, rows, answering, member, name, allowOverwrite = true)
                if (targets == null) {
                    declaredRejections(state, transitions.first().outcomes).takeIf { it.isNotEmpty() && semantics.outsideFromSyntax == OutsideFromSyntax.OUTCOMES }
                        ?.let { rejections -> return rejections.flatMap { rejected(listOf(it), "$name in $state") } }
                    val creatingOnly = transitions.all { it.creating }
                    val label = if (creatingOnly) "createWhenExists" else "outsideFrom"
                    return listOf(with(current, listOf("$label: ${run.command} on $name in $state; no state change, no event"), silent = true, found = if (creatingOnly) null else outside(state, transitions)))
                }
                return targets.map { with(listOf(it.state), listOfNotNull(it.assumption, it.outcome?.let { o -> OUTCOME_NOTE + o }), pending = it.used, rows = it.rows) }
            }

            // a `[]` member: a creating row adds an instance, any other applies to every instance in one of its `from` states
            val created = if (transitions.any { it.creating }) targetsFor(NONE, rows, answering, member, name, allowOverwrite = false) else null
            val moved = current.map { targetsFor(it, rows, answering, member, name, allowOverwrite = false) }
            if (created == null && moved.all { it == null }) {
                val where = current.sorted().joinToString(", ").ifEmpty { NONE }
                // spec:dsl-kotlin/command-outcomes#co-r10: every instance in a state the method declares a rejection for, one of them per state
                val rejections = current.distinct().map { declaredRejections(it, transitions.first().outcomes) }
                if (current.isNotEmpty() && rejections.none { it.isEmpty() } && semantics.outsideFromSyntax == OutsideFromSyntax.OUTCOMES) {
                    return rejections.fold(listOf(emptyList<ZdlCommandOutcome>())) { ways, declared -> ways.flatMap { way -> declared.map { way + it } } }.flatMap { rejected(it, "a $name in $where") }
                }
                return listOf(with(current, listOf("outsideFrom: ${run.command} on a $name in $where; no state change, no event"), silent = true, found = outside(if (current.isEmpty()) NONE else where, transitions)))
            }
            return combine(current, created, moved).map { with(it.instances, it.assumptions, pending = it.pending, rows = it.rows, moves = it.moves) }
        }

        /**
         * What a run says that picks its rows: the [run], with the events of its ZDL that a command of another system answers, and the
         * [rows] without the failures that are a branch of their own; or the [failures] it answers, as its ZDL declares them.
         */
        private class Answer(val run: SequenceRun, val rows: List<ZdlTransition>, val failures: List<ZdlCommandOutcome>? = null)

        private fun answerOf(option: SequenceRunOutcome, index: Int, transitions: List<ZdlTransition>): Answer {
            val run = option.runs[index]
            if (run.command !in lifecycles.external) return Answer(run, transitions)
            val known = lifecycles.answers(run.command)
            // an event of its ZDL is not a failure: it is what the row that is taken emits
            val events = run.responses.filter { it !in known?.failures.orEmpty() && it in known?.successes.orEmpty().flatten() }
            if (run.responses.isNotEmpty() && events.isEmpty()) return Answer(run, transitions, transitions.first().outcomes.filter { !it.success && it.error in run.responses })
            // one that no `on` handles says where the row goes only when it names a state or an outcome of the rows
            val unheard = run.unheard.map(::normalizedName).let { names ->
                run.unheard.takeIf { it.isNotEmpty() && transitions.any { row -> row.to.any { state -> nameMatches(state, names) } || row.outcomes.any { o -> o.success && o.events.containsAll(run.unheard) } } }
            }.orEmpty()
            val own = failuresOfTheirOwn(run.command, option, index, known)
            return Answer(
                if (events.isEmpty() && unheard.isEmpty()) run else run.copy(events = events + unheard),
                if (own.isEmpty()) transitions else transitions.map { row -> row.copy(outcomes = row.outcomes.filterNot { !it.success && it.error in own }) },
            )
        }

        /**
         * Where a command that answers one of the [failures] leaves [state]: the state of the one that a row here has as its `to`, or the
         * same one when it declares none, and, when it declares the failure for a later row, the state that leads there, with that row to come.
         */
        private fun failureTargets(state: String, failures: List<ZdlCommandOutcome>, transitions: List<ZdlTransition>, used: List<String>, command: String): List<Target> {
            fun rowsAt(at: String, used: List<String>) = transitions.filter { it.path !in used && if (it.creating) at == NONE && used.isEmpty() else at in it.from }
            fun ZdlCommandOutcome.isOf(at: String) = from == null || at in from
            fun failsAt(at: String, used: List<String>): Boolean = rowsAt(at, used).let { rows ->
                failures.any { it.isOf(at) && if (it.to == null) it.from != null else rows.any { row -> it.to in row.to } } ||
                    rows.any { row -> row.to.any { it != at && failsAt(it, used + row.path) } }
            }
            val rows = rowsAt(state, used)
            val here = failures.firstOrNull { it.to != null && it.isOf(state) && rows.any { row -> it.to in row.to } }
            val found = if (here != null) listOf(Target(here.to!!, null, outcome = outcomeLabel(command, here), rows = rows.filter { here.to in it.to }.map { it.path }))
            else if (failures.any { it.to == null && it.isOf(state) }) listOf(Target(state, null)) else emptyList()
            val later = if (semantics.rowChaining == RowChaining.ALTERNATIVES) emptyList() else rows.flatMap { row ->
                val taken = used + row.path
                row.to.filter { it != state && failsAt(it, taken) }.flatMap { next ->
                    if (semantics.rowChaining == RowChaining.STEPS) listOf(Target(next, null, taken, rows = listOf(row.path)))
                    else failureTargets(next, failures, transitions, taken, command).map { Target(it.state, null, outcome = it.outcome, rows = listOf(row.path) + it.rows) }
                }
            }
            return (found + later).ifEmpty {
                listOf(failures.firstOrNull { it.to != null && it.isOf(state) }?.let { Target(it.to!!, null, outcome = outcomeLabel(command, it)) } ?: Target(state, null))
            }
        }

        /** The failures of [command] that have an outcome of their own where the run [index] is called: the ones an `on` handles, and all of them when the call reads a member. */
        private fun failuresOfTheirOwn(command: String, option: SequenceRunOutcome, index: Int, known: SequenceCallAnswers?): List<String> {
            if (known == null) return emptyList()
            val calls = option.callers.getOrNull(index)?.let { caller -> callSteps(option.runs[caller].command) }.orEmpty().filter { it.action == command }
            return known.failures.filter { failure -> calls.any { call -> call.returns != null || call.handlers.any { it.endOutcome == failure } } }
        }

        private class Moved(val instances: List<String>, val assumptions: List<String>, val pending: List<String>?, val rows: List<String>, val moves: List<Pair<String?, String>>)

        /**
         * One outcome for every instance of a `[]` member that moves: the distinct states they can reach, each a branch, with what the
         * picked targets assumed and, when some picked row is followed by another, the rows taken so far (the whole member then
         * waits for its next row as one unit).
         */
        private fun combine(current: List<String>, created: List<Target>?, moved: List<List<Target>?>): List<Moved> {
            val labels = (created.orEmpty() + moved.flatMap { it.orEmpty() }).map { it.state }.distinct()
            return labels.map { label ->
                fun pick(options: List<Target>) = options.firstOrNull { it.state == label } ?: options.first()
                val picked = listOfNotNull(created?.let(::pick)) + moved.mapNotNull { it?.let(::pick) }
                val instances = current.mapIndexed { i, state -> moved[i]?.let { pick(it).state } ?: state } + listOfNotNull(created?.let { pick(it).state })
                val pending = picked.mapNotNull { it.used }.flatten().distinct().takeIf { picked.any { target -> target.used != null } }
                Moved(instances.sorted(), picked.mapNotNull { it.assumption } + picked.mapNotNull { it.outcome?.let { o -> OUTCOME_NOTE + o } }.distinct(), pending, picked.flatMap { it.rows }.distinct(),
                    current.mapIndexedNotNull { i, state -> moved[i]?.let { state to pick(it).state } } + listOfNotNull(created?.let { null to pick(it).state }))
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
                                Target(picked.state, picked.assumption ?: target.assumption, rows = target.rows + row.path)
                            }
                        }
                    }
                }
                return if (any) frontier.distinctBy { Triple(it.state, it.assumption, it.rows) } else null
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
                val used = (usedBefore + taken.map { it.path }).distinct()
                if (semantics.rowChaining == RowChaining.STEPS && transitions.any { !it.creating && it.path !in used && target.state in it.from }) Target(target.state, target.assumption, used, target.outcome, taken.map { it.path })
                else Target(target.state, target.assumption, null, target.outcome, taken.map { it.path })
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

        /** [runs] are the commands the step ran, [emittedRuns] the ones whose events it emits. */
        private fun flowIds(command: String?, trigger: String?, runs: List<SequenceRun>, emittedRuns: List<SequenceRun>, policy: ZflPolicy?, caller: String?): Pair<List<String>, List<String>> =
            flowIdsCache.getOrPut(listOf(command, trigger, runs, emittedRuns, policy?.sourceRef?.line, caller)) { computeFlowIds(command, trigger, runs, emittedRuns, policy, caller) }

        private fun computeFlowIds(command: String?, trigger: String?, runs: List<SequenceRun>, emittedRuns: List<SequenceRun>, policy: ZflPolicy?, caller: String?): Pair<List<String>, List<String>> {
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
                run.noop?.let { noop -> edge("command:${run.command}", noopNodeId(run.command, noop)?.let(::node)) }
            }
            return nodes.toList() to edges.toList()
        }
    }

    companion object {
        const val NONE = "none"

        /** What a join that fired once and for all holds instead of its counts. */
        private val FIRED = listOf(-1)
    }
}
