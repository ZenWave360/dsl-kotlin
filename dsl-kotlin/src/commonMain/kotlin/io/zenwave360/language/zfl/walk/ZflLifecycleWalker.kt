package io.zenwave360.language.zfl.walk

import io.zenwave360.language.eventflow.view.SequenceAnswer
import io.zenwave360.language.eventflow.view.SequenceDecision
import io.zenwave360.language.eventflow.view.SequenceRead
import io.zenwave360.language.eventflow.view.SequenceRun
import io.zenwave360.language.eventflow.view.SequenceRunOutcome
import io.zenwave360.language.eventflow.view.ZflFlowPath
import io.zenwave360.language.eventflow.view.ZflSequencePaths
import io.zenwave360.language.eventflow.view.zflFlowPaths
import io.zenwave360.language.source.SourceRef
import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.zdl.statemachine.ZdlAnswerKind
import io.zenwave360.language.zfl.explore.CommandSteps
import io.zenwave360.language.zfl.explore.CommandSteps.Branch
import io.zenwave360.language.zfl.explore.OutcomeOp
import io.zenwave360.language.zfl.explore.Semantics
import io.zenwave360.language.zfl.explore.ZflLifecycles
import io.zenwave360.language.zfl.explore.isUnder
import io.zenwave360.language.zfl.semantic.Severity
import io.zenwave360.language.zfl.semantic.ZflEndVariant
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.ZflSemanticModel
import io.zenwave360.language.zfl.semantic.ZflTimer

/**
 * Walks every variant of a flow over the lifecycles of its view members (spec:dsl-kotlin/state-machines#fv-r4,
 * spec:dsl-kotlin/state-machines#fv-r5), with the ZDLs the caller supplies by system name, as [io.zenwave360.language.zfl.lint.ZflZdlLinter].
 *
 * A walk replays the commands of a variant (spec:flows/eventflow#ef-r25). Each member starts as `none`; a command applies
 * the `@transition` row of its method whose `from` holds the member's state (rows are alternatives, not a chain: a call takes one, spec:dsl-kotlin/flow-explorer#fx-g9), a creating
 * row only when it is `none`. What `@success` or `@failure` hold only for other states is not emitted, nor answered, there (spec:dsl-kotlin/command-outcomes#co-r9). When several `to` could apply, the run's `@outcome` and the events it ends with pick
 * the state whose name ends theirs (`PaymentVoidFailed` → `VOID_FAILED`); when none does, every `to` stays possible, and
 * the next command keeps those it leaves. A member with `[]` gets a new instance from each creating transition, and any
 * other transition applies to every instance. An event triggers every policy that lists it, while a variant follows only
 * one: the others run after the variant's last step, before the instance is at rest.
 *
 * A timer armed and not yet disarmed may fire before any later step of the variant: each such place is an extra walk, the
 * timer and what it triggers running there. A variant has at most [maxWalksPerVariant] walks; the walk says when it stops.
 *
 * The paths that differ only in the turns of their cycles are one variant (spec:flows/eventflow#ef-r27), told by the id and the title the
 * diagrams give it. Each path is walked, up to its own bound, and the variant fails when any of them does.
 *
 * The events of an `emits A, B` line are a variant each, as the diagrams draw them, but the command emits them together: each of the
 * variants does what the whole line does (spec:dsl-kotlin/flow-explorer#fx-s4).
 *
 * `noop` exits and state conditions are honoured (spec:dsl-kotlin/flow-explorer#fx-r15): a walk where a condition cannot be what
 * its commands did is not one, and is left out. So a timer that finds its `noop` condition holding changes and triggers nothing,
 * and a variant that a timer turns into a `noop` is not walked with that firing. A variant with no walk cannot happen. A rule, or
 * a condition on a member with no lifecycle, holds in one walk and not in another. An `async call` is not part of a walk.
 *
 * In a state its ZDL declares a rejection for, a command does what that declares (spec:dsl-kotlin/command-outcomes#co-r10): a walk
 * where it does something else, when the flow has a branch for it, cannot happen. Where nothing is declared it does nothing, and the
 * policies that the events of a timer or of another policy would run do not run after one that did nothing. The events of the calls
 * a command makes run their policies too, unless a `noop` undoes the call (spec:dsl-kotlin/flow-explorer#fx-r16).
 *
 * The walks of a flow repeat the same commands in the same states, so what one does there is worked out once for all of them ([FlowWalks]).
 */
