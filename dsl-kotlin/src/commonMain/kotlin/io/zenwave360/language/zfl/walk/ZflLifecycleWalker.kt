package io.zenwave360.language.zfl.walk

import io.zenwave360.language.eventflow.view.SequenceRun
import io.zenwave360.language.eventflow.view.ZflFlowVariant
import io.zenwave360.language.eventflow.view.ZflSequencePaths
import io.zenwave360.language.eventflow.view.zflFlowVariants
import io.zenwave360.language.source.SourceRef
import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.zdl.statemachine.ZdlStateMachine
import io.zenwave360.language.zdl.statemachine.ZdlStateMachines
import io.zenwave360.language.zdl.statemachine.ZdlTransition
import io.zenwave360.language.zfl.semantic.Severity
import io.zenwave360.language.zfl.semantic.ZflEndVariant
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.ZflSemanticModel
import io.zenwave360.language.zfl.semantic.ZflTimer
import io.zenwave360.language.zfl.semantic.ZflView
import io.zenwave360.language.zfl.semantic.ZflViewMember

/**
 * Walks every variant of a flow over the lifecycles of its view members (spec:dsl-kotlin/state-machines#fv-r4,
 * spec:dsl-kotlin/state-machines#fv-r5), with the ZDLs the caller supplies by system name, as [io.zenwave360.language.zfl.lint.ZflZdlLinter].
 *
 * A walk replays the commands of a variant (spec:flows/eventflow#ef-r25). Each member starts as `none`; a command applies
 * the `@transition` row of its method whose `from` holds the member's state (rows are alternatives, not a chain), a creating
 * row only when it is `none`. When several `to` could apply, the run's `@outcome` and the events it ends with pick
 * the state whose name ends theirs (`PaymentVoidFailed` → `VOID_FAILED`); when none does, every `to` stays possible, and
 * the next command keeps those it leaves. A member with `[]` gets a new instance from each creating transition, and any
 * other transition applies to every instance. An event triggers every policy that lists it, while a variant follows only
 * one: the others run after the variant's last step, before the instance is at rest.
 *
 * A timer armed and not yet disarmed may fire before any later step of the variant: each such place is an extra walk, the
 * timer and what it triggers running there. A variant has at most [maxWalksPerVariant] walks; the walk says when it stops.
 */
