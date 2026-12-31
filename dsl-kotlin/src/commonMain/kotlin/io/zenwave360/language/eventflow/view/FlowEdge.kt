package io.zenwave360.language.eventflow.view

import io.zenwave360.language.source.SourceRef
import kotlinx.serialization.Serializable

/**
 * Directed relationship between two flow nodes.
 */
@Serializable
data class FlowEdge(
    val id: String,
    val source: String,
    val target: String,
    val type: FlowEdgeType,
    val label: String? = null,
    /** Outcome-node synthesis belongs to renderers; this model stores edge metadata only. */
    val outcome: String? = null,
    val sourceRef: SourceRef? = null,
    /** The state condition or rule under which a command takes a NOOP exit; the same text is the [label]. */
    val condition: String? = null
)
