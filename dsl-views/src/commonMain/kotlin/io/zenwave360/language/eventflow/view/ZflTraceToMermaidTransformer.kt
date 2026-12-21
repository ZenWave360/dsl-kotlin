package io.zenwave360.language.eventflow.view

import io.zenwave360.language.zfl.explore.ZflExplorationFinding
import io.zenwave360.language.zfl.explore.ZflStartExploration
import io.zenwave360.language.zfl.explore.ZflStepKind
import io.zenwave360.language.zfl.explore.ZflTraceStep
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.ZflStart

/**
 * A trace of the flow explorer as a Mermaid `sequenceDiagram` (spec:dsl-kotlin/flow-explorer#fx-r12). The participants
 * are those of the flow's sequence diagrams (spec:flows/eventflow#ef-r20): the actor or system of a start, the service
 * of each command. Each step is the command or timer with the events it emits, a note gives the state change and what
 * the step assumed, and the step that breaks a check carries a note with the check id and its message.
 */
class ZflTraceToMermaidTransformer(private val flow: ZflFlow) {

    /** The trace of [finding], its last step marked with the check; null for a finding with no trace (E6). */
    fun finding(finding: ZflExplorationFinding): String? =
        if (finding.trace.isEmpty()) null else render(finding.trace, "${finding.check}: ${finding.message}", finding.check)

    /** The shortest trace of [start] to [stateId], unmarked; null when the state is not in the exploration. */
    fun state(start: ZflStartExploration, stateId: String): String? =
        if (start.state(stateId) == null) null else render(start.traceTo(stateId), null, stateId)

    /** Any [trace]; [mark] is the note of its last step (usually `E3: message`). */
    fun trace(trace: List<ZflTraceStep>, mark: String? = null): String? =
        if (trace.isEmpty()) null else render(trace, mark, mark?.substringBefore(':') ?: trace.last().state)

