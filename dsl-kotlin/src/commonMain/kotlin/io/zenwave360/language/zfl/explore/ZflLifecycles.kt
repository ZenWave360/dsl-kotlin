package io.zenwave360.language.zfl.explore

import io.zenwave360.language.eventflow.view.SequenceCallAnswers
import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.zdl.statemachine.ZdlCommandOutcome
import io.zenwave360.language.zdl.statemachine.ZdlCommandOutcomes
import io.zenwave360.language.zdl.statemachine.ZdlStateMachine
import io.zenwave360.language.zdl.statemachine.ZdlStateMachines
import io.zenwave360.language.zdl.statemachine.ZdlTransition
import io.zenwave360.language.zfl.semantic.ZflCallTarget
import io.zenwave360.language.zfl.semantic.ZflCommand
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.ZflViewMember
import io.zenwave360.language.zfl.semantic.calls
import io.zenwave360.language.zfl.semantic.externalCalls

/** A view member with a lifecycle. */
internal class Tracked(val member: ZflViewMember, val machine: ZdlStateMachine)

/**
 * The state machines of the members of a view, and the transitions of each command, shared by the walk
 * (spec:dsl-kotlin/state-machines#fv-r4) and the explorer (spec:dsl-kotlin/flow-explorer#fx-r2).
 */
internal class ZflLifecycles(val flow: ZflFlow, viewMembers: List<ZflViewMember>, private val zdls: Map<String, ZdlModel>) {
    private val machines: Map<String, List<ZdlStateMachine>> = zdls.mapValues { (_, model) -> ZdlStateMachines.of(model) }
    /** The systems' machines in a stable order, whatever the map's: by system name. */
    private val ordered: List<List<ZdlStateMachine>> = machines.entries.sortedBy { it.key }.map { it.value }
    val members: Map<String, Tracked> = viewMembers.mapNotNull { member ->
        ordered.firstNotNullOfOrNull { ofZdl -> ofZdl.firstOrNull { it.entity == member.aggregate } }
            ?.let { member.aggregate to Tracked(member, it) }
    }.toMap()
    /** The commands the flow calls and does not declare, with what a qualified one names (spec:dsl-kotlin/zfl-language#zfl-x8). */
    val external: Map<String, ZflCallTarget?> = flow.externalCalls().associate { it.action to it.target }
    /** The commands the flow runs, each with the command of the flow that declares or calls it. */
    private val commands: List<Pair<String, ZflCommand>> = flow.commands.map { it.name to it } +
        external.keys.mapNotNull { name -> flow.commands.firstOrNull { command -> command.calls().any { it.action == name } }?.let { name to it } }
    private val byCommand = mutableMapOf<String, Pair<Tracked, List<ZdlTransition>>?>()

    /** The member [command] changes and its transitions, from the ZDL of the command's system first; null if none. */
    fun transitions(command: String): Pair<Tracked, List<ZdlTransition>>? = byCommand.getOrPut(command) {
        machineOf(command)?.let { (machine, transitions) -> members[machine.entity]?.let { it to transitions } }
    }

    private fun machineOf(command: String): Pair<ZdlStateMachine, List<ZdlTransition>>? {
        external[command]?.let { target ->
            return machines[target.system].orEmpty().firstNotNullOfOrNull { machine ->
                machine.transitions.filter { !it.aggregate && it.service == target.service && it.method == target.command }.takeIf { it.isNotEmpty() }?.let { machine to it }
            }
        }
        val system = flow.commands.firstOrNull { it.name == command }?.system
        val searched = listOfNotNull(system?.let(machines::get)) + ordered
        return searched.firstNotNullOfOrNull { ofZdl ->
            ofZdl.firstNotNullOfOrNull { machine ->
                machine.transitions.filter { !it.aggregate && it.method == command }.takeIf { it.isNotEmpty() }?.let { machine to it }
            }
        }
    }

    /**
     * The aggregates with a lifecycle that the commands of the flow change, in the order of the commands: the members of a flow
     * without a `view` (spec:dsl-kotlin/flow-explorer#fx-s12, `implicitView=serviceAggregates`).
     */
    fun inferredMembers(): List<ZflViewMember> =
        commands.mapNotNull { (name, command) -> machineOf(name)?.let { (machine, _) -> machine.entity to command } }
            .distinctBy { it.first }.map { (entity, command) -> ZflViewMember(entity, sourceRef = command.sourceRef) }

    /** The system whose ZDL holds the state machine of [entity], the first by name as the lookups are. */
    fun systemOf(entity: String): String? = machines.entries.sortedBy { it.key }.firstOrNull { (_, ofZdl) -> ofZdl.any { it.entity == entity } }?.key

    /** The system, a bounded context, that [command] belongs to; null when neither the flow nor a ZDL says it. */
    fun systemOfCommand(command: String): String? = flow.commands.firstOrNull { it.name == command }?.system ?: external[command]?.system
        ?: transitions(command)?.let { (member, _) -> systemOf(member.member.aggregate) }

    /** Whether [command] belongs to another bounded context than [caller]: a `noop` of the caller does not undo what it did (spec:dsl-kotlin/flow-explorer#fx-r15). */
    fun isForeign(command: String, caller: String): Boolean {
        val own = systemOfCommand(caller)
        val other = systemOfCommand(command)
        return own != null && other != null && own != other
    }

    private val answersByCommand = mutableMapOf<String, SequenceCallAnswers?>()

