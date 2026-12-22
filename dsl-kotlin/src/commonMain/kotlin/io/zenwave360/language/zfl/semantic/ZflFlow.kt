package io.zenwave360.language.zfl.semantic

import kotlinx.serialization.Serializable

@Serializable
data class ZflFlow(
    val name: String,
    val description: String,
    val options: Map<String, String?> = emptyMap(),
    val starts: List<ZflStart>,
    val policies: List<ZflPolicy>,
    val commands: List<ZflCommand>,
    val events: List<ZflEvent>,
    val end: ZflEnd,
    val sourceRef: io.zenwave360.language.source.SourceRef? = null,
    /** Business rules from `rules` blocks. [policies] stays the `when … do` links. */
    val rules: List<ZflRule> = emptyList(),
    /** The `view` block: the aggregates of one flow instance. */
    val view: ZflView? = null,
    val timers: List<ZflTimer> = emptyList(),
)

/** Every `call` and `async call` of the command, with the ones of its `on` lines. */
internal fun ZflCommand.calls(): List<ZflCallStep> {
    fun scan(call: ZflCallStep): List<ZflCallStep> = listOf(call) + call.handlers.flatMap { handler -> handler.chainedCall?.let(::scan).orEmpty() }
    return (steps + occurrences.flatMap { it.steps }).filterIsInstance<ZflCallStep>().flatMap(::scan).distinct()
}

/** The calls of commands the flow does not declare, one per command (ZFL-X8). */
internal fun ZflFlow.externalCalls(): List<ZflCallStep> {
    val declared = commands.map { it.name }.toSet()
    return commands.flatMap { it.calls() }.filter { it.action !in declared }.distinctBy { it.action }
}
