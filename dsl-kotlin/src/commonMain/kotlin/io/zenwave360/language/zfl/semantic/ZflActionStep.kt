package io.zenwave360.language.zfl.semantic

import io.zenwave360.language.source.SourceRef
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed interface ZflActionStep

@Serializable
@SerialName("service")
data class ZflServiceStep(
    val system: String,
    val service: String?,
    val servicePath: String,
    val sourceRef: SourceRef? = null,
) : ZflActionStep

@Serializable
@SerialName("call")
data class ZflCallStep(
    val action: String,
    val async: Boolean = false,
    val handlers: List<ZflEndOutcomeHandler> = emptyList(),
    val sourceRef: SourceRef? = null,
    /** The line of the `call` itself ([sourceRef] is the one of its command). */
    val line: Int? = null,
    /** `call X returns M` (ZFL-X6): the view member whose state the call makes available. */
    val returns: String? = null,
    val returnsRef: SourceRef? = null,
    /** `on { … } call X` (ZFL-X5): the call only happens when the condition holds. */
    val condition: ZflCondition? = null,
    /** `call System.Service.command` (ZFL-X8): a command of a system's ZDL, [action] being the qualified name; null for one of the flow. */
    val target: ZflCallTarget? = null,
) : ZflActionStep

/** The command of a qualified call (ZFL-X8): the [system] as in `systems`, and the [service] and method of its ZDL. */
@Serializable
data class ZflCallTarget(val system: String, val service: String, val command: String)

@Serializable
@SerialName("signal")
data class ZflSignalStep(
    val endOutcome: String,
    val emits: Boolean = false,
    val response: Boolean = false,
    val options: Map<String, String?> = emptyMap(),
    val sourceRef: SourceRef? = null,
    /** Position of this event on its line, and how many events the line has: `emits A, B` is two steps of one line. */
    val eventIndex: Int = 0,
    val eventCount: Int = 1,
    /** The line of the `emits` or `response` itself ([sourceRef] is the one of its command). */
    val line: Int? = null,
    /** `on { … } emits X` (ZFL-X5): the signal only happens when the condition holds. */
    val condition: ZflCondition? = null,
) : ZflActionStep

/** `noop` or `noop("reason")` (ZFL-X5): an exit that changes nothing and emits nothing, when [condition] holds if it has one. */
@Serializable
@SerialName("noop")
data class ZflNoopStep(
    val reason: String? = null,
    val condition: ZflCondition? = null,
    val sourceRef: SourceRef? = null,
    val line: Int? = null,
) : ZflActionStep

/**
 * The condition of an `on { … }` or `on rules(x)` line (ZFL-X5, ZFL-X7): every member of [states] holds (and);
 * [rule] is a rule of the flow in natural language, which tools cannot evaluate.
 */
@Serializable
data class ZflCondition(
    val states: List<ZflStateCondition> = emptyList(),
    val rule: String? = null,
    val sourceRef: SourceRef? = null,
    val ruleRef: SourceRef? = null,
) {
    /** As written: `Payment: not none, Stock: [A, B]` or `rules(minimumAmount)`. */
    val text: String
        get() = rule?.let { "rules($it)" } ?: states.joinToString(", ") { it.text }
}

/** `Member: STATE`, `Member: [A, B]`, `Member: none`, with `not` before the state or list. */
@Serializable
data class ZflStateCondition(
    val member: String,
    val states: List<String>,
    val not: Boolean = false,
    val sourceRef: SourceRef? = null,
    /** `any` (ZFL-X5): at least one instance of a `[]` member holds the state; with [not], none does. */
    val any: Boolean = false,
) {
    val text: String
        get() = "$member: " + (if (not) "not " else "") + (if (any) "any " else "") + if (states.size == 1) states.single() else states.joinToString(", ", "[", "]")
}

@Serializable
data class ZflEndOutcomeHandler(
    val endOutcome: String,
    val action: String? = null,
    val signal: ZflHandlerSignal? = null,
    val sourceRef: SourceRef? = null,
    /** The call initiated by [action], with the `on` lines that handle its responses. */
    val chainedCall: ZflCallStep? = null,
    val terminal: Boolean = false,
    /** The line of the `on` itself ([sourceRef] is the one of its command). */
    val line: Int? = null,
)

@Serializable
data class ZflHandlerSignal(
    val events: List<String> = emptyList(),
    val emits: Boolean = false,
    val response: Boolean = false,
    val options: Map<String, String?> = emptyMap(),
    val outcome: String? = null,
    val sourceRef: SourceRef? = null,
    /** `on X noop("reason")` (ZFL-X5): the handler exits doing nothing. */
    val noop: Boolean = false,
    val noopReason: String? = null,
)
