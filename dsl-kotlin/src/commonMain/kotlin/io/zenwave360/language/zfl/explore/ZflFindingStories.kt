package io.zenwave360.language.zfl.explore

/**
 * The story of a finding, the same for every client (spec:dsl-kotlin/flow-explorer#fx-r19): what happens, how the trace gets
 * there in one line, and what was expected. The checks tell the first and the last; the trace tells the second.
 */
internal object ZflFindingStories {

    fun tell(check: String, message: String, parts: ZflStoryParts?, trace: List<ZflTraceStep>, onRules: Boolean): ZflStory = ZflStory(
        parts?.what ?: message,
        how(trace) + if (onRules) " (only on assumed rule branches)" else "",
        parts?.expected ?: "no $check finding",
    )

    /** E6: no trace shows it, so nothing is told of how it gets there. */
    fun neverReached(message: String, subject: String): ZflStory = ZflStory(
        message, "no trace of any start reaches it",
        when (subject.substringBefore(':')) {
            "state" -> "a trace that reaches this state"
            "row" -> "a trace that takes this row"
            "end" -> "a trace that reaches this end"
            "timer" -> "a trace in which the timer fires"
            "afterAsync" -> "no line after an async call"
            "condition" -> "a trace in which the condition holds"
            "noop", "noops" -> "a trace that takes the noop and one that does not"
            else -> "a trace that reaches it"
        },
    )

    /** The commands and timers of the steps after the start, in one line; a `noop` taken, a join that only waits and a rule branch assumed are said where they happen. */
    fun how(trace: List<ZflTraceStep>): String {
        val steps = trace.map { it.step }.filter { it.kind != ZflStepKind.START }
        if (steps.isEmpty()) return "right after the start"
        return steps.joinToString(" → ") { step ->
            val name = when (step.kind) {
                ZflStepKind.TIMER -> "timer ${step.timer ?: step.command}"
                ZflStepKind.ASYNC_CALL -> "async call ${step.command}"
                ZflStepKind.CONTINUATION -> reached(step)?.let { "${step.command} → $it" } ?: "${step.command} (no change)"
                else -> step.command ?: step.trigger.orEmpty()
            } + step.join?.let { " ($it)" }.orEmpty()
            val noop = step.noop?.let { " (noop${it.reason?.let { reason -> ": $reason" }.orEmpty()})" }.orEmpty()
            val rules = step.assumed.filter { it.startsWith("rules(") || it.startsWith("condition: ") }.takeIf { it.isNotEmpty() }?.joinToString(", ", " (assuming ", ")").orEmpty()
            name + noop + rules
        }
    }

    /** The state a continuation reaches in this trace: where its row moved each member that changed (spec:dsl-kotlin/flow-explorer#fx-r19). */
    private fun reached(step: ZflExploredStep): String? =
        step.diff.values.map { it.substringAfter("→") }.distinct().joinToString(", ").ifEmpty { null }
}
