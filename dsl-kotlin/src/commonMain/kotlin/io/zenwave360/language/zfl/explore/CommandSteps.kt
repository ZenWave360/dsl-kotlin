package io.zenwave360.language.zfl.explore

import io.zenwave360.language.eventflow.view.SequenceAnswer
import io.zenwave360.language.eventflow.view.SequenceDecision
import io.zenwave360.language.eventflow.view.SequenceRead
import io.zenwave360.language.eventflow.view.SequenceRun
import io.zenwave360.language.eventflow.view.SequenceRunOutcome
import io.zenwave360.language.zdl.statemachine.ZdlAnswerKind
import io.zenwave360.language.zdl.statemachine.ZdlCommandOutcome
import io.zenwave360.language.zdl.statemachine.ZdlTransition
import io.zenwave360.language.zfl.explore.ZflFlowExplorer.Companion.NONE
import io.zenwave360.language.zfl.semantic.ZflActionStep
import io.zenwave360.language.zfl.semantic.ZflCallStep
import io.zenwave360.language.zfl.semantic.ZflCondition
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.ZflNoopStep
import io.zenwave360.language.zfl.semantic.ZflSignalStep

/**
 * What a command does in one step, an outcome at a time (spec:dsl-kotlin/flow-explorer#fx-r15): the rows it takes, the answer it gives, its
 * conditions and reads, and what a `noop` undoes. The explorer and the walk both run their commands here, so a command does the same in the two.
 */