class ZflLifecycleWalker(
    private val maxWalksPerVariant: Int = DEFAULT_MAX_WALKS_PER_VARIANT,
    private val maxCommandVisits: Int = 2,
    /** The steps one variant's search for completions may visit, however few walks it yields. */
    private val maxWork: Int = DEFAULT_MAX_WORK,
) {

    fun walk(model: ZflSemanticModel, zdls: Map<String, ZdlModel>): List<ZflFlowWalk> = model.flows.mapNotNull { walk(it, zdls) }

    /** An outcome of a command; [id] is its own in the flow, and equal outcomes may have several. */
    private class Action(val id: Int, val outcome: SequenceRunOutcome, val plan: CommandSteps.Plan)

    /** An [action] of a walk, and in a completion what emitted the event that ran it, if one of the completion did. */
    private class Planned(val action: Action, val kind: ZflWalkStepKind, val cause: Cause? = null)

    /** The [runs] of the action [planned], by index, that emit an event: a command that emits nothing itself ends with what its call emits. */
    private class Cause(val planned: Planned, val runs: List<Int>)

    /** The ways a queue of policies runs to the end, with the [work] of finding them and the bounds that stopped the search. */
    private class Completions(val ways: List<List<Planned>>, val work: Int, val boundReached: Boolean, val workBoundReached: Boolean)

    /**
     * The possible states of each member at a point of a walk, and what the rules evaluated so far were. There is one per content
     * ([FlowWalks.momentOf]), which keeps what each action does there.
     */
    private class Moment(
        /** The states of the instances of each member, by its index, and [forms] the number each has in [FlowWalks.formOf]: what tells it from another. */
        val instances: List<List<List<String>>>, val forms: List<Int>, val rules: Map<String, Boolean>, val states: Map<String, List<String>>,
    ) {
        /** By [Action.id] and kind. */
        val effects = HashMap<Int, Effect>()
    }

    /** What an action does at a [Moment]: [next] is null when it cannot happen there, and [quiet] are the runs that emitted nothing. The [findings] name no variant and no timer. */
    private class Effect(val steps: List<ZflWalkStep>, val findings: List<ZflWalkFinding>, val next: Moment?, val quiet: List<Int>)

    /** What an action does to the members it touches, whatever the state of the others: the forms they are [left] in, null when it cannot happen. */
    private class Doing(val steps: List<ZflWalkStep>, val findings: List<ZflWalkFinding>, val left: List<Int>?, val rules: Map<String, Boolean>, val quiet: List<Int>)

    /** What a [Doing] depends on: the action, by [Action.id], and the [forms] of the members it touches. */
    private data class DoingKey(val action: Int, val kind: ZflWalkStepKind, val forms: List<Int>, val rules: Map<String, Boolean>)

    /**
     * A walk so far: the [effect] that led here from [previous], the runs that did nothing, or did not run, in [quiet], and how many
     * runs its actions have, [planned], with those of the ones that did not run.
     */
    private class Point(val moment: Moment, val previous: Point?, val effect: Effect?, val quiet: List<Pair<Planned, Int>>, val planned: Int)

    /** The walks of [flow], or null when it has no view. */
    fun walk(flow: ZflFlow, zdls: Map<String, ZdlModel>): ZflFlowWalk? {
        val view = flow.view ?: return null
        val lifecycles = ZflLifecycles(flow, view.members, zdls)
        val shared = FlowWalks(flow, lifecycles)
        // each number of turns of a cycle is a walk of its own: they are one variant only for the diagrams (spec:flows/eventflow#ef-r27)
        val paths = zflFlowPaths(flow, maxCommandVisits)
        val walked = paths.filter { it.drawn }.map { drawn ->
            // the path the diagrams draw first
            paths.filter { it.variant.id == drawn.variant.id }.sortedBy { !it.drawn }.map { VariantWalker(flow, lifecycles, shared, it) }
        }
        val variants = walked.map { ofVariant -> ofVariant.first().together(ofVariant.map { it.walk() }) }
        return ZflFlowWalk(flow.name, view.name, maxWalksPerVariant, variants, endLines(flow, walked, variants))
    }

    private fun endLines(flow: ZflFlow, walked: List<List<VariantWalker>>, variants: List<ZflVariantWalk>): List<ZflEndLineWalk> =
        flow.end.outcomes.flatMap { outcome ->
            outcome.variants.filter { it.expectedStates.isNotEmpty() }.map { line ->
                val ending = walked.indices.filter { walked[it].first().endLine === line }.map { variants[it] }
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

    private inner class VariantWalker(
        val flow: ZflFlow,
        val lifecycles: ZflLifecycles,
        val shared: FlowWalks,
        flowPath: ZflFlowPath,
    ) {
        private val id = flowPath.variant.id
        private val title = flowPath.variant.title
        private val path = flowPath.path
        /** The variant's steps: a run an event triggers, with the runs of its calls. */
        private val steps: List<List<SequenceRun>> = path.runs.fold(mutableListOf<MutableList<SequenceRun>>()) { steps, run ->
            if (run.trigger != null || steps.isEmpty()) steps += mutableListOf(run) else steps.last() += run
            steps
        }
        /** The outcomes of each step: what it does, with the conditions it went through; several when rules or conditions tell them apart. */
        private val outcomes: List<List<Planned>> = steps.map { step -> shared.actionsOf(step).map { Planned(it, ZflWalkStepKind.VARIANT) } }
        val endLine: ZflEndVariant? = flow.end.outcomes.firstOrNull { it.name == path.endOutcome }?.variants
            ?.firstOrNull { path.endEvent in it.events }
        private val expected: Map<String, List<String>> = endLine?.expectedStates.orEmpty().filterKeys { it in lifecycles.members }
        private var boundReached = false
        /** Steps of the search for completions visited so far; the search stops at [maxWork]. */
        private var work = 0
        private var workBoundReached = false

        /** The walk of the variant from what each of its paths [walked], this one's first: it fails when any of them does. */
        fun together(walked: List<Walked>): ZflVariantWalk {
            val walks = walked.flatMap { it.walks }
            val findings = walked.singleOrNull()?.findings ?: distinct(walked.flatMap { it.findings })
            return ZflVariantWalk(id, title, path.endOutcome, path.endEvent, walks, members(walks), findings, walked.any { it.boundReached })
        }

        /** One finding per place and detail, one without a timer firing earlier when there is one. */
        private fun distinct(findings: List<ZflWalkFinding>): List<ZflWalkFinding> = findings.sortedBy { it.timer != null }.distinctBy { Triple(it.check, it.sourceRef, it.detail) }

        fun walk(): Walked {
            val walks = mutableListOf<ZflWalk>()
            val completions = mutableMapOf<List<Pair<String?, String>>, List<List<Planned>>>()
            fun add(timer: ZflTimerFiring?, end: Point?): Boolean {
                if (walks.size >= maxWalksPerVariant) {
                    boundReached = true
                    return false
                }
                val walk = end?.let { walkTo(it, timer) }
                // two completions are one walk when they differ in what follows a command that did nothing
                val repeated = walk != null && walk.steps.size < end.planned && walk in walks
                if (walk != null && !repeated) walks += walk
                // a walk that cannot happen takes no place among the walks, only work
                else if (++work > maxWork) {
                    boundReached = true
                    workBoundReached = true
                    return false
                }
                return true
            }
            run variant@{
                // each way the variant runs, with the point before each of its steps and at its end; null from the first that cannot happen
                val ways = ways().map { own ->
                    val pending = pending(own).let { queue -> completions.getOrPut(queue) { completions(queue, ZflWalkStepKind.PENDING) } }
                    Triple(own, own.runningFold(shared.start as Point?) { point, planned -> point?.let { shared.after(it, planned) } }, pending)
                }
                ways.forEach { (_, points, pending) ->
                    val completed = Continuation(points.last())
                    pending.forEach { completion -> if (!add(null, completed.after(completion))) return@variant }
                }
                firings().forEach { (timer, before) ->
                    val firing = ZflTimerFiring(timer.command, steps[before].first().command, before)
                    completions(listOf(timer.after to timer.command), ZflWalkStepKind.TIMER).forEach { fired ->
                        ways.forEach { (own, points, pending) ->
                            val completed = Continuation(Continuation(points[before]).after(fired + own.drop(before)))
                            pending.forEach { completion -> if (!add(firing, completed.after(completion))) return@variant }
                        }
                    }
                }
            }
            val findings = distinct(walks.flatMap { it.findings }).toMutableList()
            if (boundReached) {
                findings += ZflWalkFinding(
                    ZflWalkCheck.BOUND_REACHED, Severity.INFO,
                    if (workBoundReached) "The search for the walks of this variant stopped at its work bound, $maxWork steps: the other timer firings and outcomes are not checked"
                    else "The walks of this variant stopped at their bound, $maxWalksPerVariant: the other timer firings and outcomes are not checked",
                    id, title, sourceRef = endLine?.sourceRef ?: flow.sourceRef,
                )
            }
            return Walked(walks, findings, boundReached)
        }

        /** Runs lists of actions from [start], each one only from where it stops being the one before: completions come in that order. */
        private inner class Continuation(private val start: Point?) {
            private var last: List<Planned> = emptyList()
            /** After each action of [last], up to the first that cannot happen. */
            private val points = mutableListOf<Point>()

            /** The point after [actions], null when one of them cannot happen. */
            fun after(actions: List<Planned>): Point? {
                if (start == null) return null
                var same = 0
                while (same < last.size && same < actions.size && last[same] === actions[same]) same++
                if (same > points.size) return null
                while (points.size > same) points.removeAt(points.lastIndex)
                last = actions
                for (index in same until actions.size) points += shared.after(points.lastOrNull() ?: start, actions[index]) ?: return null
                return points.lastOrNull() ?: start
            }
        }

        /** The ways the variant runs: one per combination of the [outcomes] of its steps. */
        private fun ways(): List<List<Planned>> = outcomes.fold(listOf(emptyList())) { ways, step ->
            val next = ways.flatMap { way -> step.map { way + it } }
            if (next.size > maxWalksPerVariant) boundReached = true
            next.take(maxWalksPerVariant)
        }

        private fun members(walks: List<ZflWalk>): List<ZflMemberWalk> = lifecycles.members.values.map { tracked ->
            val name = tracked.member.aggregate
            // few and repeated in every step: a list finds them faster than a hash
            fun <T> MutableList<T>.addNew(found: List<T>) = found.forEach { if (it !in this) this += it }
            val visited = mutableListOf(tracked.machine.initial?.takeIf { name !in lifecycles.created } ?: NONE)
            val transitions = mutableListOf<ZflTakenTransition>()
            val atRest = mutableListOf<String>()
            walks.forEach { walk ->
                walk.steps.forEach { step ->
                    if (step.member == name) {
                        visited.addNew(step.before)
                        visited.addNew(step.after)
                        transitions.addNew(step.transitions)
                    }
                }
                atRest.addNew(walk.atRest[name].orEmpty())
            }
            visited.addNew(atRest)
            ZflMemberWalk(
                member = name,
                many = tracked.member.many,
                visited = visited,
                transitions = transitions,
                atRest = atRest,
                expected = expected[name],
                reachesExpected = expected[name]?.let {
                    walks.none { walk -> walk.findings.any { it.check == ZflWalkCheck.END_STATE_NOT_EXPECTED && it.member == name } }
                },
            )
        }

        /** The policies the variant does not follow when it runs as [own]: the other consumers of each event a step emits, once however many of its runs end with it. Timers are [firings]. */
        private fun pending(own: List<Planned>): List<Pair<String?, String>> {
            val emitted = steps.zip(own).flatMap { (step, planned) -> planned.action.outcome.runs.let { runs -> if (runs.size == step.size && runs.none { it.noop != null }) shared.results(step) else shared.results(shared.notUndone(planned.action.outcome).map(runs::get)) }.distinct() }
            val needed = (listOf(path.start.name) + emitted).flatMap(shared::consumers).toMutableList<Pair<String?, String>>()
            steps.forEach { step -> needed.remove(step.first().trigger to step.first().command) }
            return needed
        }

        /** [FlowWalks.completions], with its work and bounds counted as this path's. */
        private fun completions(queue: List<Pair<String?, String>>, kind: ZflWalkStepKind): List<List<Planned>> {
            val found = shared.completions(queue, kind, work)
            work += found.work
            boundReached = boundReached || found.boundReached
            workBoundReached = workBoundReached || found.workBoundReached
            return found.ways
        }

        /**
         * Each timer that may fire before a later step, with that step's index: from the step that arms it (emits its
         * `after`, or creates the member of its `at`) until the step that emits one of its `unless`. A timer the variant
         * itself follows has fired already.
         */
        private fun firings(): List<Pair<ZflTimer, Int>> = flow.timers.flatMap { timer ->
            val armed = when {
                timer.after != null -> steps.indexOfFirst { timer.after in shared.results(it) }.takeIf { it >= 0 } ?: Int.MIN_VALUE
                timer.at != null -> timer.at.substringBefore('.').let { aggregate ->
                    // a member the flow never creates exists from the start: the timer is armed before the first step
                    if (aggregate in lifecycles.members && aggregate !in lifecycles.created) -1
                    else steps.indexOfFirst { step -> step.any { lifecycles.creates(it.command, aggregate) } }.takeIf { it >= 0 } ?: Int.MIN_VALUE
                }
                else -> Int.MIN_VALUE
            }
            if (armed == Int.MIN_VALUE || steps.any { it.first().trigger == timer.after && it.first().command == timer.command }) return@flatMap emptyList()
            val disarmed = (armed + 1..steps.lastIndex).firstOrNull { index -> shared.results(steps[index]).any { it in timer.unless } } ?: steps.lastIndex
            (armed + 1..disarmed).map { timer to it }
        }

        /** The walk that ends at [end], with [timer] firing earlier. */
        private fun walkTo(end: Point, timer: ZflTimerFiring?): ZflWalk {
            val effects = generateSequence(end) { it.previous }.mapNotNull { it.effect }.toList().asReversed()
            val findings = effects.flatMapTo(mutableListOf()) { effect -> effect.findings.map { it.copy(variantId = id, variantTitle = title, timer = timer) } }
            val atRest = end.moment.states
            expected.forEach { (name, states) ->
                val tracked = lifecycles.members.getValue(name)
                val at = end.moment.instances[lifecycles.members.keys.indexOf(name)]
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
            return ZflWalk(timer, effects.flatMap { it.steps }, atRest, findings)
        }
    }

    /** The walks of one path of a variant. */
    private class Walked(val walks: List<ZflWalk>, val findings: List<ZflWalkFinding>, val boundReached: Boolean)

    /**
     * What the walks of every variant of [flow] share, as it depends on the flow and its ZDLs only: the outcomes of each command, the
     * completions of each queue of policies, and what each action does at each [Moment].
     */
    private inner class FlowWalks(val flow: ZflFlow, val lifecycles: ZflLifecycles) {
        private val runner = ZflSequencePaths(flow, maxCommandVisits, silentOutcomes = true, conditions = true, linesAfterAsyncCall = true, answersOf = lifecycles::answers)
        /** The same, with the outcomes where a command called does nothing: what a timer or a policy the variant does not follow may do. */
        private val answering = ZflSequencePaths(flow, maxCommandVisits, silentOutcomes = true, conditions = true, linesAfterAsyncCall = true, mayStaySilent = { lifecycles.transitions(it) != null }, answersOf = lifecycles::answers)
        private val commands = CommandSteps(Semantics(), flow, lifecycles, traced = true)

        private var actions = 0
        private fun action(outcome: SequenceRunOutcome) = Action(actions++, outcome, commands.Plan(outcome))

        private val outcomesByRun = mutableMapOf<Pair<String, String?>, List<SequenceRunOutcome>>()
        private fun runOutcomes(command: String, trigger: String?) = outcomesByRun.getOrPut(command to trigger) { runner.runOutcomes(command, trigger) }

        private val answersByRun = mutableMapOf<Pair<String, String?>, List<Action>>()
        private fun answersOf(command: String, trigger: String?) = answersByRun.getOrPut(command to trigger) { answering.runOutcomes(command, trigger).map(::action) }

        private val actionsByStep = mutableMapOf<List<SequenceRun>, List<Action>>()
        fun actionsOf(step: List<SequenceRun>): List<Action> = actionsByStep.getOrPut(step) { outcomesOf(step).map(::action) }

        /**
         * The outcomes that run the commands of [step] as the variant does, with the conditions each went through; the step itself, with
         * none, when it has no conditions. Its command does not end in a `noop`; one it calls may, or may not be called on a condition, when the variant
         * goes on whatever that one answers, as long as the events of the step are still emitted.
         */
        private fun outcomesOf(step: List<SequenceRun>): List<SequenceRunOutcome> {
            val plain = SequenceRunOutcome(step, results(step))
            fun handled(outcome: SequenceRunOutcome, index: Int, own: SequenceRun) = (own.events + own.responses).any { commands.handles(outcome, index, it) }
            fun matches(outcome: SequenceRunOutcome, sameAnswers: Boolean) = outcome.runs.size == step.size && outcome.runs.zip(step).withIndex().all { (index, both) ->
                val (run, own) = both
                run.noop == null && run.command == own.command && run.events == own.events && run.outcome == own.outcome &&
                    // a call that brings a member answers with it, not with the response the variant shows
                    (run.responses == own.responses || !sameAnswers && run.responses.isEmpty() && !(unanswerable(own) && handled(outcome, index, own)) ||
                        // a declared failure of a command of another system that no `on` handles is not in the variant: the command goes on (spec:dsl-kotlin/flow-explorer#fx-r15)
                        own.responses.isEmpty() && run.command in lifecycles.external && !handled(outcome, index, run))
            }
            val found = runOutcomes(step.first().command, step.first().trigger)
            fun lostRead(outcome: SequenceRunOutcome) = outcome.marks.any { it is SequenceRead && it.failed }
            val same = found.filter { matches(it, sameAnswers = true) }.let { exact ->
                // a variant that goes on after a failure of a call that reads a member goes on the same way when the member is read, or when the call does nothing
                if (exact.isNotEmpty() && !exact.all(::lostRead)) exact else (exact + found.filter { matches(it, sameAnswers = false) } + if (exact.isEmpty()) emptyList() else silentOutcomesOf(step)).distinct()
            }
            // a variant that goes on with an answer the ZDL method cannot give is not walked (spec:dsl-kotlin/zfl-language#zfl-x8)
            val shape = same.firstOrNull() ?: return when {
                step.drop(1).any(::unanswerable) -> emptyList()
                step.any { it.command in lifecycles.external && lifecycles.answers(it.command) != null } -> silentOutcomesOf(step)
                else -> listOf(plain)
            }
            fun after(of: SequenceRunOutcome, index: Int) = (index + 1..of.runs.lastIndex).firstOrNull { !isUnder(it, index, of) } ?: of.runs.size
            /** Whether the run [at] of [outcome] has no event because a call it ends with ended in a `noop`, where the run [own] of the variant has the ones of that call. */
            fun lostToANoop(outcome: SequenceRunOutcome, at: Int, own: Int) = outcome.runs[at].let { it.events.isEmpty() && it.outcome == null } &&
                (at + 1..outcome.runs.lastIndex).any { outcome.runs[it].noop != null && isUnder(it, at, outcome) } &&
                (own + 1..shape.runs.lastIndex).any { isUnder(it, own, shape) && shape.runs[it].events == step[own].events && shape.runs[it].outcome == step[own].outcome }
            /** Whether the runs of [outcome] from [at] on are the ones of the variant from [own] on, but for the calls that end in a `noop`, which run less, or are not made. */
            fun follows(outcome: SequenceRunOutcome, at: Int, own: Int): Boolean {
                if (own == step.size) return at == outcome.runs.size
                val free = own > 0 && !handled(shape, own, step[own])
                val run = outcome.runs.getOrNull(at)
                if (run != null && run.command == step[own].command) {
                    if (run.noop != null) return free && follows(outcome, after(outcome, at), after(shape, own))
                    val same = run.events == step[own].events && run.outcome == step[own].outcome || (own == 0 || free) && lostToANoop(outcome, at, own)
                    if (same && run.responses == shape.runs[own].responses && follows(outcome, at + 1, own + 1)) return true
                }
                return free && follows(outcome, at, after(shape, own))
            }
            val others = found.filter { outcome -> outcome.runs.first().noop == null && (outcome.runs.size < step.size || outcome.runs.any { it.noop != null }) && follows(outcome, 0, 0) }
                .filter { outcome -> notUndone(outcome).flatMap { outcome.runs[it].events }.containsAll(step.first().events) }
            return (same + others).map { it.copy(events = plain.events) }.distinct()
        }

        /** Whether a call that [run] is of answers what the method of its ZDL cannot (spec:dsl-kotlin/zfl-language#zfl-x8). */
        private fun unanswerable(run: SequenceRun): Boolean = run.events.isEmpty() && run.responses.isNotEmpty() &&
            lifecycles.answers(run.command)?.let { known -> run.responses.all { known.kindOf(it) == ZdlAnswerKind.UNKNOWN } } == true

        /** The outcomes of [step] where a command called does nothing, for a variant that goes on without an answer that an `on` handles. */
        private fun silentOutcomesOf(step: List<SequenceRun>): List<SequenceRunOutcome> {
            return answersOf(step.first().command, step.first().trigger).map { it.outcome }.filter { outcome ->
                val silent = outcome.marks.filterIsInstance<SequenceAnswer>().filter { it.silent }.map { it.callee }
                outcome.runs.size == step.size && outcome.runs.zip(step).withIndex().all { (index, both) ->
                    val (run, own) = both
                    run.noop == null && run.command == own.command && run.events == own.events && run.outcome == own.outcome &&
                        (if (index in silent) own.responses.none { commands.handles(outcome, index, it) } else run.responses == own.responses)
                }
            }
        }

        /** The runs of [outcome], by index, that no `noop` undoes: the ones that may emit (spec:dsl-kotlin/flow-explorer#fx-r16). */
        fun notUndone(outcome: SequenceRunOutcome): List<Int> {
            val noops = outcome.runs.indices.filter { outcome.runs[it].noop != null }
            return outcome.runs.indices.filter { !commands.undone(it, outcome, noops) }
        }

        /** The events of [outcome], each once, with the runs that emit it: the ones the command ends with, then those of its calls. */
        private fun emitted(outcome: SequenceRunOutcome): Map<String, List<Int>> =
            (outcome.events.map { it to 0 } + notUndone(outcome).filter { it > 0 }.flatMap { run -> outcome.runs[run].events.map { it to run } }).groupBy({ it.first }, { it.second })

        /** What the run of a step and the runs of its synchronous calls emit and answer. */
        fun results(step: List<SequenceRun>): List<String> = step.flatMap { it.events + it.responses }

        private fun isTimer(event: String?, command: String) = flow.timers.any { it.after == event && it.command == command }

        private val consumersByEvent = mutableMapOf<String, List<Pair<String, String>>>()
        fun consumers(event: String): List<Pair<String, String>> =
            consumersByEvent.getOrPut(event) { runner.consumers(event).filterNot { isTimer(event, it) }.map { event to it } }

        /** By queue and kind: a [Planned] is told from another by identity, so one walk never has the same one from a timer and pending. */
        private val completionsByQueue = mutableMapOf<Pair<List<Pair<String?, String>>, ZflWalkStepKind>, Completions>()

        /** The completions of [queue] after [work] steps of the search: the same whatever the work, unless its bound stops them. */
        fun completions(queue: List<Pair<String?, String>>, kind: ZflWalkStepKind, work: Int): Completions {
            val fromNone = completionsByQueue.getOrPut(queue to kind) { complete(queue, kind, 0) }
            return if (work == 0 || work + fromNone.work <= maxWork) fromNone else complete(queue, kind, work)
        }

        /**
         * Every way [queue] (pairs of trigger and command) runs to the end, each command triggering the consumers of what
         * it emits, as lists of outcomes. A command runs at most `maxCommandVisits` times in one of them. There are more of them
         * than walks, as the conditions leave some out. [before] is the work already done, which counts for the bound.
         */
        private fun complete(queue: List<Pair<String?, String>>, kind: ZflWalkStepKind, before: Int): Completions {
            val out = mutableListOf<List<Planned>>()
            var work = before
            var boundReached = false
            var workBoundReached = false
            fun next(queue: List<Pair<Pair<String?, String>, Cause?>>, runs: List<Planned>, visits: Map<String, Int>) {
                if (out.size >= maxWalksPerVariant * COMPLETIONS_PER_WALK) {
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
                val (next, cause) = queue.first()
                val (trigger, command) = next
                val visited = visits[command] ?: 0
                val alternatives = if (visited >= maxCommandVisits) emptyList() else answersOf(command, trigger)
                if (alternatives.isEmpty()) return next(queue.drop(1), runs, visits)
                alternatives.forEach { alternative ->
                    val planned = Planned(alternative, kind, cause)
                    next(queue.drop(1) + emitted(alternative.outcome).flatMap { (event, by) -> consumers(event).map { it to Cause(planned, by) } }, runs + planned, visits + (command to visited + 1))
                }
            }
            next(queue.map { it to null }, emptyList(), emptyMap())
            return Completions(out, work - before, boundReached, workBoundReached)
        }

        private val forms = mutableListOf<List<List<String>>>()
        private val formNumbers = HashMap<List<List<String>>, Int>()

        /** The number of these states of the instances of a member. Their order is part of it, as the steps and findings list them in that order. */
        private fun formOf(states: List<List<String>>): Int = formNumbers.getOrPut(states) { forms.add(states); forms.lastIndex }

        private val moments = HashMap<Pair<List<Int>, Map<String, Boolean>>, Moment>()

        /** The one moment where each member has its form. */
        private fun momentOf(numbers: List<Int>, rules: Map<String, Boolean>): Moment = moments.getOrPut(numbers to rules) {
            val instances = numbers.map { forms[it] }
            Moment(instances, numbers, rules, commands.names.zip(instances).associate { (name, states) -> name to states.statesOf() })
        }

        /** Where every walk starts: a member some command of the flow creates as none, the others at their lifecycle's initial state. */
        val start: Point = Point(momentOf(lifecycles.members.map { (name, tracked) ->
            val initial = tracked.machine.initial
            when {
                name !in lifecycles.created && initial != null -> listOf(listOf(initial))
                tracked.member.many -> emptyList()
                else -> listOf(listOf(NONE))
            }.let(::formOf)
        }, emptyMap()), null, null, emptyList(), 0)

        /** The walk at [point] after [planned], or null when one of its conditions cannot be what it says there. */
        fun after(point: Point, planned: Planned): Point? {
            val runs = point.planned + planned.action.outcome.runs.size
            // the runs that did nothing emitted nothing, so what their events would run does not; the variant's own steps are given
            if (planned.cause?.let { cause -> cause.runs.all { cause.planned to it in point.quiet } } == true) return Point(point.moment, point, null, point.quiet + planned.action.outcome.runs.indices.map { planned to it }, runs)
            val effect = point.moment.effects.getOrPut(planned.action.id * ZflWalkStepKind.entries.size + planned.kind.ordinal) { effectOf(planned.action, planned.kind, point.moment) }
            val quiet = if (planned.kind != ZflWalkStepKind.VARIANT) point.quiet + effect.quiet.map { planned to it } else point.quiet
            return effect.next?.let { Point(it, point, effect, quiet, runs) }
        }

        private val doings = HashMap<DoingKey, Doing>()

        private fun effectOf(action: Action, kind: ZflWalkStepKind, moment: Moment): Effect {
            val touched = touched(action)
            val doing = doings.getOrPut(DoingKey(action.id, kind, touched.map { moment.forms[it] }, moment.rules)) { doingOf(action, kind, moment, touched) }
            val next = doing.left?.let { left -> momentOf(moment.forms.toMutableList().also { forms -> touched.forEachIndexed { index, member -> forms[member] = left[index] } }, doing.rules) }
            return Effect(doing.steps, doing.findings, next, doing.quiet)
        }

        /** What [action] does in each of the states the members it [touched] may be in at [moment], together. */
        private fun doingOf(action: Action, kind: ZflWalkStepKind, moment: Moment, touched: List<Int>): Doing {
            val outcome = action.outcome
            val worlds = Worlds(moment, asked(action))
            val possible = worlds.all.flatMap { waysIn(it, action, kind, moment.rules) }
            val ways = kept(outcome, possible)
            if (ways.isEmpty()) return Doing(emptyList(), emptyList(), null, moment.rules, emptyList())
            val steps = outcome.runs.mapIndexed { index, run ->
                val member = ways.firstNotNullOfOrNull { it.trail[index]?.member } ?: lifecycles.transitions(run.command)?.let { (tracked, _) -> commands.indexOf[tracked.member.aggregate] }
                    ?: return@mapIndexed ZflWalkStep(run.command, run.trigger, kind = kind)
                // a run that did not run finds what there is at the end
                fun states(ways: List<Branch>, of: (CommandSteps.Ran) -> List<String>) = worlds.together(member, ways.map { way -> way.trail[index]?.let(of) ?: way.members[member] }).statesOf()
                val rows = ways.mapNotNull { it.trail[index]?.taken }
                val taken = (0 until (rows.maxOfOrNull { it.size } ?: 0)).flatMap { at -> rows.flatMap { it.getOrNull(at).orEmpty() } }.distinct()
                ZflWalkStep(run.command, run.trigger, commands.names[member], states(possible) { it.before }, states(ways) { it.after }, taken.map { ZflTakenTransition(run.command, it.from, it.to, assumptionOf(it.guess)) }, kind)
            }
            val findings = action.plan.ops.filterIsInstance<OutcomeOp.Move>().mapNotNull { wrongState(outcome.runs[it.run], ways.mapNotNull { way -> way.trail[it.run] }) }
            return Doing(steps, findings, touched.map { member -> formOf(worlds.together(member, ways.map { it.members[member] })) }, ways.first().rules, outcome.runs.indices - ways.flatMapTo(mutableSetOf()) { commands.keptRuns(outcome, it) })
        }

        private fun assumptionOf(guess: CommandSteps.Guess?): ZflAssumption? = when (guess) {
            CommandSteps.Guess.NAMED_BY_EVENT -> ZflAssumption.NAMED_BY_EVENT
            CommandSteps.Guess.OPEN -> ZflAssumption.OPEN
            null -> null
        }

        /**
         * The ways [action] runs on the members of [world], each a state, as the explorer runs it ([CommandSteps]): none of them where the
         * command answers something else than what its ZDL declares for the state it finds, or a failure or an event not possible there, when the flow has a
         * branch for that (spec:dsl-kotlin/command-outcomes#co-r9, spec:dsl-kotlin/command-outcomes#co-r10).
         */
        private fun waysIn(world: List<List<String>>, action: Action, kind: ZflWalkStepKind, rules: Map<String, Boolean>): List<Branch> {
            val start = Branch(world, emptyList(), rules = rules)
            var own = action.plan.lines.flatMap { commands.runThrough(start, it, null) }
            // the steps of the variant are given, but a command that does nothing answers nothing where its ZDL declares so, nor what the variant does not show
            if (kind == ZflWalkStepKind.VARIANT) own = own.filter { way ->
                way.silent.none { run ->
                    val handled = action.outcome.runs[run].let { it.events + it.responses }.any { commands.handles(action.outcome, run, it) } && !told(action.outcome, run)
                    val failed = action.outcome.marks.any { it is SequenceRead && it.failed && run == action.outcome.runs.indices.lastOrNull { callee -> callee < it.after && action.outcome.callers.getOrNull(callee) == it.run } }
                    if (handled) way.trail[run]?.outside?.isEmpty() == true else failed
                }
            }
            if (own.all { way -> way.declared.isEmpty() && way.possible.values.all { it } }) return own
            val top = action.outcome.runs.first()
            val others = answersOf(top.command, top.trigger).filter { it !== action }.flatMap { it.plan.lines }.flatMap { commands.runThrough(start, it, null) }
            return commands.asDeclared(own.map { true to it } + others.map { false to it }).filter { it.first }.map { it.second }
        }

        /**
         * The [ways] without the ones where a command finds an instance in a state it does not leave when it may be in one it leaves: the
         * next command keeps the states it leaves. Whether a command called did nothing is a way of its own where the outcome tells it.
         */
        private fun kept(outcome: SequenceRunOutcome, ways: List<Branch>): List<Branch> {
            if (ways.size < 2) return ways
            return outcome.runs.indices.filter { !told(outcome, it) }.fold(ways) { left, run ->
                val applied = left.flatMap { it.trail[run]?.applied.orEmpty() }.toSet()
                left.filter { way -> way.trail[run]?.outside?.keys.orEmpty().none { it in applied } }.ifEmpty { left }
            }
        }

        /** Whether [outcome] says if the command of the run [index], which another called, did something. */
        private fun told(outcome: SequenceRunOutcome, index: Int) = outcome.marks.any { it is SequenceAnswer && it.callee == index }

        /** The finding of [run] when it found an instance in no state it leaves, or emits its events from, nor one its ZDL declares, in any of the ways it [ran]. */
        private fun wrongState(run: SequenceRun, ran: List<CommandSteps.Ran>): ZflWalkFinding? {
            val instances = ran.flatMap { it.outside.keys }.distinct().sorted().filter { instance -> ran.none { instance in it.applied } }
            val wrong = instances.flatMap { instance -> ran.mapNotNull { it.outside[instance] ?: it.before.getOrNull(instance) } }.distinct().ifEmpty { return null }
            val (tracked, transitions) = lifecycles.transitions(run.command) ?: return null
            val name = tracked.member.aggregate
            val leaves = transitions.flatMap { if (it.creating) listOf(NONE) else it.from }.distinct()
            // several lines of the flow may emit the event of the variant, each refused for its own reason
            val refused = ran.mapNotNull { it.refusal }.distinct().joinToString(" or ").ifEmpty { null }
            val reasons = listOfNotNull(refused, "it leaves only ${leaves.joinToString(", ")}".takeIf { refused == null || wrong.any { it !in leaves } })
            return ZflWalkFinding(
                ZflWalkCheck.COMMAND_IN_WRONG_STATE, Severity.WARNING,
                "${run.command} runs on ${if (tracked.member.many) "a $name" else name} in ${wrong.joinToString(" or ")}; ${reasons.joinToString(" and ")}",
                variantId = "", variantTitle = "", member = name, command = run.command, states = wrong, sourceRef = sourceOf(run),
            )
        }

        private val askedBy = mutableMapOf<Int, Set<Int>>()

        /** The members whose state makes a difference to [action], by index: the ones its commands leave a state of, and those of its conditions. */
        private fun asked(action: Action): Set<Int> = askedBy.getOrPut(action.id) {
            val top = action.outcome.runs.first()
            val own = listOf(action.outcome)
            val rejects = own.first().runs.any { run -> lifecycles.transitions(run.command)?.second?.first()?.outcomes.orEmpty().any { !it.success || it.from != null || it.to != null } }
            (if (rejects) own + answersOf(top.command, top.trigger).map { it.outcome } else own).flatMap { outcome ->
                outcome.runs.mapNotNull { run -> lifecycles.transitions(run.command)?.takeIf { (tracked, rows) -> !tracked.member.many || rows.any { !it.creating } }?.first?.member?.aggregate } +
                    outcome.marks.flatMap { mark ->
                        when (mark) {
                            is SequenceDecision -> mark.condition?.states.orEmpty().map { it.member }
                            is SequenceRead -> listOf(mark.member)
                            is SequenceAnswer -> listOfNotNull(mark.member)
                        }
                    }
            }.mapNotNull { commands.indexOf[it] }.toSet()
        }

        private val touchedBy = mutableMapOf<Int, List<Int>>()

        /** The members [action] changes or asks for, by index. */
        private fun touched(action: Action): List<Int> = touchedBy.getOrPut(action.id) {
            (asked(action) + action.outcome.runs.mapNotNull { run -> lifecycles.transitions(run.command)?.let { (tracked, _) -> commands.indexOf[tracked.member.aggregate] } }).sorted()
        }

        /** The policy or timer that ran [run], else the command's `do`. */
        private fun sourceOf(run: SequenceRun): SourceRef? =
            run.trigger?.let { trigger -> flow.policies.firstOrNull { it.command == run.command && trigger in it.triggers }?.sourceRef }
                ?: flow.commands.firstOrNull { it.name == run.command }?.let { it.occurrences.firstOrNull()?.sourceRef ?: it.sourceRef }
    }

    /**
     * The states the members may be in at [moment], each in one: every combination of the ones of the [asked] members, by index. The
     * others are in their first state, which stands for all of theirs. When there are too many combinations, the ones where all the instances but
     * one are in their first, second… states: enough to have each state of each instance.
     */
    private class Worlds(moment: Moment, private val asked: Set<Int>) {
        private val instances: List<List<List<String>>> = moment.instances

        val all: List<List<List<String>>> = asked.sorted().flatMap { member -> instances[member].indices.map { member to it } }.filter { (member, at) -> instances[member][at].size > 1 }.let { open ->
            val first = instances.map { states -> states.map { it.first() } }
            fun List<List<String>>.with(place: Pair<Int, Int>, state: String) = mapIndexed { member, states -> if (member != place.first) states else states.mapIndexed { at, now -> if (at == place.second) state else now } }
            fun of(place: Pair<Int, Int>) = instances[place.first][place.second]
            if (open.fold(1L) { size, place -> minOf(size * of(place).size, MAX_WORLDS + 1L) } <= MAX_WORLDS) open.fold(listOf(first)) { worlds, place -> worlds.flatMap { world -> of(place).map { world.with(place, it) } } }
            else (0 until open.maxOf { of(it).size }).flatMap { at ->
                val same = open.fold(first) { world, place -> world.with(place, of(place).let { it[minOf(at, it.lastIndex)] }) }
                listOf(same) + open.flatMap { place -> of(place).map { same.with(place, it) } }
            }.distinct()
        }

        /** The states of each instance of [member] over several [ways] it may be left in. */
        fun together(member: Int, ways: List<List<String>>): List<List<String>> = (0 until ways.maxOf { it.size }).mapNotNull { at ->
            val states = ways.mapNotNull { it.getOrNull(at) }.filter { it != CommandSteps.GONE }.distinct()
            val found = instances[member].getOrNull(at)
            // the state that stood for others was not touched
            if (member !in asked && found != null && states == listOf(found.first())) found else states.ifEmpty { null }
        }
    }

    private fun List<List<String>>.statesOf(): List<String> = flatten().distinct().ifEmpty { listOf(NONE) }

    companion object {
        const val DEFAULT_MAX_WALKS_PER_VARIANT = 64
        const val DEFAULT_MAX_WORK = 20_000
        const val NONE = ZflEndVariant.NONE
        /** The combinations of states a command is run in to know what it does at one point of a walk. */
        private const val MAX_WORLDS = 256
        /** How many completions are looked at for each walk that a variant may have. */
        private const val COMPLETIONS_PER_WALK = 16
    }
}
