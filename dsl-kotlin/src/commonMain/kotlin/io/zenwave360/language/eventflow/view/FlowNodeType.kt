package io.zenwave360.language.eventflow.view

import kotlinx.serialization.Serializable

/**
 * Semantic types of nodes in an event flow.
 */
@Serializable
enum class FlowNodeType {
    START,
    COMMAND,
    EVENT,
    READ_MODEL,
    POLICY,
    /** A `noop` exit of a command, with its reason in [FlowNode.reason]. */
    NOOP
}