internal class CommandSteps(
    private val semantics: Semantics,
    private val flow: ZflFlow,
    private val lifecycles: ZflLifecycles,
    /** Whether a [Branch] keeps what each run found and left ([Branch.trail]). */
    private val traced: Boolean = false,
) {
    val tracked: List<Tracked> = lifecycles.members.values.toList()
    val names: List<String> = tracked.map { it.member.aggregate }
    val indexOf: Map<String, Int> = names.withIndex().associate { it.value to it.index }
    private val answers = DeclaredAnswers(flow, lifecycles::answers)

    /** The commands some step ran past their conditions. */
    val passed = mutableSetOf<String>()

    /** One instance of a member, by its place, that a row took from a state, null for a new one, to another. */
    data class Move(val instance: Int, val from: String?, val to: String)

    /** What a run did to a [member], by index: each of the [moves] of one row. */
    data class Change(val run: Int, val member: Int, val moves: List<Move>)

    /** A row that took [from] to [to]; [guess] says why that is not certain. */
    data class Taken(val from: String, val to: String, val guess: Guess?)

    enum class Guess { NAMED_BY_EVENT, OPEN }

    /**
     * What a run did to its [member], by index: the instances as it found and as it left them, the rows it took, one after another, the
     * instances with a row to take ([applied]), and the ones, with their state, where it can do nothing and nothing is declared ([outside]):
     * they are outside every `from`, or, when there is a [refusal], in a state where it cannot emit what the flow says.
     */
    class Ran(
        val member: Int, val before: List<String>, val after: List<String>, val taken: List<List<Taken>>, val applied: Set<Int>, val outside: Map<Int, String>, val refusal: String? = null,
    )

    private val commandLines: Map<String, Int> by lazy { flow.commands.asReversed().associate { it.name to (it.occurrences.firstOrNull()?.sourceRef?.line ?: it.sourceRef.line) } }

    fun lineOfCommand(command: String): Int? = commandLines[command]

    /** An outcome as text, the same for a state that goes on with it and for the step that chose it. */
    private fun outcomeText(option: SequenceRunOutcome): String = option.runs.joinToString(" → ") { run ->
        run.command + run.outcome?.let { " [$it]" }.orEmpty() + (run.events + run.responses).takeIf { it.isNotEmpty() }?.joinToString(", ", " (", ")").orEmpty()
    }

    fun ruleNote(rule: String, holds: Boolean) = "rules($rule)" + if (holds) " holds" else " does not hold"

    /** [whole] is the outcome with all that its runs emit, where [option] has one event of a line: what a command does depends on all of them (spec:dsl-kotlin/flow-explorer#fx-s4). */
    inner class Plan(val option: SequenceRunOutcome, val whole: SequenceRunOutcome = option) {
        val ops: List<OutcomeOp> = operationsOf(option)
        /**
         * The outcome of a variant, which has the events of an `emits A, B` line one by one, with the whole line: a plan for each of the lines
         * that emit its event, as they are alternatives.
         */
        val lines: List<Plan> by lazy { linesOf(option).map { Plan(option, it) } }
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
    class Pause(val op: Int, val owner: Int, val member: Int?, val used: List<String>)

    /** [silent] are the runs of the step that did nothing, outside the `from` of their rows; [pause] is where the step stopped. */
    data class Branch(
        /** The states of the instances of each member. An instance keeps its place through a step: a new one goes last, and one undone is [GONE]. */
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
        /** For each run of a method that says where a failure or an event is possible, by its place, the state it found and the [choices] in it, whether the method can answer or emit there what the branch says. */
        val possible: Map<String, Boolean> = emptyMap(),
        /** The places of [possible] where the run did nothing, as it cannot do there what the branch says. */
        val refused: Set<String> = emptySet(),
        /** The rows taken, with the run that took each. */
        val rows: List<Pair<Int, String>> = emptyList(),
        /** What the runs changed in this step, in order, and in the steps [before] it: what a `noop` undoes. */
        val changes: List<Change> = emptyList(),
        val before: List<Change> = emptyList(),
        /** The runs that finished in a step before and whose events wait for the end of the command. */
        val held: Set<Int> = emptySet(),
        /** What each run did to its member; only when the steps are traced. */
        val trail: Map<Int, Ran> = emptyMap(),
    ) {
        /** The states of the instances there are of a member. */
        fun states(member: Int): List<String> = present(members[member])
    }

    /**
     * The next row of the run [owner] of [option], which took the rows [used] and stopped at the operation [op]: the one whose `from` holds
     * the state of its [member] now, which may no longer be the state the row before left (another step came between). When none holds,
     * the run is silent: nothing changes, its events and those of its callers are never emitted, and the step says so as E5. Else the
     * run's own events come with its last row.
     */
    fun nextRow(initial: Branch, option: SequenceRunOutcome, op: Int, owner: Int, index: Int, used: List<String>, topLine: Int?): List<Branch> {
        val run = option.runs[owner]
        val (member, transitions) = lifecycles.transitions(run.command) ?: return emptyList()
        val answer = answerOf(option, owner, transitions)
        val name = names[index]
        val current = initial.members[index]
        fun rowsAt(state: String) = answer.rows.filter { !it.creating && it.path !in used && state in it.from }
        val moved = current.map { state ->
            rowsAt(state).takeIf { it.isNotEmpty() }?.let { rows ->
                if (answer.failures != null) failureTargets(state, answer.failures, transitions, used, run.command) else rowTargets(state, rows, answer.rows, used, answer.run, member, name)
            }
        }
        if (moved.all { it == null }) {
            val shown = initial.states(index).sorted().joinToString(" or ").ifEmpty { NONE }
            val rest = transitions.filter { !it.creating && it.path !in used }.flatMap { it.from }.distinct().joinToString(", ")
            val found = ZflStepFinding(ZflExplorationChecks.E5, "the next row of ${run.command} found $name in $shown, outside every from: $rest", lineOfRun(owner, option, topLine), name,
                ZflStoryParts("the next row of ${run.command} finds $name in $shown", "$name in one of $rest"))
            return listOf(
                initial.copy(
                    assumed = initial.assumed + "continuation: ${run.command} on $name in $shown; no row applies, no state change, its events are not emitted",
                    silent = initial.silent + owner, found = initial.found + found,
                ),
            )
        }
        val possible = initial.possible + listOfNotNull(possibleAt(initial, index, option, owner, transitions, used, member.member.many))
        return combine(current, null, moved).map { to ->
            val ran = initial.trail[owner]
            initial.copy(
                members = initial.members.toMutableList().also { it[index] = to.instances }, assumed = initial.assumed + to.assumptions, pause = to.pending?.let { Pause(op, owner, index, it) },
                rows = initial.rows + to.rows.map { owner to it }, possible = possible, changes = initial.changes + changesOf(owner, index, to.moves),
                trail = if (ran == null) initial.trail else initial.trail + (owner to Ran(index, ran.before, to.instances, ran.taken + listOf(to.taken), ran.applied, ran.outside, ran.refusal)),
            )
        }
    }

    /** [run] from the start to the end, each run taking its rows one after another with no other step in between. */
    fun runThrough(initial: Branch, plan: Plan, topLine: Int?): List<Branch> {
        var open = run(initial, plan, topLine, 0)
        while (open.any { it.pause != null }) {
            open = open.flatMap { branch ->
                val pause = branch.pause ?: return@flatMap listOf(branch)
                val going = branch.copy(pause = null)
                val next = if (pause.member == null) listOf(going) else nextRow(going, plan.option, pause.op, pause.owner, pause.member, pause.used, topLine)
                next.flatMap { run(it, plan, topLine, pause.op + 1) }
            }
        }
        return open
    }

    /** Whether the run [index] belongs to another bounded context than the run [caller]: what it did is not undone with the caller. */
    fun isForeign(index: Int, caller: Int, option: SequenceRunOutcome): Boolean =
        lifecycles.isForeign(option.runs[index].command, option.runs[caller].command)

    /** Whether [index] is the run [run] or one it called, at any depth, in its bounded context: one transaction with it. */
    fun isOwn(index: Int, run: Int, option: SequenceRunOutcome): Boolean = index == run || isUnder(index, run, option) && !isForeign(index, run, option)

    /**
     * The [branch] without what the run [run] and its calls to its own bounded context changed: in every step for a `noop`
     * ([everyStep]), in this one for a command that does nothing (spec:dsl-kotlin/flow-explorer#fx-r16).
     */
    private fun undo(branch: Branch, run: Int, option: SequenceRunOutcome, everyStep: Boolean): Branch {
        val (before, keptBefore) = branch.before.partition { everyStep && isOwn(it.run, run, option) }
        val (now, kept) = branch.changes.partition { isOwn(it.run, run, option) }
        val members = branch.members.toMutableList()
        (before + now).groupBy { it.member }.forEach { (member, changes) -> members[member] = setBack(members[member], changes) }
        val trail = if (!traced) branch.trail else branch.trail.mapValues { (index, ran) ->
            if (index == run || !isOwn(index, run, option)) ran else Ran(ran.member, members[ran.member], members[ran.member], emptyList(), emptySet(), ran.outside, ran.refusal)
        }
        return branch.copy(members = members, before = keptBefore, changes = kept, trail = trail)
    }

    /**
     * The [states] of the instances of a member without the [changes] of a command, the last one first: an instance goes back to what it was
     * before one only when it still has the state that one left it in, and one the command created is [GONE]. One that another step
     * changed since then stays, as do the instances of the others, whatever their state (spec:dsl-kotlin/flow-explorer#fx-s13).
     */
    fun setBack(states: List<String>, changes: List<Change>): List<String> {
        val back = states.toMutableList()
        changes.asReversed().forEach { change -> change.moves.forEach { if (back[it.instance] == it.to) back[it.instance] = it.from ?: GONE } }
        return back
    }

    private fun changesOf(run: Int, member: Int, moves: List<Move>): List<Change> =
        moves.filter { it.from != it.to }.let { if (it.isEmpty()) emptyList() else listOf(Change(run, member, it)) }

    /**
     * A run is skipped when a run that called it, at any depth, is silent, unless it is of another bounded context and had run by then,
     * or when a sibling before it, or one of the calls under that sibling, is [Branch.unanswered]. One that finished in a step before did run.
     */
    fun skipped(index: Int, option: SequenceRunOutcome, branch: Branch): Boolean {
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

    /**
     * The runs of a step that did their work and emit: not silent, not [skipped], and not undone by a `noop` that called them.
     * A silent run does not stop its callers (spec:dsl-kotlin/flow-explorer#fx-r15), unless it is [Branch.unanswered].
     */
    fun keptRuns(option: SequenceRunOutcome, branch: Branch): List<Int> = option.runs.indices.filter { index ->
        index !in branch.silent && index !in branch.muted && branch.unanswered.none { isUnder(it, index, option) } && !skipped(index, option, branch) && !undone(index, option, branch.noops)
    }

    /** Whether one of the runs [noops], which ended in a `noop`, called the run [index] in its bounded context: what it did is undone, and it emits nothing. */
    fun undone(index: Int, option: SequenceRunOutcome, noops: Collection<Int>): Boolean = noops.any { isUnder(index, it, option) && !isForeign(index, it, option) }

    /** Runs the operations of [plan] from [from] on, until one stops for a later step; a branch whose conditions are not the outcome's is dropped. */
    fun run(initial: Branch, plan: Plan, topLine: Int?, from: Int): List<Branch> {
        val option = plan.option
        var branches = listOf(initial)
        for (index in from until plan.ops.size) {
            val op = plan.ops[index]
            branches = branches.flatMap { branch ->
                // a run that stopped holds what comes after it; what a silent run called does not run
                if (branch.pause != null || halted(op, option, branch)) listOf(branch) else when (op) {
                    is OutcomeOp.Enter -> listOf(branch.copy(entered = branch.entered + op.run))
                    is OutcomeOp.Move -> {
                        passed += option.runs[op.run].command
                        applyRun(branch, plan.whole, op.run, index, lineOfRun(op.run, option, topLine))
                    }
                    is OutcomeOp.Mark -> when (val mark = op.mark) {
                        is SequenceDecision -> listOfNotNull(decide(branch, mark, option))
                        is SequenceRead -> listOf(read(branch, mark, option, index))
                        is SequenceAnswer -> listOfNotNull(answer(branch, mark))
                    }
                }
            }.let { made -> if (made.size < 2) made else made.distinctBy { listOf(it.members, it.assumed, it.silent, it.pause?.op, it.pause?.used, it.noops, it.rules, it.reads, it.muted, it.declared, it.possible, it.rows, it.changes, it.before) } }
        }
        branches = branches.filter { branch -> branch.pause?.let { plan.contradicts(it) } != true }
        return branches
    }

    /**
     * The [branches] of a step, by outcome, without the ones where a command does not do what its ZDL declares for the state it
     * found, when another does (spec:dsl-kotlin/command-outcomes#co-r10), and without the ones where it answers a failure, or emits an event, that is
     * not possible in that state, when it has another answer there with the same [choices] (spec:dsl-kotlin/command-outcomes#co-r9).
     */
    fun <T> asDeclared(branches: List<Pair<T, Branch>>): List<Pair<T, Branch>> =
        branches.flatMap { it.second.declared.keys }.distinct().fold(possible(branches)) { left, place ->
            val best = left.maxOf { it.second.declared[place] ?: DeclaredAnswer.NONE }
            left.filter { (_, branch) -> (branch.declared[place] ?: best) == best }
        }

    private fun <T> possible(branches: List<Pair<T, Branch>>): List<Pair<T, Branch>> {
        if (branches.all { (_, branch) -> branch.possible.values.all { it } }) return branches
        val answered = branches.flatMap { (_, branch) -> branch.possible.filterValues { it }.keys }.toSet()
        // a command that has an answer it cannot give there, and does nothing for it, does not give another it cannot give either
        val refused = branches.flatMap { (_, branch) -> branch.refused }.toSet() - answered
        return branches.filter { (_, branch) -> branch.possible.none { (place, can) -> !can && (place in answered || place in refused && place !in branch.refused) } }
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
            val instances = branch.reads[read] ?: branch.states(index)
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
        // a command that does nothing brings no member
        val callee = option.runs.indices.lastOrNull { it < read.after && option.callers.getOrNull(it) == read.run }
        if (callee in branch.silent) return branch.copy(reads = branch.reads + (key to listOf(NONE)))
        val system = flow.commands.firstOrNull { it.name == option.runs[read.run].command }?.system
        if (semantics.crossContextRead == CrossContextRead.ATOMIC || system == lifecycles.systemOf(read.member)) return branch.copy(reads = branch.reads - key)
        return branch.copy(reads = branch.reads + (key to branch.states(member).sorted()), pause = Pause(op, read.run, null, emptyList()))
    }

    /** The line of a run: the when or timer for the command itself, the call line for a command that another called. */
    fun lineOfRun(index: Int, option: SequenceRunOutcome, topLine: Int?): Int? {
        val caller = option.callers.getOrNull(index) ?: return topLine
        return callSteps(option.runs[caller].command).firstOrNull { it.action == option.runs[index].command }?.line ?: lineOfCommand(option.runs[caller].command)
    }

    /** [option] with the events of a whole line in each run that has one of them, for each of the lines that may be. A run that ends with what its call emits has the line of that call. */
    private fun linesOf(option: SequenceRunOutcome): List<SequenceRunOutcome> {
        val lines = option.runs.indices.map { lineEvents(option, it) }
        fun source(index: Int): Int = if (lines[index].isNotEmpty()) index
        else option.runs.indices.firstOrNull { option.callers.getOrNull(it) == index && option.runs[it].events == option.runs[index].events }?.let(::source) ?: index
        val sources = option.runs.indices.map(::source)
        return sources.distinct().filter { lines[it].isNotEmpty() }.fold(listOf(option)) { ways, from ->
            ways.flatMap { way -> lines[from].map { events -> way.copy(runs = way.runs.mapIndexed { index, run -> if (sources[index] == from) run.copy(events = events) else run }) } }
        }
    }

    /** The events of each line of its command that the run [index] may have emitted its own with; none when no line has them. */
    private fun lineEvents(option: SequenceRunOutcome, index: Int): List<List<String>> {
        val run = option.runs[index]
        if (run.events.isEmpty() || run.outcome != null) return emptyList()
        val command = flow.commands.firstOrNull { it.name == run.command } ?: return emptyList()
        val calls = option.runs.indices.filter { option.callers.getOrNull(it) == index }
        // an `on` emits its own events, all of them
        fun List<ZflCallStep>.emitted(): Boolean = any { call ->
            call.handlers.any { on -> on.signal?.emits == true && on.signal.events == run.events && calls.any { option.runs[it].command == call.action && on.endOutcome in option.runs[it].let { called -> called.events + called.responses } } }
        }
        if (callSteps(run.command).emitted()) return listOf(run.events)
        val occurrences = command.occurrences.filter { if (run.trigger == null) it.triggers.isEmpty() else run.trigger in it.triggers }.ifEmpty { command.occurrences }
        val steps = occurrences.map { it.steps.ifEmpty { command.steps } }.ifEmpty { listOf(command.steps) }
        val lines = steps.flatMap { own ->
            own.withIndex().filter { (_, step) -> step is ZflSignalStep && step.emits && step.eventIndex == 0 && "outcome" !in step.options }.map { (at, first) ->
                val line = own.drop(at).withIndex().takeWhile { (next, step) -> step is ZflSignalStep && step.emits && (next == 0 || step.eventIndex > 0) }.map { (it.value as ZflSignalStep).endOutcome }
                line to reached(option, index, own, at, first as ZflSignalStep)
            }
        }.filter { (line, _) -> line.containsAll(run.events) }
        return (lines.filter { it.second }.ifEmpty { lines }).map { it.first }.distinct()
    }

    /** Whether the run [index] got to [line], the step [at] of its [steps], and no further, by the conditions it went through and the calls it made. */
    private fun reached(option: SequenceRunOutcome, index: Int, steps: List<ZflActionStep>, at: Int, line: ZflSignalStep): Boolean {
        val decided = option.marks.filterIsInstance<SequenceDecision>().filter { it.run == index && it.condition != null }.associate { it.line to it.holds }
        if (line.condition != null && decided[line.line] != true) return false
        fun passed(step: ZflActionStep, before: Boolean): Boolean = when {
            step is ZflSignalStep && step.condition != null && step.line != line.line -> decided[step.line] == if (before) false else null
            step is ZflNoopStep && step.condition != null -> decided[step.line] == if (before) false else null
            step is ZflCallStep && step.condition != null -> (step.line in decided) == before
            else -> true
        }
        if (steps.withIndex().any { (other, step) -> other != at && !passed(step, other < at) }) return false
        val called = steps.filterIsInstance<ZflCallStep>().filter { !it.async }
        if (called.any { call -> call.handlers.any { it.chainedCall != null } }) return true
        val made = steps.take(at).count { it is ZflCallStep && !it.async && (it.condition == null || decided[it.line] == true) }
        return option.runs.indices.count { option.callers.getOrNull(it) == index } == made
    }

    private val callStepsOf = mutableMapOf<String, List<ZflCallStep>>()

    fun callSteps(command: String): List<ZflCallStep> = callStepsOf.getOrPut(command) {
        fun scan(steps: List<ZflActionStep>): List<ZflCallStep> = steps.filterIsInstance<ZflCallStep>().flatMap { call ->
            listOf(call) + call.handlers.flatMap { handler -> handler.chainedCall?.let { scan(listOf(it)) }.orEmpty() }
        }
        flow.commands.firstOrNull { it.name == command }?.let { found -> scan(found.steps) + found.occurrences.flatMap { scan(it.steps) } }.orEmpty()
    }

    /**
     * [used] are the rows run when others follow in later steps (spec:dsl-kotlin/flow-explorer#fx-g9); null when this is the last. [rows] are the ones taken here.
     * With [stays] it is no state to go to: its outcome, one with no `to`, leaves any instance in the state it has.
     */
    private class Target(
        val state: String, val assumption: String?, val used: List<String>? = null, val outcome: String? = null, val rows: List<String> = emptyList(), val guess: Guess? = null, val stays: Boolean = false,
    )

    private fun applyRun(branch: Branch, option: SequenceRunOutcome, runIndex: Int, op: Int, line: Int?): List<Branch> {
        val (member, transitions) = lifecycles.transitions(option.runs[runIndex].command) ?: return listOf(branch)
        val possible = indexOf[member.member.aggregate]?.let { possibleAt(branch, it, option, runIndex, transitions, emptyList(), member.member.many) }
        val emission = emissionOf(option, runIndex, transitions)
        val refused = possible?.second == false && branch.members[indexOf.getValue(member.member.aggregate)].let { if (member.member.many) it + NONE else it }.any(emission::refusedAt)
        val made = applyRows(branch, option, runIndex, op, line, member, transitions, emission)
        // a command that does nothing answers nothing, unless that is for what the flow says it emits: another branch of the flow takes its place
        return if (possible == null) made else made.map {
            if (runIndex !in it.silent) it.copy(possible = it.possible + possible)
            else if (refused) it.copy(possible = it.possible + possible, refused = it.refused + possible.first)
            else it
        }
    }

    /** The entry of [Branch.possible] for the run [run], which took the rows [used] before; null when no outcome of its method says where an answer is possible. */
    private fun possibleAt(branch: Branch, index: Int, option: SequenceRunOutcome, run: Int, transitions: List<ZdlTransition>, used: List<String>, many: Boolean): Pair<String, Boolean>? {
        if (transitions.first().outcomes.none { it.success || it.error != null || it.events.isNotEmpty() }) return null
        val states = branch.states(index)
        val found = if (many && used.isEmpty() && transitions.any { it.creating }) states + NONE else states
        return "${answers.place(option, run)} in ${states.sorted()} ${choices(option, run)}" to canAnswer(option, run, found, transitions, used)
    }

    /**
     * What happens inside the run [index], whatever it answers itself: what the commands it calls answer, at any depth, and what its conditions
     * and theirs decide. An answer that comes with other choices is no alternative: it does not say what the command does with these.
     */
    private fun choices(option: SequenceRunOutcome, index: Int): List<String> {
        val calls = option.runs.indices.filter { isUnder(it, index, option) }
        return calls.map { "${it - index} ${option.runs[it]}" } + option.marks.filter { it.run == index || it.run in calls }.mapNotNull { mark ->
            when (mark) {
                is SequenceDecision -> "${mark.run - index} ${mark.condition?.text} ${mark.holds} ${mark.noop} ${mark.line}"
                is SequenceRead -> "${mark.run - index} ${mark.member} ${mark.failed}"
                // the walk has outcomes that do not say that a call answered, only that it did nothing
                is SequenceAnswer -> if (mark.silent) "${mark.callee - index} silent" else null
            }
        }
    }

    /**
     * Whether the run [index] can answer what it does on a member in [states]: a failure with `@failure`s needs one that [holds] in
     * a state, or in one its rows go through on their way to another row (spec:dsl-kotlin/command-outcomes#co-r9). One with no `@failure` can
     * be answered anywhere. The events a run emits decide by themselves, and so does a success it answers ([Emission]).
     */
    private fun canAnswer(option: SequenceRunOutcome, index: Int, states: List<String>, transitions: List<ZdlTransition>, used: List<String>): Boolean {
        val run = option.runs[index]
        if (used.isEmpty()) emissionOf(option, index, transitions).let { emission -> if (emission.declared && !emission.fails) return states.none(emission::refusedAt) || states.any(emission::runsAt) }
        val known = lifecycles.answers(run.command) ?: return true
        if (run.events.isNotEmpty() || run.responses.any { known.kindOf(it) == ZdlAnswerKind.SUCCESS }) return true
        val names = known.failuresNamed(run.responses)
        if (names.isEmpty()) return true
        return names.any { name ->
            val declared = transitions.first().outcomes.filter { it.isNamed(setOf(name)) }
            declared.isEmpty() || unheard(option, index, declared, setOf(name)).any { outcome -> states.any { holds(outcome, it, transitions, used) } }
        }
    }

    /** The state [at] and, when rows chain, the ones that a command which took the rows [used] goes through from there on its way to another row. */
    private fun through(transitions: List<ZdlTransition>, at: String, used: List<String>): Set<String> =
        if (semantics.rowChaining == RowChaining.ALTERNATIVES) setOf(at)
        else rowsAt(transitions, at, used).flatMap { row ->
            row.to.filter { it != at && rowsAt(transitions, it, used + row.path).isNotEmpty() }.flatMap { through(transitions, it, used + row.path) }
        }.toSet() + at

    /**
     * Whether [outcome] is of a command that finds the state [at] and took the rows [used] (spec:dsl-kotlin/command-outcomes#co-r9): its `from` holds
     * it or, with none, a row that applies there leads to its `to`; with neither, it is of every state. When rows chain, so are the states they go through.
     */
    private fun holds(outcome: ZdlCommandOutcome, at: String, transitions: List<ZdlTransition>, used: List<String> = emptyList()): Boolean =
        if (outcome.from == null && outcome.to == null) true
        else through(transitions, at, used).any { state -> outcome.from?.contains(state) ?: rowsAt(transitions, state, used).any { outcome.to in it.to } }

    /** [names] that a run emits, together, or a success it [answers] by its type, and the outcomes that hold them. */
    private class Held(val names: List<String>, val holders: List<ZdlCommandOutcome>, val answers: Boolean = false) {
        val text: String get() = if (names.isEmpty()) "succeed" else (if (answers) "answer " else "emit ") + names.joinToString(", ")
    }

    /**
     * Where a run can emit what the flow says it does (spec:dsl-kotlin/command-outcomes#co-r9). [ways] are the events, several when the run does
     * not say which: each is the events with the outcomes that hold all of them or, when none does, each event that some outcome holds with
     * its own, as they are emitted together. A success with no event is one with the `@success`es. What no outcome holds is possible everywhere.
     * A failure answered by its error ([fails]) is refused only where no outcome of the method holds: elsewhere another answer may take its place ([possible]).
     */
    private inner class Emission(private val transitions: List<ZdlTransition>, private val ways: List<List<Held>>, val fails: Boolean = false) {
        /** Whether an outcome says where that is possible. */
        val declared = ways.isNotEmpty() && ways.all { it.isNotEmpty() }
        private val states = mutableMapOf<String, Boolean>()

        /** What cannot be emitted in [state], of each of the [ways]. */
        private fun lacking(state: String): List<List<Held>> = ways.map { way -> way.filter { held -> held.holders.none { holds(it, state, transitions) } } }

        /** Whether a row leaves [state] and some of what the run does has no outcome that holds there. */
        fun refusedAt(state: String): Boolean = declared && states.getOrPut(state) { rowsAt(transitions, state, emptyList()).isNotEmpty() && lacking(state).none { it.isEmpty() } &&
            (!fails || transitions.first().outcomes.none { holds(it, state, transitions) }) }

        /** Whether a row leaves [state] and the events may be emitted there. */
        fun runsAt(state: String): Boolean = rowsAt(transitions, state, emptyList()).isNotEmpty() && !refusedAt(state)

        /** The reasons why the ones of [states] that refuse the run do. */
        fun refusals(states: Collection<String>): List<Refusal> = states.distinct().filter(::refusedAt).map { state ->
            fun from(outcome: ZdlCommandOutcome) = outcome.from ?: transitions.filter { outcome.to in it.to }.flatMap { if (it.creating) listOf(NONE) else it.from }
            val lacking = lacking(state)
            Refusal(
                listOf(state),
                lacking.map { way -> way.groupBy { it.answers }.values.joinToString(" and ") { same -> Held(same.flatMap { it.names }.distinct(), emptyList(), same.first().answers).text } }.distinct().joinToString(" or "),
                lacking.flatMap { way -> way.flatMap { held -> held.holders.flatMap(::from) } }.distinct().ifEmpty { listOf("no state") },
            )
        }.groupBy { it.cannot to it.from }.values.map { same -> Refusal(same.flatMap { it.states }, same.first().cannot, same.first().from) }
    }

    /** Where a run cannot do what the flow says: the [states] with the same reason, what it [cannot] do in them and the ones it can do it [from]. */
    private class Refusal(val states: List<String>, val cannot: String, val from: List<String>)

    private fun emissionOf(option: SequenceRunOutcome, index: Int, transitions: List<ZdlTransition>): Emission {
        val emitted = emitted(option, index)
        val failures = if (emitted.isEmpty()) failuresOf(option, index, transitions) else null
        if (failures != null && failures.holders.isNotEmpty()) return Emission(transitions, listOf(listOf(failures)), fails = true)
        return Emission(transitions, emitted.map { events ->
            fun held(wanted: List<String>) = Held(wanted, transitions.first().outcomes.filter { it.events.containsAll(wanted) })
            if (events.isEmpty()) listOf(success(option, index, transitions)) else held(events).let { whole -> if (whole.holders.isNotEmpty()) listOf(whole) else events.map { held(listOf(it)) } }
        }.map { way -> way.filter { it.holders.isNotEmpty() } })
    }

    /** The failures that the run [index] answers by their error, with every `@failure` that may be one; null when it answers none, or one with no `@failure`. */
    private fun failuresOf(option: SequenceRunOutcome, index: Int, transitions: List<ZdlTransition>): Held? {
        val run = option.runs[index]
        val names = lifecycles.answers(run.command)?.failuresNamed(run.responses).orEmpty()
        if (run.events.isNotEmpty() || names.isEmpty()) return null
        val declared = names.map { name -> name to transitions.first().outcomes.filter { it.isNamed(setOf(name)) } }
        if (declared.any { (_, failures) -> failures.isEmpty() }) return null
        return Held(names.toList(), declared.flatMap { (name, failures) -> unheard(option, index, failures, setOf(name)) }.distinct(), answers = true)
    }

    /** The success that the run [index] answers by its type, or says nothing of, with every `@success` that may be it. */
    private fun success(option: SequenceRunOutcome, index: Int, transitions: List<ZdlTransition>): Held {
        val run = option.runs[index]
        val known = lifecycles.answers(run.command)
        val names = (run.responses + run.unheard).ifEmpty { known?.results.orEmpty().take(1) }
        val successes = transitions.first().outcomes.filter { it.success }
        return Held(names, successes.filter { it.returns == null || it.returns in names }.ifEmpty { successes }, answers = true)
    }

    /**
     * The events that the flow says the run [index] emits: its own, else the ones of its ZDL that it answers or that no `on` hears. The run
     * of a call that did nothing does not say what nobody heard: each event that could be is one of the lists. A list is empty for a success
     * that is answered by its type, or of a command of another system that nobody hears; a failure answered by its error is in none.
     */
    private fun emitted(option: SequenceRunOutcome, index: Int): List<List<String>> {
        val run = option.runs[index]
        if (run.events.isNotEmpty()) return listOf(run.events)
        val known = lifecycles.answers(run.command) ?: return emptyList()
        if (run.responses.isNotEmpty()) {
            val kinds = run.responses.map(known::kindOf)
            if (ZdlAnswerKind.SUCCESS in kinds) return listOf(run.responses.filter { known.kindOf(it) == ZdlAnswerKind.SUCCESS && it in known.events })
            if (ZdlAnswerKind.FAILURE in kinds) return listOf(run.responses.filter { it in known.failureEvents }).filter { it.isNotEmpty() }
            return if (ZdlAnswerKind.WRAPPED in kinds) listOf(emptyList()) else emptyList()
        }
        if (run.unheard.isNotEmpty()) return listOf(run.unheard.filter { it in known.events })
        if (option.marks.none { it is SequenceAnswer && it.callee == index && it.silent }) return if (run.command in lifecycles.external && run.noop == null) listOf(emptyList()) else emptyList()
        val caller = option.callers.getOrNull(index) ?: return emptyList()
        val answered = if (run.command !in lifecycles.external) flow.commands.firstOrNull { it.name == run.command }?.responses.orEmpty()
        else callSteps(option.runs[caller].command).filter { it.action == run.command }.flatMap { call -> call.handlers.map { it.endOutcome } }
        return known.unansweredSuccesses(answered)
    }

    /**
     * The [failures] that the answer [names] may be: without the ones whose event another `on` of the call hears, as those are answered
     * there. A command of the flow answers only the events it declares.
     */
    private fun unheard(option: SequenceRunOutcome, index: Int, failures: List<ZdlCommandOutcome>, names: Set<String>): List<ZdlCommandOutcome> {
        val run = option.runs[index]
        val caller = option.callers.getOrNull(index) ?: return failures
        val answered = flow.commands.firstOrNull { it.name == run.command }?.responses
        val heard = callSteps(option.runs[caller].command).filter { it.action == run.command }.flatMap { call -> call.handlers.map { it.endOutcome } }.filter { it !in names && (answered == null || it in answered) }
        return failures.filter { failure -> failure.events.none { it in names } && failure.events.any { it in heard } }.let { failures - it.toSet() }
    }

    /** The rows that a command which took the rows [used] can take from the state [at]. */
    private fun rowsAt(transitions: List<ZdlTransition>, at: String, used: List<String>) =
        transitions.filter { it.path !in used && if (it.creating) at == NONE && used.isEmpty() else at in it.from }

    private fun applyRows(branch: Branch, option: SequenceRunOutcome, runIndex: Int, op: Int, line: Int?, member: Tracked, transitions: List<ZdlTransition>, emission: Emission): List<Branch> {
        val run = option.runs[runIndex]
        val index = indexOf[member.member.aggregate] ?: return listOf(branch)
        val name = member.member.aggregate
        val current = branch.members[index]
        fun with(
            state: List<String>, assumption: List<String>, silent: Boolean = false, found: ZflStepFinding? = null, pending: List<String>? = null, rows: List<String> = emptyList(),
            moves: List<Move> = current.zip(state).map { (from, to) -> Move(0, from, to) }, taken: List<Taken> = emptyList(), applied: Set<Int> = emptySet(), outside: Map<Int, String> = emptyMap(),
        ): Branch {
            // outside its `from` a command does nothing: the calls it made to its own bounded context in this step are undone with it
            val done = if (silent) undo(branch, runIndex, option, everyStep = false)
            else branch.copy(members = branch.members.toMutableList().also { it[index] = state }, changes = branch.changes + changesOf(runIndex, index, moves))
            return done.copy(
                assumed = branch.assumed + assumption, silent = if (silent) branch.silent + runIndex else branch.silent, found = branch.found + listOfNotNull(found),
                pause = pending?.let { Pause(op, runIndex, index, it) }, rows = branch.rows + rows.map { runIndex to it },
                trail = if (!traced) done.trail else done.trail + (runIndex to Ran(index, if (silent) done.members[index] else current, if (silent) done.members[index] else state, listOf(taken), applied, outside,
                    emission.refusals(outside.values).takeIf { it.isNotEmpty() }?.joinToString(" and ", "it can ") { "${it.cannot} only from ${it.from.joinToString(", ")}" })),
            )
        }
        val answer = answerOf(option, runIndex, transitions)
        // a command that answers a failure does what its `@failure` says (spec:dsl-kotlin/zfl-language#zfl-x8)
        // where one of its rows applies; elsewhere it does what its ZDL declares, as any other
        if (answer.failures != null && (if (member.member.many) current + NONE else current).any(emission::runsAt)) {
            fun after(state: String) = failureTargets(state, answer.failures, transitions, emptyList(), run.command)
            val failed = current.map { state -> if (emission.runsAt(state)) after(state) else null }
            // a `[]` member: a failure with a `to` that a creating row has adds the instance in that state, any other adds none
            val (none, created) = (if (member.member.many && emission.runsAt(NONE)) after(NONE) else emptyList()).partition { it.state == NONE }
            val ways = (if (created.isEmpty()) emptyList() else combine(current, created, failed)) + if (created.isEmpty() || none.isNotEmpty()) combine(current, null, failed) else emptyList()
            val unchanged = if ((created.isEmpty() || none.isNotEmpty()) && failed.all { it == null }) listOf(with(current, emptyList())) else emptyList()
            return ways.map { with(it.instances, it.assumptions, pending = it.pending, rows = it.rows, moves = it.moves, taken = it.taken, applied = it.applied) } + unchanged
        }
        val answering = answer.run
        val rows = answer.rows
        /** The instances outside every `from` with nothing declared there, those that have a row of [moved] left out. */
        fun outside(moved: List<List<Target>?>): Map<Int, String> = if (!traced) emptyMap() else current.withIndex()
            .filter { (i, state) -> moved[i] == null && state != GONE && declaredRejections(state, transitions.first().outcomes).isEmpty() }.associate { it.index to it.value }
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
                    declared = made.declared + ("${answers.place(option, runIndex)} in ${branch.states(index).sorted()} ${rejections.map { it.path }}" to answer),
                ),
            )
        }
        /** The finding of a run that does nothing in [state]: where one of [found] is a state it cannot emit what the flow says in, or outside every `from` of its [rows]. */
        fun outside(state: String, rows: List<ZdlTransition>, found: Collection<String>): ZflStepFinding =
            if (found.any(emission::refusedAt)) {
                val refusals = emission.refusals(found)
                val leaves = rows.flatMap { if (it.creating) listOf(NONE) else it.from }.distinct()
                // the instances no row leaves; there is always one that does not exist, for a row that creates it
                val others = found.filter { it != NONE && !emission.refusedAt(it) }.distinct().sorted().joinToString(", ")
                fun clauses(end: (Refusal) -> String) = refusals.joinToString("; ") { "${it.states.sorted().joinToString(", ")}, where it cannot ${it.cannot}${end(it)}" }
                ZflStepFinding(ZflExplorationChecks.E5, "${run.command} reached while $name is ${clauses { ": only from ${it.from.joinToString(", ")}" }}${if (others.isEmpty()) "" else "; $others, outside every from: ${leaves.joinToString(", ")}"}", line, name,
                    ZflStoryParts("${run.command} runs while $name is ${clauses { "" }}${if (others.isEmpty()) "" else "; $others"}", "$name in one of ${refusals.flatMap { it.from }.distinct().joinToString(", ")}"))
            }
            else if (state == NONE && rows.none { it.creating }) ZflStepFinding(ZflExplorationChecks.E8, "${run.trigger ?: "a call"} runs ${run.command}, which leaves only ${rows.flatMap { it.from }.distinct().joinToString(", ")}, on $name that does not exist yet", line, name,
                ZflStoryParts("${run.trigger ?: "a call"} runs ${run.command} on $name before it exists", "$name created first: ${run.command} leaves only ${rows.flatMap { it.from }.distinct().joinToString(", ")}"))
            else ZflStepFinding(ZflExplorationChecks.E5, "${run.command} reached while $name is $state, outside every from: ${rows.flatMap { if (it.creating) listOf(NONE) else it.from }.distinct().joinToString(", ")}", line, name,
                ZflStoryParts("${run.command} runs while $name is $state", "$name in one of ${rows.flatMap { if (it.creating) listOf(NONE) else it.from }.distinct().joinToString(", ")}"))

        if (!member.member.many) {
            val state = current.single()
            val refused = emission.refusedAt(state)
            val targets = if (refused) null else targetsFor(state, rows, answering, member, name, allowOverwrite = true)
            if (targets == null) {
                declaredRejections(state, transitions.first().outcomes).takeIf { it.isNotEmpty() && semantics.outsideFromSyntax == OutsideFromSyntax.OUTCOMES }
                    ?.let { rejections -> return rejections.flatMap { rejected(listOf(it), "$name in $state") } }
                val creatingOnly = transitions.all { it.creating }
                val label = if (creatingOnly && !refused) "createWhenExists" else "outsideFrom"
                return listOf(with(current, listOf("$label: ${run.command} on $name in $state; no state change, no event"), silent = true, found = if (creatingOnly && !refused) null else outside(state, transitions, listOf(state)), outside = mapOf(0 to state)))
            }
            return targets.map { with(listOf(it.state), listOfNotNull(it.assumption, it.outcome?.let { o -> OUTCOME_NOTE + o }), pending = it.used, rows = it.rows, taken = listOf(Taken(state, it.state, it.guess)), applied = setOf(0)) }
        }

        // a `[]` member: a creating row adds an instance, any other applies to every instance in one of its `from` states
        val created = if (transitions.any { it.creating } && !emission.refusedAt(NONE)) targetsFor(NONE, rows, answering, member, name, allowOverwrite = false) else null
        val moved = current.map { if (emission.refusedAt(it)) null else targetsFor(it, rows, answering, member, name, allowOverwrite = false) }
        if (created == null && moved.all { it == null }) {
            val states = branch.states(index)
            val where = states.sorted().joinToString(", ").ifEmpty { NONE }
            // spec:dsl-kotlin/command-outcomes#co-r10: every instance in a state the method declares a rejection for, one of them per state
            val rejections = states.distinct().map { declaredRejections(it, transitions.first().outcomes) }
            if (states.isNotEmpty() && rejections.none { it.isEmpty() } && semantics.outsideFromSyntax == OutsideFromSyntax.OUTCOMES) {
                return rejections.fold(listOf(emptyList<ZdlCommandOutcome>())) { ways, declared -> ways.flatMap { way -> declared.map { way + it } } }.flatMap { rejected(it, "a $name in $where") }
            }
            return listOf(with(current, listOf("outsideFrom: ${run.command} on a $name in $where; no state change, no event"), silent = true, found = outside(if (states.isEmpty()) NONE else where, transitions, states + NONE),
                outside = outside(moved).ifEmpty { mapOf(-1 to NONE) }))
        }
        return combine(current, created, moved).map {
            with(it.instances, it.assumptions, pending = it.pending, rows = it.rows, moves = it.moves, taken = it.taken, applied = it.applied, outside = if (created == null) outside(moved).filterValues { !emission.refusedAt(it) } else emptyMap())
        }
    }

    /**
     * What a run says that picks its rows: the [run], with the events of its ZDL that it answers, and the [rows] with the outcomes that may be
     * it, without the failures that are a branch of their own; or the [failures] it answers, as its ZDL declares them.
     */
    private class Answer(val run: SequenceRun, val rows: List<ZdlTransition>, val failures: List<ZdlCommandOutcome>? = null)

    /**
     * What the run [index] answers, by its ZDL method (spec:dsl-kotlin/zfl-language#zfl-x8), whether the flow declares its command or not. The
     * events a run emits decide by themselves, and so does the flow when the method cannot be read (spec:dsl-kotlin/command-outcomes#co-r9).
     */
    private fun answerOf(option: SequenceRunOutcome, index: Int, transitions: List<ZdlTransition>): Answer {
        val run = option.runs[index]
        val known = lifecycles.answers(run.command)
        if (known == null || run.events.isNotEmpty()) return Answer(run, transitions)
        val (successes, others) = run.responses.partition { known.kindOf(it) == ZdlAnswerKind.SUCCESS }
        if (successes.isEmpty() && others.any { known.kindOf(it) == ZdlAnswerKind.FAILURE }) {
            val names = known.failuresNamed(others)
            return Answer(run, transitions, unheard(option, index, transitions.first().outcomes.filter { it.isNamed(names) }, names))
        }
        // an event of its ZDL is what the row that is taken emits; a result takes the outcomes of a success, whatever they emit
        val events = successes.filter { it in known.events }
        val results = (successes + run.unheard).filter { it in known.results }
        if (events.isEmpty() && results.isNotEmpty()) {
            return Answer(run, transitions.map { row -> row.copy(outcomes = row.outcomes.filter { it.success && (it.returns == null || it.returns in results) }.map { it.copy(events = emptyList()) }) })
        }
        // one that no `on` handles says where the row goes only when it names a state or an outcome of the rows
        val unheard = run.unheard.map(::normalizedName).let { names ->
            run.unheard.takeIf { it.isNotEmpty() && transitions.any { row -> row.to.any { state -> nameMatches(state, names) } || row.outcomes.any { o -> o.success && o.events.containsAll(run.unheard) } } }
        }.orEmpty()
        // the failures with an outcome of their own: the ones it answers for a command of the flow, all of them for one of another system
        val external = run.command in lifecycles.external
        val own = if (external) (known.failures + known.failureEvents).toSet() else known.failuresNamed(flow.commands.firstOrNull { it.name == run.command }?.responses.orEmpty())
        return Answer(
            run.copy(events = events + unheard, responses = if (external && run.responses.isEmpty() && known.wrapped.none { it in known.parts }) known.results else run.responses),
            if (own.isEmpty()) transitions else transitions.map { row -> row.copy(outcomes = row.outcomes.filterNot { it.isNamed(own) }) },
        )
    }

    /** Whether this is a failure with its error, or one of its events, in [names]. */
    private fun ZdlCommandOutcome.isNamed(names: Set<String>) = !success && (error in names || events.any { it in names })

    /**
     * Where a command that answers one of the [failures] leaves [state], each an alternative (spec:dsl-kotlin/command-outcomes#co-r9): the `to` of
     * each that a row here has, the same state for one that declares none, and, for one of a later row, the state that leads there,
     * with that row to come. The same state too when none of them says anything here.
     */
    private fun failureTargets(state: String, failures: List<ZdlCommandOutcome>, transitions: List<ZdlTransition>, used: List<String>, command: String): List<Target> {
        fun ZdlCommandOutcome.isOf(at: String) = from == null || at in from
        fun failsAt(at: String, used: List<String>): Boolean = rowsAt(transitions, at, used).let { rows ->
            failures.any { it.isOf(at) && if (it.to == null) it.from != null && rows.isNotEmpty() else rows.any { row -> it.to in row.to } } ||
                rows.any { row -> row.to.any { it != at && failsAt(it, used + row.path) } }
        }
        val rows = rowsAt(transitions, state, used)
        val here = failures.filter { it.isOf(state) }.mapNotNull { failure ->
            if (failure.to == null) Target(state, null, stays = true)
            else rows.filter { failure.to in it.to }.takeIf { it.isNotEmpty() }?.let { taken -> Target(failure.to, null, outcome = outcomeLabel(command, failure), rows = taken.map { it.path }) }
        }.distinctBy { it.state to it.outcome }
        val later = if (semantics.rowChaining == RowChaining.ALTERNATIVES) emptyList() else rows.flatMap { row ->
            val taken = used + row.path
            row.to.filter { it != state && failsAt(it, taken) }.flatMap { next ->
                if (semantics.rowChaining == RowChaining.STEPS) listOf(Target(next, null, taken, rows = listOf(row.path)))
                else failureTargets(next, failures, transitions, taken, command).map { Target(it.state, null, outcome = it.outcome, rows = listOf(row.path) + it.rows) }
            }
        }
        return (here + later).ifEmpty { listOf(Target(state, null, stays = true)) }
    }

    private class Moved(
        val instances: List<String>, val assumptions: List<String>, val pending: List<String>?, val rows: List<String>, val moves: List<Move>, val taken: List<Taken>, val applied: Set<Int>,
    )

    /**
     * One outcome for every instance of a `[]` member that moves: the distinct states they can reach, or staying as they are, each a branch, with what the
     * picked targets assumed and, when some picked row is followed by another, the rows taken so far (the whole member then
     * waits for its next row as one unit).
     */
    private fun combine(current: List<String>, created: List<Target>?, moved: List<List<Target>?>): List<Moved> {
        fun Target.label() = if (stays) null else state
        val labels = (created.orEmpty() + moved.flatMap { it.orEmpty() }).map { it.label() }.distinct()
        return labels.map { label ->
            fun pick(options: List<Target>) = options.firstOrNull { it.label() == label } ?: options.first()
            val picked = listOfNotNull(created?.let(::pick)) + moved.mapNotNull { it?.let(::pick) }
            val instances = current.mapIndexed { i, state -> moved[i]?.let { pick(it).state } ?: state } + listOfNotNull(created?.let { pick(it).state })
            val pending = picked.mapNotNull { it.used }.flatten().distinct().takeIf { picked.any { target -> target.used != null } }
            Moved(instances, picked.mapNotNull { it.assumption } + picked.mapNotNull { it.outcome?.let { o -> OUTCOME_NOTE + o } }.distinct(), pending, picked.flatMap { it.rows }.distinct(),
                current.mapIndexedNotNull { i, state -> moved[i]?.let { Move(i, state, pick(it).state) } } + listOfNotNull(created?.let { Move(current.size, null, pick(it).state) }),
                (listOfNotNull(created?.let { NONE to pick(it) }) + current.mapIndexedNotNull { i, state -> moved[i]?.let { state to pick(it) } }).map { (from, to) -> Taken(from, to.state, to.guess) },
                current.indices.filter { moved[it] != null }.toSet())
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
                            Target(picked.state, picked.assumption ?: target.assumption, rows = target.rows + row.path, guess = picked.guess ?: target.guess)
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
        // a call takes one row: a state that another row leads to is not one this call can name (spec:dsl-kotlin/flow-explorer#fx-r7)
        val elsewhere = if (semantics.rowChaining == RowChaining.ALTERNATIVES) (transitions - rows.toSet()).flatMap { it.to }.toSet() else emptySet()
        val picked = pick(state, rows, run, member, name, elsewhere, ::follows)
        return picked.map { target ->
            val taken = takenRows(rows, target.state)
            val used = (usedBefore + taken.map { it.path }).distinct()
            if (semantics.rowChaining == RowChaining.STEPS && transitions.any { !it.creating && it.path !in used && target.state in it.from }) Target(target.state, target.assumption, used, target.outcome, taken.map { it.path }, target.guess, target.stays)
            else Target(target.state, target.assumption, null, target.outcome, taken.map { it.path }, target.guess, target.stays)
        }
    }

    /**
     * The row whose `to` names a state the run matches wins; else the state the run's events name, as an assumption (only with
     * `targetState=rowThenName`, which also applies to a row with a single `to`); a row `to` that no event names is kept, as an
     * assumption, and several of them stay possible, each a branch chosen without data. The events name no state of [elsewhere]. The state an earlier row of a chain
     * leaves for another row to take ([follows]) is the row's own, as declared.
     */
    private fun pick(start: String, rows: List<ZdlTransition>, run: SequenceRun, member: Tracked, name: String, elsewhere: Set<String> = emptySet(), follows: (String) -> Boolean = { false }): List<Target> {
        val runNames = (listOfNotNull(run.outcome) + run.events + run.responses).map(::normalizedName)
        if (rows.all { it.to.isEmpty() }) return listOf(Target(start, null))
        selectedRejection(start, rows.first().outcomes, run.events)?.let { return listOf(Target(start, null, outcome = outcomeLabel(run.command, it))) }
        val candidates = rows.flatMap { it.to.ifEmpty { listOf(start) } }.distinct()
        if (semantics.rowChaining != RowChaining.ALTERNATIVES && candidates.all(follows)) return candidates.map { Target(it, null) }
        outcomeChoices(start, candidates, rows.first().outcomes, run.events)?.let { declared ->
            return declared.map { (state, outcome) -> Target(state, null, outcome = outcomeLabel(run.command, outcome), stays = outcome.to == null) }.distinctBy { Triple(it.state, it.outcome, it.stays) }
        }
        val named = rows.filter { row -> row.to.any { nameMatches(it, runNames) } }
        if (named.isNotEmpty()) return named.flatMap { longestMatches(it.to, runNames) }.distinct().map { Target(it, null) }
        if (semantics.targetState == TargetState.ROW_THEN_NAME) {
            // a name of a state elsewhere names neither that one nor a shorter one it ends with: PaymentVoidFailed is not FAILED
            val away = elsewhere.filter { nameMatches(it, runNames) }.map(::normalizedName)
            val byName = longestMatches(member.machine.states.filter { state -> away.none { it.endsWith(normalizedName(state)) } }, runNames)
            if (byName.isNotEmpty()) {
                return byName.map { Target(it, "namedByEvent: ${run.command} $name $start→$it, a state no row of ${run.command} names", guess = Guess.NAMED_BY_EVENT) }
            }
        }
        if (candidates.size == 1) return listOf(Target(candidates.single(), null))
        return candidates.map { Target(it, "open: ${run.command} $name $start→$it chosen without data", guess = Guess.OPEN) }
    }

    /** Whether an `on` of the call that made the run [index] of [option] answers to [name]. */
    fun handles(option: SequenceRunOutcome, index: Int, name: String): Boolean {
        val caller = option.callers.getOrNull(index) ?: return false
        return callSteps(option.runs[caller].command).any { call -> call.action == option.runs[index].command && call.handlers.any { it.endOutcome == name } }
    }

    companion object {
        /** The state, in a step, of an instance that a `noop` took back. */
        const val GONE = ""

        /** The [states] of the instances there are. */
        fun present(states: List<String>): List<String> = if (GONE in states) states.filter { it != GONE } else states
    }
}
