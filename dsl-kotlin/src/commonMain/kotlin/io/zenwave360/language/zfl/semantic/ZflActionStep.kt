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
) : ZflActionStep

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
) : ZflActionStep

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
)