    private fun render(trace: List<ZflTraceStep>, mark: String?, title: String): String {
        val startName = trace.first().step.trigger
        val start = flow.starts.firstOrNull { it.name == startName }
        val body = mutableListOf<String>()
        val participants = linkedMapOf<String, SequenceParticipant>()
        fun seen(p: SequenceParticipant): SequenceParticipant = participants.getOrPut(p.alias) { p }

        // who emitted an event last: the sender of the arrow that delivers it
        val emitters = mutableMapOf<String, SequenceParticipant>()
        val startParticipant = start?.let { seen(participantForStart(it)) }
        startName?.let { name -> startParticipant?.let { emitters[name] = it } }

        trace.forEachIndexed { index, (_, step) ->
            val last = index == trace.lastIndex
            var actor: SequenceParticipant? = null
            when (step.kind) {
                ZflStepKind.START -> {
                    // the start is the arrow into the first command; it is drawn alone only when nothing follows
                    if (last && startParticipant != null) {
                        actor = startParticipant
                        body += "    Note over ${startParticipant.alias}: start ${text(step.trigger ?: "")}"
                    }
                }
                ZflStepKind.DELIVERY -> {
                    val command = step.command ?: ""
                    val target = seen(participantOfCommand(command, step.trigger, step.line))
                    actor = target
                    val sender = step.trigger?.let { emitters[it] }
                    if (step.trigger == startName && sender != null) {
                        body += "    ${sender.alias}->>${target.alias}: ${text(command)}"
                    } else {
                        body += "    ${(sender ?: target).alias}-->>${target.alias}: ${text(step.trigger ?: "")}"
                        // an event a join only takes does not run its command
                        if (step.join == null) body += "    ${target.alias}->>${target.alias}: ${text(command)}"
                    }
                    step.join?.let { body += "    Note over ${target.alias}: ${text("$command join: $it")}" }
                }
                ZflStepKind.ASYNC_CALL -> {
                    val command = step.command ?: ""
                    val target = seen(participantOfCommand(command, null, null))
                    actor = target
                    body += "    ${target.alias}->>${target.alias}: ${text("$command (async call)")}"
                }
                ZflStepKind.TIMER -> {
                    val timerStart = flow.starts.firstOrNull { it.name == step.timer && step.command == null }
                    val target = seen(
                        if (timerStart != null) participantForStart(timerStart) else participantOfCommand(step.command ?: "", step.trigger, step.line),
                    )
                    actor = target
                    body += "    Note over ${target.alias}: ⏳ ${text(step.timer ?: step.command ?: "timer")}"
                    if (step.command != null) body += "    ${target.alias}->>${target.alias}: ${text(step.command!!)}"
                }
                ZflStepKind.CONTINUATION -> {
                    // the next row of a command that an earlier step began: the same participant, in a step of its own
                    val command = step.command ?: ""
                    val target = seen(participantOfCommand(command, null, step.line))
                    actor = target
                    body += "    ${target.alias}->>${target.alias}: ${text("$command (${if (step.reads.isEmpty()) "next row" else "after its read"})")}"
                }
            }
            val owner = actor
            if (owner != null && step.kind != ZflStepKind.START) {
                if (step.emits.isNotEmpty()) body += "    ${owner.alias}-->>${owner.alias}: emits ${text(step.emits.joinToString(", "))}"
                step.emits.forEach { emitters[it] = owner }
                if (step.diff.isNotEmpty()) body += "    Note over ${owner.alias}: ${text(step.diff.entries.joinToString(", ") { "${it.key}: ${it.value}" })}"
                step.noop?.let { noop -> body += "    Note over ${owner.alias}: ${text("noop" + noop.reason?.let { ": $it" }.orEmpty())}" }
                if (step.assumed.isNotEmpty()) body += "    Note over ${owner.alias}: assumed ${text(step.assumed.joinToString("; "))}"
            }
            if (last && mark != null) {
                val at = (owner ?: participants.values.first()).alias
                body += "    Note over $at: ⚠ ${text(mark)}"
            }
        }

        val lines = mutableListOf("sequenceDiagram", "    %% ${text("${flow.name}: $title")}")
        participants.values.filter { it.kind == ParticipantKind.ACTOR }.forEach { lines += actorLine(it) }
        participants.values.filter { it.kind != ParticipantKind.ACTOR }.forEach { lines += "    participant ${it.alias} as ${text(it.label)}" }
        return (lines + body).joinToString("\n")
    }

    private fun actorLine(actor: SequenceParticipant): String =
        if (actor.label == actor.alias) "    actor ${actor.alias}" else "    actor ${actor.alias} as ${text(actor.label)}"

    private fun text(value: String) = escapeSequenceText(value)

    private fun participantForStart(start: ZflStart): SequenceParticipant {
        val label = start.actor ?: start.timer ?: start.system ?: start.name
        val kind = if (start.actor != null) ParticipantKind.ACTOR else ParticipantKind.PARTICIPANT
        return SequenceParticipant(sequenceParticipantAlias(label), label, kind, if (start.actor != null) null else start.system)
    }

    /** The service of the occurrence of [name] at [line] (else the one [trigger] runs), as ZflSequencePaths names it; the command itself when it has no service. */
    private fun participantOfCommand(name: String, trigger: String?, line: Int?): SequenceParticipant {
        val command = flow.commands.firstOrNull { it.name == name }
        // the step's line is the `when` or `timer` block it ran; the trigger only decides when no occurrence is at that line
        val occurrence = command?.occurrences?.let { all ->
            all.firstOrNull { line != null && it.sourceRef.line == line }
                ?: all.firstOrNull { trigger != null && trigger in it.triggers }
                ?: all.firstOrNull()
        }
        val label = if (occurrence != null) {
            occurrence.service ?: command.service ?: occurrence.system ?: command.system ?: command.name
        } else {
            command?.service ?: command?.system ?: command?.name ?: name.ifBlank { "Flow" }
        }
        return SequenceParticipant(sequenceParticipantAlias(label), label, ParticipantKind.PARTICIPANT, occurrence?.system ?: command?.system)
    }
}