    /** What the ZDL of a command that the flow calls and does not declare says it answers; null when the ZDL does not have it. */
    fun answers(command: String): SequenceCallAnswers? = answersByCommand.getOrPut(command) {
        val target = external[command] ?: return@getOrPut null
        val service = (zdls[target.system]?.get("services") as? Map<*, *>)?.get(target.service) as? Map<*, *>
        val method = (service?.get("methods") as? Map<*, *>)?.get(target.command) as? Map<*, *> ?: return@getOrPut null
        val outcomes = ZdlCommandOutcomes.outcomesOf(method, "")
        val errors = (method["errors"] as? List<*>).orEmpty().mapNotNull { (it as? Map<*, *>)?.get("name") as? String }
        // `withEvents A [B | C]`: A always, and B or C
        val withEvents = (method["withEvents"] as? List<*>).orEmpty().fold(listOf(emptyList<String>())) { ways, event ->
            val alternatives = if (event is List<*>) event.filterNotNull() else listOfNotNull(event)
            if (alternatives.isEmpty()) ways else ways.flatMap { way -> alternatives.map { way + it.toString() } }
        }
        val refused = outcomes.filter { !it.success }.flatMap { it.events }.toSet()
        SequenceCallAnswers(
            (errors + outcomes.filter { !it.success }.mapNotNull { it.error }).distinct(),
            outcomes.filter { it.success }.map { it.events }.ifEmpty { withEvents.filter { way -> way.isEmpty() || way.any { it !in refused } }.ifEmpty { listOf(emptyList()) } },
        )
    }

    /** Whether the flow runs the rows of [transition]: it declares its command, or calls it by its qualified name. */
    fun runs(transition: ZdlTransition, system: String?): Boolean = flow.commands.any { it.name == transition.method } ||
        external.any { (name, target) -> if (target == null) name == transition.method else target.system == system && target.service == transition.service && target.command == transition.method }

    fun creates(command: String, aggregate: String): Boolean =
        transitions(command)?.let { (tracked, transitions) -> tracked.member.aggregate == aggregate && transitions.any { it.creating } } == true

    /** The members some command of the flow creates; the others exist from the start, at their lifecycle's `initial` (FX-S11). */
    val created: Set<String> = members.keys.filter { aggregate -> commands.any { (name, _) -> creates(name, aggregate) } }.toSet()
}

/**
 * The states a command with outcomes takes [start] to, among the [candidates] of its rows (spec:dsl-kotlin/command-outcomes#co-r9):
 * the outcomes whose `from` holds [start] and whose `to` is a candidate, or none (a rejection). When the flow says what the run
 * emits, those whose events hold it; otherwise those that declare no events, if any (a branch that emits nothing does not take
 * an outcome that emits), and of them the ones that change state, or the rejections if none does. Null when the
 * method has no outcomes or none applies: the caller then picks as before.
 */
internal fun outcomeTargets(start: String, candidates: List<String>, outcomes: List<ZdlCommandOutcome>, events: List<String>): Set<String>? =
    outcomeChoices(start, candidates, outcomes, events)?.map { it.first }?.toSet()

/** [outcomeTargets] with the outcome that leads to each state. */
internal fun outcomeChoices(start: String, candidates: List<String>, outcomes: List<ZdlCommandOutcome>, events: List<String>): List<Pair<String, ZdlCommandOutcome>>? {
    if (outcomes.isEmpty()) return null
    val applicable = outcomes.filter { o -> (o.from == null || start in o.from) && (o.to == null || o.to in candidates) }
    val chosen = if (events.isNotEmpty()) applicable.filter { it.events.containsAll(events) }
    else applicable.filter { it.events.isEmpty() }.ifEmpty { applicable }.let { silent -> silent.filter { it.to != null && it.to != start }.ifEmpty { silent } }
    return chosen.map { (it.to ?: start) to it }.takeIf { it.isNotEmpty() }
}

/** An outcome as a step shows it: `voidPayment success`, `voidPayment failure (VoidFailed)`, `voidPayment rejected`. */
internal fun outcomeLabel(command: String, outcome: ZdlCommandOutcome): String =
    command + " " + (if (outcome.success) "success" else if (outcome.to == null) "rejected" else "failure") + (outcome.error?.let { " ($it)" } ?: "")

/** The prefix that keeps an outcome apart from the assumptions of a branch until the step is built. */
internal const val OUTCOME_NOTE = "outcome: "

/**
 * A rejection the flow's events select at [start], before any row runs: a `@failure` with no `to` whose `from` holds [start] and whose
 * events hold the run's. It wins over a chain of rows (spec:dsl-kotlin/command-outcomes#co-r9).
 */
internal fun selectedRejection(start: String, outcomes: List<ZdlCommandOutcome>, events: List<String>): ZdlCommandOutcome? =
    if (events.isEmpty()) null
    else outcomes.firstOrNull { !it.success && it.to == null && (it.from == null || start in it.from) && it.events.containsAll(events) }

/** The rejections declared outside every row: each `@failure` with no `to` whose `from` holds [state], all of them possible (spec:dsl-kotlin/command-outcomes#co-r10). */
internal fun declaredRejections(state: String, outcomes: List<ZdlCommandOutcome>): List<ZdlCommandOutcome> =
    outcomes.filter { !it.success && it.to == null && it.from?.contains(state) == true }

/** A name as the matching of states to events sees it: lower case, letters and digits only (`PaymentVoidFailed` ends `VOID_FAILED`). */
internal fun normalizedName(name: String) = name.lowercase().filter { it.isLetterOrDigit() }

internal fun nameMatches(state: String, names: List<String>) = names.any { it.endsWith(normalizedName(state)) }

/** The states of [to] whose name ends one of [names], the longest ones. */
internal fun longestMatches(to: List<String>, names: List<String>): Set<String> {
    val matched = to.filter { nameMatches(it, names) }
    val length = matched.maxOfOrNull { normalizedName(it).length } ?: return emptySet()
    return matched.filter { normalizedName(it).length == length }.toSet()
}
