package io.zenwave360.language.zfl.explore

import io.zenwave360.language.eventflow.view.SequenceRunOutcome
import io.zenwave360.language.zdl.statemachine.ZdlAnswerKind
import io.zenwave360.language.zdl.statemachine.ZdlCommandAnswers
import io.zenwave360.language.zdl.statemachine.ZdlCommandOutcome
import io.zenwave360.language.zfl.semantic.ZflActionStep
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.ZflSignalStep
import io.zenwave360.language.zfl.semantic.calls

/**
 * How well a branch of a command is what its ZDL declares for a state it rejects, a `@failure` without `to`
 * (spec:dsl-kotlin/command-outcomes#co-r10); shared by the explorer and the walk. Of the branches of a command the best ones are
 * what it does there, and no other is possible. When every one is [NONE] the command does nothing (spec:dsl-kotlin/flow-explorer#fx-r15).
 */
internal enum class DeclaredAnswer {
    /** The rejection declares nothing the branch does. */
    NONE,

    /** It returns the member that the `call … returns` asks for: the call reads it as it is, and no event is emitted. */
    MEMBER,

    /** It returns a type that no answer of the flow is named after, and the branch is a failure: a `@failure`, or an answer an `on` handles. */
    FAILURE,

    /** The branch emits its events, or answers its error or result by name. */
    NAMED,
}

internal class DeclaredAnswers(private val flow: ZflFlow, private val answersOf: (String) -> ZdlCommandAnswers?) {

    /** The run [index] of [option] against the [rejection] its command declares for the state it finds. */
    fun of(rejection: ZdlCommandOutcome, option: SequenceRunOutcome, index: Int): DeclaredAnswer {
        val run = option.runs[index]
        val names = run.events + run.responses
        if (run.events.isNotEmpty() && rejection.events.containsAll(run.events)) return DeclaredAnswer.NAMED
        if (rejection.error?.let { it in names } == true || rejection.returns?.let { it in names } == true) return DeclaredAnswer.NAMED
        val returns = rejection.returns ?: return DeclaredAnswer.NONE
        val caller = option.callers.getOrNull(index)?.let { option.runs[it].command }
        val calls = flow.commands.firstOrNull { it.name == caller }?.calls().orEmpty().filter { it.action == run.command }
        val handled = calls.flatMap { call -> call.handlers.map { it.endOutcome } }
        return when {
            calls.any { it.returns == returns } -> if (names.none { it in handled }) DeclaredAnswer.MEMBER else DeclaredAnswer.NONE
            run.events.isEmpty() && run.responses.any { it in handled && answersOf(run.command)?.kindOf(it) != ZdlAnswerKind.SUCCESS || it in failuresOf(run.command) } -> DeclaredAnswer.FAILURE
            else -> DeclaredAnswer.NONE
        }
    }

    /** The answers that [command] marks `@failure` in the flow. */
    private fun failuresOf(command: String): List<String> {
        val found = flow.commands.firstOrNull { it.name == command } ?: return emptyList()
        val steps: List<ZflActionStep> = found.steps + found.occurrences.flatMap { it.steps }
        return steps.filterIsInstance<ZflSignalStep>().filter { "failure" in it.options }.map { it.endOutcome }
    }

    /** Where the run [index] is among the calls of its outcome: the same in the outcomes where the same call of the same line runs. */
    fun place(option: SequenceRunOutcome, index: Int): String {
        val parent = option.callers.getOrNull(index)
        val command = option.runs[index].command
        if (parent == null) return command
        return place(option, parent) + ">" + command + "#" + (0 until index).count { option.callers[it] == parent && option.runs[it].command == command }
    }
}
