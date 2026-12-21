package io.zenwave360.language.eventflow.view

import io.zenwave360.language.source.SourceRef
import io.zenwave360.language.zfl.semantic.ZflCallStep
import io.zenwave360.language.zfl.semantic.ZflCommand
import io.zenwave360.language.zfl.semantic.ZflNoopStep

/**
 * A `noop` exit of a command (spec:dsl-kotlin/zfl-language#zfl-x5) as the flow graph has it: [id] is its node, [condition] the one it
 * is written with, or the answer of the `on` of a call, and [lines] where it is written, as one node stands for equal exits.
 */
internal class ZflNoopExit(val id: String, val reason: String?, val condition: String?, val sourceRef: SourceRef?, val lines: List<Int>)

/** The `noop` exits of the command: the lines of its own first, then the ones of the `on` of its calls. */
internal fun ZflCommand.noopExits(): List<ZflNoopExit> {
    class Written(val key: List<String?>, val reason: String?, val condition: String?, val sourceRef: SourceRef?, val line: Int?)
    val steps = occurrences.flatMap { it.steps }.ifEmpty { steps }
    fun handled(call: ZflCallStep): List<Written> = call.handlers.flatMap { handler ->
        val signal = handler.signal
        val own = if (signal?.noop == true) listOf(Written(listOf("on", handler.endOutcome, signal.noopReason), signal.noopReason, handler.endOutcome, signal.sourceRef ?: handler.sourceRef, handler.line)) else emptyList()
        own + handler.chainedCall?.let(::handled).orEmpty()
    }
    val written = steps.filterIsInstance<ZflNoopStep>().map { Written(listOf("line", it.condition?.text, it.reason), it.reason, it.condition?.text, it.sourceRef, it.line) } +
        steps.filterIsInstance<ZflCallStep>().flatMap(::handled)
    return written.groupBy { it.key }.values.mapIndexed { index, same ->
        ZflNoopExit("noop:$name:${index + 1}", same.first().reason, same.first().condition, same.first().sourceRef, same.mapNotNull { it.line })
    }
}