class ZflLifecycleWalker(
    private val maxWalksPerVariant: Int = DEFAULT_MAX_WALKS_PER_VARIANT,
    private val maxCommandVisits: Int = 2,
    /** The steps one variant's search for completions may visit, however few walks it yields. */
    private val maxWork: Int = DEFAULT_MAX_WORK,
) {

    fun walk(model: ZflSemanticModel, zdls: Map<String, ZdlModel>): List<ZflFlowWalk> = model.flows.mapNotNull { walk(it, zdls) }

    /** The walks of [flow], or null when it has no view. */
    fun walk(flow: ZflFlow, zdls: Map<String, ZdlModel>): ZflFlowWalk? {
        val view = flow.view ?: return null
        val lifecycles = Lifecycles(flow, view, zdls)
        val runner = ZflSequencePaths(flow, maxCommandVisits, silentOutcomes = true)
        val walked = zflFlowVariants(flow, maxCommandVisits).map { VariantWalker(flow, lifecycles, runner, it) }
        val variants = walked.map { it.walk() }
        return ZflFlowWalk(flow.name, view.name, maxWalksPerVariant, variants, endLines(flow, walked, variants))
    }

    private fun endLines(flow: ZflFlow, walked: List<VariantWalker>, variants: List<ZflVariantWalk>): List<ZflEndLineWalk> =
        flow.end.outcomes.flatMap { outcome ->
            outcome.variants.filter { it.expectedStates.isNotEmpty() }.map { line ->
                val ending = walked.indices.filter { walked[it].endLine === line }.map { variants[it] }
                ZflEndLineWalk(outcome.name, line.events, line.sourceRef, line.expectedStates.mapNotNull { (member, expected) ->
                    if (ending.none { variant -> variant.members.any { it.member == member } }) return@mapNotNull null
                    ZflEndMemberWalk(
                        member, expected,
                        reached = ending.flatMap { variant -> variant.walks.flatMap { it.atRest[member].orEmpty() } }.distinct(),
                        failingVariants = ending.filter { variant ->
                            variant.findings.any { it.check == ZflWalkCheck.END_STATE_NOT_EXPECTED && it.member == member }
                        }.map { it.variantId },
                    )
                })
            }
        }

    /** A view member with a lifecycle. */
    private class Tracked(val member: ZflViewMember, val machine: ZdlStateMachine)

    /** The state machines of the view members, and the transitions of each command. */
    private class Lifecycles(val flow: ZflFlow, view: ZflView, zdls: Map<String, ZdlModel>) {
        private val machines: Map<String, List<ZdlStateMachine>> = zdls.mapValues { (_, model) -> ZdlStateMachines.of(model) }
        /** The systems' machines in a stable order, whatever the map's: by system name. */
        private val ordered: List<List<ZdlStateMachine>> = machines.entries.sortedBy { it.key }.map { it.value }
        val members: Map<String, Tracked> = view.members.mapNotNull { member ->
            ordered.firstNotNullOfOrNull { ofZdl -> ofZdl.firstOrNull { it.entity == member.aggregate } }
                ?.let { member.aggregate to Tracked(member, it) }
        }.toMap()
        private val byCommand = mutableMapOf<String, Pair<Tracked, List<ZdlTransition>>?>()

        /** The member [command] changes and its transitions, from the ZDL of the command's system first; null if none. */
        fun transitions(command: String): Pair<Tracked, List<ZdlTransition>>? = byCommand.getOrPut(command) {
            val system = flow.commands.firstOrNull { it.name == command }?.system
            val searched = listOfNotNull(system?.let(machines::get)) + ordered
            searched.firstNotNullOfOrNull { ofZdl ->
                ofZdl.firstNotNullOfOrNull { machine ->
                    machine.transitions.filter { !it.aggregate && it.method == command }.takeIf { it.isNotEmpty() }?.let { machine to it }
                }
            }?.let { (machine, transitions) -> members[machine.entity]?.let { it to transitions } }
        }

        fun creates(command: String, aggregate: String): Boolean =
            transitions(command)?.let { (tracked, transitions) -> tracked.member.aggregate == aggregate && transitions.any { it.creating } } == true

        /** The members some command of the flow creates; the others exist from the start, at their lifecycle's `initial` (FX-S11). */
        val created: Set<String> = members.keys.filter { aggregate -> flow.commands.any { creates(it.name, aggregate) } }.toSet()
    }

    private inner class VariantWalker(
        val flow: ZflFlow,
        val lifecycles: Lifecycles,
        val runner: ZflSequencePaths,
        variant: ZflFlowVariant,
    ) {
        private val id = variant.variant.id
        private val title = variant.variant.title
        private val path = variant.path
        /** The variant's steps: a run an event triggers, with the runs of its calls. */
        private val steps: List<List<SequenceRun>> = path.runs.fold(mutableListOf<MutableList<SequenceRun>>()) { steps, run ->
            if (run.trigger != null || steps.isEmpty()) steps += mutableListOf(run) else steps.last() += run
            steps
        }
        val endLine: ZflEndVariant? = flow.end.outcomes.firstOrNull { it.name == path.endOutcome }?.variants
            ?.firstOrNull { path.endEvent in it.events }
        private val expected: Map<String, List<String>> = endLine?.expectedStates.orEmpty().filterKeys { it in lifecycles.members }
        private var boundReached = false
        /** Steps of the search for completions visited so far; the search stops at [maxWork]. */
        private var work = 0
        private var workBoundReached = false

        fun walk(): ZflVariantWalk {
            val walks = mutableListOf<ZflWalk>()
            val pending = completions(pending())
            val own = steps.flatten().map { it to ZflWalkStepKind.VARIANT }
            fun add(timer: ZflTimerFiring?, runs: List<Pair<SequenceRun, ZflWalkStepKind>>): Boolean {
                if (walks.size >= maxWalksPerVariant) {
                    boundReached = true
                    return false
                }
                walks += replay(timer, runs)
                return true
            }
            run variant@{
                pending.forEach { completion -> if (!add(null, own + completion.map { it to ZflWalkStepKind.PENDING })) return@variant }
                firings().forEach { (timer, before) ->
                    val firing = ZflTimerFiring(timer.command, steps[before].first().command, before)
                    val head = steps.take(before).flatten().map { it to ZflWalkStepKind.VARIANT }
                    val tail = steps.drop(before).flatten().map { it to ZflWalkStepKind.VARIANT }
                    completions(listOf(timer.after to timer.command)).forEach { fired ->
                        val timerRuns = fired.map { it to ZflWalkStepKind.TIMER }
                        pending.forEach { completion ->
                            if (!add(firing, head + timerRuns + tail + completion.map { it to ZflWalkStepKind.PENDING })) return@variant
                        }
                    }
                }
            }
            // one finding per place and detail, one without a timer firing earlier when there is one
            val findings = walks.flatMap { it.findings }.sortedBy { it.timer != null }
                .distinctBy { Triple(it.check, it.sourceRef, it.detail) }.toMutableList()
            if (boundReached) {
                findings += ZflWalkFinding(
                    ZflWalkCheck.BOUND_REACHED, Severity.INFO,
                    if (workBoundReached) "The search for the walks of this variant stopped at its work bound, $maxWork steps: the other timer firings and outcomes are not checked"
                    else "The walks of this variant stopped at their bound, $maxWalksPerVariant: the other timer firings and outcomes are not checked",
                    id, title, sourceRef = endLine?.sourceRef ?: flow.sourceRef,
                )
            }
            return ZflVariantWalk(id, title, path.endOutcome, path.endEvent, walks, members(walks), findings, boundReached)
        }

        private fun members(walks: List<ZflWalk>): List<ZflMemberWalk> = lifecycles.members.values.map { tracked ->
            val name = tracked.member.aggregate
            val steps = walks.flatMap { it.steps }.filter { it.member == name }
            val atRest = walks.flatMap { it.atRest[name].orEmpty() }.distinct()
            ZflMemberWalk(
                member = name,
                many = tracked.member.many,
                visited = (listOf(tracked.machine.initial?.takeIf { name !in lifecycles.created } ?: NONE) + steps.flatMap { it.before + it.after } + atRest).distinct(),
                transitions = steps.flatMap { it.transitions }.distinct(),
                atRest = atRest,
                expected = expected[name],
                reachesExpected = expected[name]?.let {
                    walks.none { walk -> walk.findings.any { it.check == ZflWalkCheck.END_STATE_NOT_EXPECTED && it.member == name } }
                },
            )
        }

        /** What the run of a step and the runs of its synchronous calls emit and answer. */
        private fun results(step: List<SequenceRun>): List<String> = step.flatMap { it.events + it.responses }

        private fun isTimer(event: String?, command: String) = flow.timers.any { it.after == event && it.command == command }

        private fun consumers(event: String): List<Pair<String, String>> =
            runner.consumers(event).filterNot { isTimer(event, it) }.map { event to it }

        /** The policies the variant does not follow: the other consumers of each event it emits. Timers are [firings]. */
        private fun pending(): List<Pair<String?, String>> {
            val needed = (listOf(path.start.name) + steps.flatMap(::results)).flatMap(::consumers).toMutableList<Pair<String?, String>>()
            steps.forEach { step -> needed.remove(step.first().trigger to step.first().command) }
            return needed
        }

        /**
         * Every way [queue] (pairs of trigger and command) runs to the end, each command triggering the consumers of what
         * it emits, as lists of runs. A command runs at most `maxCommandVisits` times in one of them.
         */
        private fun completions(queue: List<Pair<String?, String>>): List<List<SequenceRun>> {
            val out = mutableListOf<List<SequenceRun>>()
            fun next(queue: List<Pair<String?, String>>, runs: List<SequenceRun>, visits: Map<String, Int>) {
                if (out.size >= maxWalksPerVariant) {
                    boundReached = true
                    return
                }
                if (++work > maxWork) {
                    boundReached = true
                    workBoundReached = true
                    return
                }
                if (queue.isEmpty()) {
                    out += runs
                    return
                }
                val (trigger, command) = queue.first()
                val visited = visits[command] ?: 0
                val alternatives = if (visited >= maxCommandVisits) emptyList() else runner.runOutcomes(command, trigger)
                if (alternatives.isEmpty()) return next(queue.drop(1), runs, visits)
                alternatives.forEach { alternative ->
                    next(queue.drop(1) + alternative.events.flatMap(::consumers), runs + alternative.runs, visits + (command to visited + 1))
                }
            }
            next(queue, emptyList(), emptyMap())
            return out
        }

        /**
         * Each timer that may fire before a later step, with that step's index: from the step that arms it (emits its
         * `after`, or creates the member of its `at`) until the step that emits one of its `unless`. A timer the variant
         * itself follows has fired already.
         */
        private fun firings(): List<Pair<ZflTimer, Int>> = flow.timers.flatMap { timer ->
            val armed = when {
                timer.after != null -> steps.indexOfFirst { timer.after in results(it) }.takeIf { it >= 0 } ?: Int.MIN_VALUE
                timer.at != null -> timer.at.substringBefore('.').let { aggregate ->
                    // a member the flow never creates exists from the start: the timer is armed before the first step
                    if (aggregate in lifecycles.members && aggregate !in lifecycles.created) -1
                    else steps.indexOfFirst { step -> step.any { lifecycles.creates(it.command, aggregate) } }.takeIf { it >= 0 } ?: Int.MIN_VALUE
                }
                else -> Int.MIN_VALUE
            }
            if (armed == Int.MIN_VALUE || steps.any { it.first().trigger == timer.after && it.first().command == timer.command }) return@flatMap emptyList()
            val disarmed = (armed + 1..steps.lastIndex).firstOrNull { index -> results(steps[index]).any { it in timer.unless } } ?: steps.lastIndex
            (armed + 1..disarmed).map { timer to it }
        }

        private fun replay(timer: ZflTimerFiring?, runs: List<Pair<SequenceRun, ZflWalkStepKind>>): ZflWalk {
            // a member some command of the flow creates starts as none; the others exist at their lifecycle's initial state
            val instances: Map<String, MutableList<Set<String>>> = lifecycles.members.mapValues { (name, tracked) ->
                val initial = tracked.machine.initial
                when {
                    name !in lifecycles.created && initial != null -> mutableListOf(setOf(initial))
                    tracked.member.many -> mutableListOf()
                    else -> mutableListOf(setOf(NONE))
                }
            }
            val findings = mutableListOf<ZflWalkFinding>()
            val walked = runs.map { (run, kind) ->
                val (tracked, transitions) = lifecycles.transitions(run.command) ?: return@map ZflWalkStep(run.command, run.trigger, kind = kind)
                val name = tracked.member.aggregate
                val states = instances.getValue(name)
                val before = states.statesOf()
                val taken = mutableListOf<ZflTakenTransition>()
                val wrong = mutableListOf<String>()
                // a `[]` member: the command applies to every instance in one of its `from` states, and a creating row adds one
                val creates = tracked.member.many && transitions.any { it.creating }
                val created = if (creates) chain(NONE, transitions, run, taken, tracked) else null
                if (tracked.member.many && states.isEmpty() && !creates) wrong += NONE
                states.indices.forEach { index ->
                    val next = states[index].map { chain(it, transitions, run, taken, tracked) }
                    if (next.all { it == null }) {
                        if (!creates) wrong += states[index]
                    } else states[index] = next.filterNotNull().flatten().toSet()
                }
                created?.let { states += it }
                if (wrong.isNotEmpty()) {
                    val leaves = transitions.flatMap { if (it.creating) listOf(NONE) else it.from }.distinct().joinToString(", ")
                    val on = if (tracked.member.many) "a $name" else name
                    findings += ZflWalkFinding(
                        ZflWalkCheck.COMMAND_IN_WRONG_STATE, Severity.WARNING,
                        "${run.command} runs on $on in ${wrong.distinct().joinToString(" or ")}; it leaves only $leaves",
                        id, title, timer, name, run.command, wrong.distinct(), sourceOf(run),
                    )
                }
                ZflWalkStep(run.command, run.trigger, name, before, states.statesOf(), taken.distinct(), kind)
            }
            val atRest = instances.mapValues { (_, states) -> states.statesOf() }
            expected.forEach { (name, states) ->
                val tracked = lifecycles.members.getValue(name)
                val at = instances.getValue(name)
                val message = when {
                    tracked.member.many && at.isEmpty() && NONE !in states -> "At rest no $name exists"
                    tracked.member.many -> at.filter { it.none { state -> state in states } }.takeIf { it.isNotEmpty() }
                        ?.let { "At rest a $name is ${it.flatten().distinct().joinToString(" or ")}" }
                    at.single().none { it in states } -> "At rest $name is ${at.single().joinToString(" or ")}"
                    else -> null
                } ?: return@forEach
                findings += ZflWalkFinding(
                    ZflWalkCheck.END_STATE_NOT_EXPECTED, Severity.WARNING,
                    "$message, but '${path.endOutcome}' expects ${states.joinToString(" or ")}",
                    id, title, timer, name, states = atRest.getValue(name), sourceRef = endLine?.sourceRef,
                )
            }
            return ZflWalk(timer, walked, atRest, findings)
        }

        /**
         * The rows of a method are alternatives (spec:dsl-kotlin/state-machines#fv-r4): those whose `from` holds [start], a
         * creating row only for `none`. When several states are possible, the row whose `to` names a state the run matches
         * wins; else the state the run's events name, as an assumption; when they name none, every `to` stays possible, also
         * said in the result. Null when no row applies.
         */
        private fun chain(
            start: String, transitions: List<ZdlTransition>, run: SequenceRun, taken: MutableList<ZflTakenTransition>, tracked: Tracked,
        ): Set<String>? {
            val rows = transitions.filter { if (it.creating) start == NONE else start in it.from }
            if (rows.isEmpty()) return null
            val names = names(run)
            val candidates = rows.flatMap { it.to.ifEmpty { listOf(start) } }.distinct()
            val named = rows.filter { row -> row.to.any { matches(it, names) } }
            val (to, assumption) = when {
                candidates.size == 1 -> candidates.toSet() to null
                named.isNotEmpty() -> named.flatMap { row -> longest(row.to, names) }.toSet() to null
                else -> longest(tracked.machine.states, names).takeIf { it.isNotEmpty() }?.let { it to ZflAssumption.NAMED_BY_EVENT }
                    ?: (candidates.toSet() to ZflAssumption.OPEN)
            }
            to.forEach { taken += ZflTakenTransition(run.command, start, it, assumption) }
            return to
        }

        private fun names(run: SequenceRun) = (listOfNotNull(run.outcome) + run.events + run.responses).map(::normalized)

        private fun matches(state: String, names: List<String>) = names.any { it.endsWith(normalized(state)) }

        /** The `to` states whose name ends one of [names], the longest ones. */
        private fun longest(to: List<String>, names: List<String>): Set<String> {
            val matched = to.filter { matches(it, names) }
            val length = matched.maxOfOrNull { normalized(it).length } ?: return emptySet()
            return matched.filter { normalized(it).length == length }.toSet()
        }

        /** The policy or timer that ran [run], else the command's `do`. */
        private fun sourceOf(run: SequenceRun): SourceRef? =
            run.trigger?.let { trigger -> flow.policies.firstOrNull { it.command == run.command && trigger in it.triggers }?.sourceRef }
                ?: flow.commands.firstOrNull { it.name == run.command }?.let { it.occurrences.firstOrNull()?.sourceRef ?: it.sourceRef }
    }

    private fun List<Set<String>>.statesOf(): List<String> = flatten().distinct().ifEmpty { listOf(NONE) }

    companion object {
        const val DEFAULT_MAX_WALKS_PER_VARIANT = 64
        const val DEFAULT_MAX_WORK = 20_000
        const val NONE = ZflEndVariant.NONE

        private fun normalized(name: String) = name.lowercase().filter { it.isLetterOrDigit() }
    }
}
