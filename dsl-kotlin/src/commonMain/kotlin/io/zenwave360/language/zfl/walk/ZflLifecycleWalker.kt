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
import io.zenwave360.language.zdl.statemachine.ZdlCommandOutcome
import io.zenwave360.language.zdl.statemachine.ZdlTransition
import io.zenwave360.language.zfl.explore.DeclaredAnswer
import io.zenwave360.language.zfl.explore.DeclaredAnswers
import io.zenwave360.language.zfl.explore.OutcomeOp
import io.zenwave360.language.zfl.explore.Tracked
import io.zenwave360.language.zfl.explore.ZflLifecycles
import io.zenwave360.language.zfl.explore.declaredRejections
import io.zenwave360.language.zfl.explore.isUnder
import io.zenwave360.language.zfl.explore.longestMatches
import io.zenwave360.language.zfl.explore.nameMatches
import io.zenwave360.language.zfl.explore.operationsOf
import io.zenwave360.language.zfl.explore.outcomeTargets
import io.zenwave360.language.zfl.explore.selectedRejection
import io.zenwave360.language.zfl.explore.normalizedName
import io.zenwave360.language.zfl.semantic.Severity
import io.zenwave360.language.zfl.semantic.ZflCondition
import io.zenwave360.language.zfl.semantic.ZflEndVariant
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.ZflSemanticModel
import io.zenwave360.language.zfl.semantic.ZflTimer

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
 *
 * The paths that differ only in the turns of their cycles are one variant (spec:flows/eventflow#ef-r27), told by the id and the title the
 * diagrams give it. Each path is walked, up to its own bound, and the variant fails when any of them does.
 *
 * `noop` exits and state conditions are honoured (spec:dsl-kotlin/flow-explorer#fx-r15): a walk where a condition cannot be what
 * its commands did is not one, and is left out. So a timer that finds its `noop` condition holding changes and triggers nothing,
 * and a variant that a timer turns into a `noop` is not walked with that firing. A variant with no walk cannot happen. A rule, or
 * a condition on a member with no lifecycle, holds in one walk and not in another. An `async call` is not part of a walk.
 *
 * In a state its ZDL declares a rejection for, a command does what that declares (spec:dsl-kotlin/command-outcomes#co-r10): a walk
 * where it does something else, when the flow has a branch for it, cannot happen. Where nothing is declared it does nothing, and the
 * policies that the events of a timer or of another policy would run do not run after one that did nothing.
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
    private class Action(val id: Int, val outcome: SequenceRunOutcome)

    /** An [action] of a walk, and in a completion the one whose event ran it, if one of the completion did. */
    private class Planned(val action: Action, val kind: ZflWalkStepKind, val cause: Planned? = null)

    /** The ways a queue of policies runs to the end, with the [work] of finding them and the bounds that stopped the search. */
    private class Completions(val ways: List<List<Planned>>, val work: Int, val boundReached: Boolean, val workBoundReached: Boolean)

    /**
     * The possible states of each member at a point of a walk, and what the rules evaluated so far were. There is one per content
     * ([FlowWalks.momentOf]), which keeps what each action does there.
     */
    private class Moment(val instances: Map<String, List<Set<String>>>, val rules: Map<String, Boolean>, val states: Map<String, List<String>>) {
        /** By [Action.id] and kind. */
        val effects = HashMap<Int, Effect>()
    }

    /** What an action does at a [Moment]: [next] is null when it cannot happen there. The [findings] name no variant and no timer. */
    private class Effect(val steps: List<ZflWalkStep>, val findings: List<ZflWalkFinding>, val next: Moment?, val didNothing: Boolean)

    /**
     * A walk so far: the [effect] that led here from [previous], the actions that did nothing, or did not run, in [quiet], and how many
     * runs its actions have, [planned], with those of the ones that did not run.
     */
    private class Point(val moment: Moment, val previous: Point?, val effect: Effect?, val quiet: List<Planned>, val planned: Int)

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
            val pending = completions(pending(), ZflWalkStepKind.PENDING)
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
                val ways = ways().map { own -> own to own.runningFold(shared.start as Point?) { point, planned -> point?.let { shared.after(it, planned) } } }
                ways.forEach { (_, points) ->
                    val completed = Continuation(points.last())
                    pending.forEach { completion -> if (!add(null, completed.after(completion))) return@variant }
                }
                firings().forEach { (timer, before) ->
                    val firing = ZflTimerFiring(timer.command, steps[before].first().command, before)
                    completions(listOf(timer.after to timer.command), ZflWalkStepKind.TIMER).forEach { fired ->
                        ways.forEach { (own, points) ->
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

        /** The policies the variant does not follow: the other consumers of each event it emits. Timers are [firings]. */
        private fun pending(): List<Pair<String?, String>> {
            val needed = (listOf(path.start.name) + steps.flatMap(shared::results)).flatMap(shared::consumers).toMutableList<Pair<String?, String>>()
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
                val at = end.moment.instances.getValue(name)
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
        private val runner = ZflSequencePaths(flow, maxCommandVisits, silentOutcomes = true, conditions = true, linesAfterAsyncCall = true)
        /** The same, with the outcomes where a command called does nothing: what a timer or a policy the variant does not follow may do. */
        private val answering = ZflSequencePaths(flow, maxCommandVisits, silentOutcomes = true, conditions = true, linesAfterAsyncCall = true, mayStaySilent = { lifecycles.transitions(it) != null })
        private val answers = DeclaredAnswers(flow)

        private var actions = 0
        private fun action(outcome: SequenceRunOutcome) = Action(actions++, outcome)

        private val outcomesByRun = mutableMapOf<Pair<String, String?>, List<SequenceRunOutcome>>()
        private fun runOutcomes(command: String, trigger: String?) = outcomesByRun.getOrPut(command to trigger) { runner.runOutcomes(command, trigger) }

        private val answersByRun = mutableMapOf<Pair<String, String?>, List<Action>>()
        private fun answersOf(command: String, trigger: String?) = answersByRun.getOrPut(command to trigger) { answering.runOutcomes(command, trigger).map(::action) }

        private val actionsByStep = mutableMapOf<List<SequenceRun>, List<Action>>()
        fun actionsOf(step: List<SequenceRun>): List<Action> = actionsByStep.getOrPut(step) { outcomesOf(step).map(::action) }

        /**
         * The outcomes that run the commands of [step] as the variant does, none of them a `noop`, with the conditions each went
         * through; the step itself, with none, when it has no conditions.
         */
        private fun outcomesOf(step: List<SequenceRun>): List<SequenceRunOutcome> {
            val plain = SequenceRunOutcome(step, results(step))
            fun matches(outcome: SequenceRunOutcome, sameAnswers: Boolean) = outcome.runs.size == step.size && outcome.runs.zip(step).all { (run, own) ->
                // a call that brings a member answers with it, not with the response the variant shows
                run.noop == null && run.command == own.command && run.events == own.events && run.outcome == own.outcome &&
                    (run.responses == own.responses || !sameAnswers && run.responses.isEmpty())
            }
            val found = runOutcomes(step.first().command, step.first().trigger)
            return found.filter { matches(it, sameAnswers = true) }.ifEmpty { found.filter { matches(it, sameAnswers = false) } }
                .map { plain.copy(callers = it.callers, marks = it.marks) }.distinct().ifEmpty { listOf(plain) }
        }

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
            fun next(queue: List<Pair<Pair<String?, String>, Planned?>>, runs: List<Planned>, visits: Map<String, Int>) {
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
                    next(queue.drop(1) + alternative.outcome.events.flatMap(::consumers).map { it to planned }, runs + planned, visits + (command to visited + 1))
                }
            }
            next(queue.map { it to null }, emptyList(), emptyMap())
            return Completions(out, work - before, boundReached, workBoundReached)
        }

        private val moments = mutableMapOf<Pair<List<List<List<String>>>, Map<String, Boolean>>, Moment>()

        /** The one moment with this content. The order of the states is part of it, as the steps and findings list them in that order. */
        private fun momentOf(instances: Map<String, List<Set<String>>>, rules: Map<String, Boolean>): Moment =
            moments.getOrPut(instances.values.map { states -> states.map { it.toList() } } to rules) {
                Moment(instances, rules, instances.mapValues { (_, states) -> states.statesOf() })
            }

        /** Where every walk starts: a member some command of the flow creates as none, the others at their lifecycle's initial state. */
        val start: Point = Point(momentOf(lifecycles.members.mapValues { (name, tracked) ->
            val initial = tracked.machine.initial
            when {
                name !in lifecycles.created && initial != null -> listOf(setOf(initial))
                tracked.member.many -> emptyList()
                else -> listOf(setOf(NONE))
            }
        }, emptyMap()), null, null, emptyList(), 0)

        /** The walk at [point] after [planned], or null when one of its conditions cannot be what it says there. */
        fun after(point: Point, planned: Planned): Point? {
            val runs = point.planned + planned.action.outcome.runs.size
            // the ones that did nothing emitted nothing, so what their events would run does not; the variant's own steps are given
            if (planned.cause != null && planned.cause in point.quiet) return Point(point.moment, point, null, point.quiet + planned, runs)
            val effect = point.moment.effects.getOrPut(planned.action.id * ZflWalkStepKind.entries.size + planned.kind.ordinal) { effectOf(planned.action.outcome, planned.kind, point.moment) }
            val quiet = if (effect.didNothing && planned.kind != ZflWalkStepKind.VARIANT) point.quiet + planned else point.quiet
            return effect.next?.let { Point(it, point, effect, quiet, runs) }
        }

        private fun effectOf(outcome: SequenceRunOutcome, kind: ZflWalkStepKind, moment: Moment): Effect {
            val instances: Map<String, MutableList<Set<String>>> = moment.instances.mapValues { it.value.toMutableList() }
            val rules = moment.rules.toMutableMap()
            val findings = mutableListOf<ZflWalkFinding>()
            /**
             * Runs the run [runIndex] of [outcome] on its member: the step, and whether it did something or answered: certainly, certainly
             * not, or, null, only in some of its states. Null when it does not do what its ZDL declares for the state it finds.
             */
            fun move(runIndex: Int): Pair<ZflWalkStep, Boolean?>? {
                val run = outcome.runs[runIndex]
                val (tracked, transitions) = lifecycles.transitions(run.command) ?: return ZflWalkStep(run.command, run.trigger, kind = kind) to true
                val name = tracked.member.aggregate
                val states = instances.getValue(name)
                var applied = 0
                var kept = 0
                val before = states.statesOf()
                val taken = mutableListOf<ZflTakenTransition>()
                val wrong = mutableListOf<String>()
                // a `[]` member: the command applies to every instance in one of its `from` states, and a creating row adds one
                val creates = tracked.member.many && transitions.any { it.creating }
                val created = if (creates) chain(NONE, transitions, run, taken, tracked) else null
                if (tracked.member.many && states.isEmpty() && !creates) wrong += NONE
                states.indices.forEach { index ->
                    // the states where the run does not do what is declared there are not the ones it found
                    val declared = states[index].associateWith { state ->
                        if (creates || leaves(state, transitions)) emptyList()
                        else declaredRejections(state, transitions.first().outcomes).map { answers.of(it, outcome, runIndex) to bestAnswer(it, outcome, runIndex) }
                    }
                    states[index] = states[index].filter { state -> declared.getValue(state).let { answers -> answers.isEmpty() || answers.any { (answer, best) -> answer == best } } }.toSet()
                    // whether it answers what is declared for a state: null when one of the rejections says so and another does not
                    val answered = states[index].associateWith { state ->
                        declared.getValue(state).filter { (answer, best) -> answer == best }.map { it.first != DeclaredAnswer.NONE }.distinct().let { if (it.size > 1) null else it.singleOrNull() ?: false }
                    }
                    if (states[index].isEmpty()) return null
                    val next = states[index].map { chain(it, transitions, run, taken, tracked) }
                    applied += states[index].zip(next).count { (state, to) -> to != null || answered[state] != false }
                    kept += states[index].zip(next).count { (state, to) -> to == null && answered[state] != true }
                    if (next.all { it == null }) {
                        // spec:dsl-kotlin/command-outcomes#co-r10: a rejection declared for every state of this instance keeps it
                        if (!creates && states[index].any { declaredRejections(it, transitions.first().outcomes).isEmpty() }) wrong += states[index]
                    } else states[index] = states[index].zip(next).flatMap { (state, to) -> to ?: setOfNotNull(state.takeIf { declared.getValue(it).isNotEmpty() }) }.toSet()
                }
                created?.let { states += it }
                if (wrong.isNotEmpty()) {
                    val leaves = transitions.flatMap { if (it.creating) listOf(NONE) else it.from }.distinct().joinToString(", ")
                    val on = if (tracked.member.many) "a $name" else name
                    findings += ZflWalkFinding(
                        ZflWalkCheck.COMMAND_IN_WRONG_STATE, Severity.WARNING,
                        "${run.command} runs on $on in ${wrong.distinct().joinToString(" or ")}; it leaves only $leaves",
                        variantId = "", variantTitle = "", member = name, command = run.command, states = wrong.distinct(), sourceRef = sourceOf(run),
                    )
                }
                val changed = if (creates || kept == 0 && applied > 0) true else if (applied == 0) false else null
                return ZflWalkStep(run.command, run.trigger, name, before, states.statesOf(), taken.distinct(), kind) to changed
            }
            var didNothing = false
            val steps = walkOutcome(outcome, kind, instances, rules) { run -> move(run)?.also { (_, did) -> if (run == 0) didNothing = did == false } }
                ?: return Effect(emptyList(), emptyList(), null, false)
            return Effect(steps, findings, momentOf(instances, rules), didNothing)
        }

        private fun leaves(state: String, transitions: List<ZdlTransition>) = transitions.any { if (it.creating) state == NONE else state in it.from }

        /** The best answer to [rejection] that the flow has a branch for, where the run [index] of [outcome] is. */
        private fun bestAnswer(rejection: ZdlCommandOutcome, outcome: SequenceRunOutcome, index: Int): DeclaredAnswer {
            val place = answers.place(outcome, index)
            val top = outcome.runs.first()
            return (runOutcomes(top.command, top.trigger) + outcome).filter { it.runs.first().noop == null }.maxOf { option ->
                option.runs.indices.filter { answers.place(option, it) == place }.maxOfOrNull { answers.of(rejection, option, it) } ?: DeclaredAnswer.NONE
            }
        }

        /**
         * The steps of one [outcome], in the order of [operationsOf], or null when it cannot happen here: a condition is evaluated on
         * the states each member may have at that point, which it then narrows. A `noop` leaves the members of its bounded context as
         * its command found them, the calls it made there included (spec:dsl-kotlin/flow-explorer#fx-r15).
         */
        private fun walkOutcome(
            outcome: SequenceRunOutcome, kind: ZflWalkStepKind, instances: Map<String, MutableList<Set<String>>>, rules: MutableMap<String, Boolean>,
            move: (Int) -> Pair<ZflWalkStep, Boolean?>?,
        ): List<ZflWalkStep>? {
            val walked = arrayOfNulls<ZflWalkStep>(outcome.runs.size)
            val changed = mutableMapOf<Int, Boolean?>()
            val found = mutableMapOf<Int, Map<String, List<Set<String>>>>()
            // what a `call … returns` brought when that is not just the member as it is: null when the call failed
            val reads = mutableMapOf<Pair<Int, String>, List<Set<String>>?>()
            fun unchanged(run: Int): ZflWalkStep {
                val command = outcome.runs[run]
                val name = lifecycles.transitions(command.command)?.first?.member?.aggregate
                val states = name?.let { instances.getValue(it).statesOf() }.orEmpty()
                return ZflWalkStep(command.command, command.trigger, name, states, states, emptyList(), kind)
            }
            operationsOf(outcome).forEach { op ->
                when (op) {
                    is OutcomeOp.Enter -> found[op.run] = instances.mapValues { it.value.toList() }
                    is OutcomeOp.Move -> (move(op.run) ?: return null).let { (step, did) ->
                        walked[op.run] = step
                        changed[op.run] = did
                    }
                    is OutcomeOp.Mark -> when (val mark = op.mark) {
                        is SequenceAnswer -> {
                            // the steps of the variant are given; elsewhere a command called that does nothing answers nothing (spec:dsl-kotlin/flow-explorer#fx-r16)
                            val did = if (mark.callee in changed) changed[mark.callee] else true
                            if (did == mark.silent) return null
                            if (mark.silent && mark.member in instances) reads[mark.run to mark.member!!] = listOf(setOf(NONE))
                        }
                        is SequenceRead -> {
                            val callee = outcome.runs.indices.lastOrNull { it < mark.after && outcome.callers.getOrNull(it) == mark.run }
                            val member = instances[mark.member]
                            val key = mark.run to mark.member
                            val did = if (callee == null || callee !in changed) true else changed[callee]
                            // a command that does nothing brings no member
                            if (mark.failed) reads[key] = null
                            else if (member != null && did == false) reads[key] = listOf(setOf(NONE))
                            else if (member != null && did == null) reads[key] = member.map { it + NONE }
                            else reads.remove(key)
                        }
                        is SequenceDecision -> {
                            val rule = mark.condition?.rule
                            if (rule != null) {
                                if (rules.getOrPut(rule) { mark.holds } != mark.holds) return null
                            } else mark.condition?.let { condition ->
                                if (!decide(condition, mark.holds, instances) { member -> if (mark.run to member in reads) reads[mark.run to member] ?: emptyList() else null }) return null
                            }
                            if (mark.noop != null && mark.holds) {
                                val command = outcome.runs[mark.run].command
                                val own = lifecycles.systemOfCommand(command)
                                found.getValue(mark.run).forEach { (name, states) ->
                                    if (own == null || lifecycles.systemOf(name) == own) instances.getValue(name).let { it.clear(); it += states }
                                }
                                outcome.runs.indices.filter { it == mark.run || isUnder(it, mark.run, outcome) && !lifecycles.isForeign(outcome.runs[it].command, command) }
                                    .forEach { walked[it] = unchanged(it) }
                            }
                        }
                    }
                }
            }
            return outcome.runs.indices.map { walked[it] ?: unchanged(it) }
        }

        /**
         * Whether [condition] can be [holds] on the possible states of the [instances], which keep only the ones that make it so when
         * that is one member's to say. [read] is what a call brought of a member, null when it is the member as it is, and no
         * instance at all when the call failed: nothing holds on it.
         */
        private fun decide(condition: ZflCondition, holds: Boolean, instances: Map<String, MutableList<Set<String>>>, read: (String) -> List<Set<String>>?): Boolean {
            class Part(val member: String, val ofRead: Boolean, val states: List<Set<String>>, val any: Boolean, nobody: Boolean?, val fits: (String) -> Boolean) {
                // `any A` holds when some instance fits, any other when each one does; `not any A` is every instance not in A, so it holds with none ([nobody])
                val canHold = nobody ?: (states.isNotEmpty() && if (any) states.any { it.any(fits) } else states.all { it.any(fits) })
                val canFail = nobody?.not() ?: (states.isEmpty() || if (any) states.none { it.all(fits) } else states.any { !it.all(fits) })
            }
            val known = condition.states.filter { it.member in instances }
            val parts = known.map { wanted ->
                val brought = read(wanted.member)
                val states = brought ?: instances.getValue(wanted.member).ifEmpty { listOf(setOf(NONE)) }
                val nobody = wanted.not.takeIf { wanted.any && brought == null && instances.getValue(wanted.member).isEmpty() }
                Part(wanted.member, brought != null, states, wanted.any && !wanted.not, nobody) { (it in wanted.states) != wanted.not }
            }
            // a member with no lifecycle: both ways
            val open = known.size < condition.states.size
            if (holds && parts.any { !it.canHold } || !holds && !open && parts.none { it.canFail }) return false
            fun narrow(part: Part, each: Boolean, keep: (String) -> Boolean) {
                val states = instances.getValue(part.member)
                if (!part.ofRead && (each || states.size == 1)) states.indices.forEach { states[it] = states[it].filter(keep).toSet() }
            }
            if (holds) parts.forEach { narrow(it, each = !it.any, it.fits) }
            else if (!open) parts.singleOrNull { it.canFail }?.let { part -> narrow(part, each = part.any) { !part.fits(it) } }
            return true
        }

        /**
         * The row of a method whose `from` holds [start], a creating row only for `none`; then, if its `to` is the `from` of another
         * row of the same method, that one too, in order, as the walk has no interleaving (spec:dsl-kotlin/state-machines#fv-r4,
         * spec:dsl-kotlin/flow-explorer#fx-g9). Null when no row applies.
         */
        private fun chain(
            start: String, transitions: List<ZdlTransition>, run: SequenceRun, taken: MutableList<ZflTakenTransition>, tracked: Tracked,
        ): Set<String>? = rowsFrom(start, transitions, run, taken, tracked, emptySet(), first = true)

        private fun rowsFrom(
            start: String, transitions: List<ZdlTransition>, run: SequenceRun, taken: MutableList<ZflTakenTransition>, tracked: Tracked,
            done: Set<ZdlTransition>, first: Boolean,
        ): Set<String>? {
            val rows = transitions.filter { it !in done && (if (it.creating) first && start == NONE else start in it.from) }
            if (rows.isEmpty()) return null
            fun follows(next: String) = transitions.any { other -> !other.creating && other !in done && other !in takenRows(rows, next) && next in other.from }
            val to = target(start, rows, run, taken, tracked, ::follows)
            // a state another row, not taken here, leaves: that row runs next, in the same command (the walk has no interleaving)
            return to.flatMap { state -> rowsFrom(state, transitions, run, taken, tracked, done + takenRows(rows, state), first = false) ?: setOf(state) }.toSet()
        }

        /** The rows that lead to [state]: the ones whose `to` has it, or that have none; all of them when the event names the state. */
        private fun takenRows(rows: List<ZdlTransition>, state: String): List<ZdlTransition> = rows.filter { it.to.isEmpty() || state in it.to }.ifEmpty { rows }

        /**
         * The row whose `to` names a state the run matches wins; else the state the run's events name, as an assumption (also for a
         * row with a single `to`: spec:dsl-kotlin/flow-explorer#fx-s5); a row `to` that no event names is kept, as an assumption, and
         * several of them stay possible, said in the result. The state an earlier row of a chain leaves for another row is declared.
         */
        private fun target(
            start: String, rows: List<ZdlTransition>, run: SequenceRun, taken: MutableList<ZflTakenTransition>, tracked: Tracked, follows: (String) -> Boolean,
        ): Set<String> {
            val names = names(run)
            val candidates = rows.flatMap { it.to.ifEmpty { listOf(start) } }.distinct()
            val named = rows.filter { row -> row.to.any { nameMatches(it, names) } }
            val declared = outcomeTargets(start, candidates, rows.first().outcomes, run.events)
            val (to, assumption) = when {
                rows.all { it.to.isEmpty() } -> setOf(start) to null
                selectedRejection(start, rows.first().outcomes, run.events) != null -> setOf(start) to null
                candidates.all(follows) -> candidates.toSet() to null
                declared != null -> declared to null
                named.isNotEmpty() -> named.flatMap { row -> longestMatches(row.to, names) }.toSet() to null
                else -> longestMatches(tracked.machine.states, names).takeIf { it.isNotEmpty() }?.let { it to ZflAssumption.NAMED_BY_EVENT }
                    ?: (candidates.toSet() to if (candidates.size == 1) null else ZflAssumption.OPEN)
            }
            to.forEach { taken += ZflTakenTransition(run.command, start, it, assumption) }
            return to
        }

        private fun names(run: SequenceRun) = (listOfNotNull(run.outcome) + run.events + run.responses).map(::normalizedName)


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
        /** How many completions are looked at for each walk that a variant may have. */
        private const val COMPLETIONS_PER_WALK = 16
    }
}
