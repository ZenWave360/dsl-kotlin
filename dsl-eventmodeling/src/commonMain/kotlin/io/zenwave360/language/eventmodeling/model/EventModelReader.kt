package io.zenwave360.language.eventmodeling.model

import io.zenwave360.language.source.SourceRef
import io.zenwave360.language.zfl.semantic.Severity

/** One format of event models: where its order becomes flows. Nothing else knows the format (spec:flows/event-modeling#em-r2). */
interface EventModelReader {
    /** The id of the format, in every finding. */
    val format: String

    /** Whether a file with this name may be of this format. */
    fun acceptsName(fileName: String): Boolean

    /**
     * Whether a file with such a name has to be an event model, and it is an error when it is of no format. Other formats share their
     * names with files that are something else, which give nothing.
     */
    val ownsName: Boolean get() = true

    /** The word after the marks of a fence, in the formats that are also written inside documents. */
    val fence: String? get() = null

    /** Whether the text of such a file is of this format. It is asked of files that are not, so it has to be fast. */
    fun recognises(text: String): Boolean

    fun read(fileName: String, text: String): EventModelReading
}

/**
 * What a reader made of a text: the model, null when there is none; what its blocks are in the ZDLs, by the id of the block; and the
 * problems it found reading. A block without reference is not checked: it is not in a ZDL, or the reader has reported it.
 */
data class EventModelReading(val model: EventModel?, val references: Map<String, ZdlReference>, val findings: List<EventModelFinding>)

/**
 * What a command, an event or a view is in a ZDL, by a convention of the reader and apart from the model (spec:flows/event-modeling#em-r15).
 * [module] is the name of the lane, which may be an aggregate (spec:flows/event-modeling#em-r20). [service] is null when the format has no services, and for an event.
 */
data class ZdlReference(val module: String, val service: String?, val name: String) {
    /** Whether it is written as a type, and not as a method: what a command returns (spec:flows/event-modeling#em-r21). */
    val isType: Boolean get() = name.firstOrNull()?.isUpperCase() == true
}

/** Something wrong in an event model, at its place in the original file (spec:flows/event-modeling#em-r3). See [EventModelPlace] for the columns. */
data class EventModelFinding(
    val ruleId: String,
    val severity: Severity,
    val message: String,
    val format: String,
    val sourceRef: SourceRef,
    val endColumn: Int,
) {
    constructor(ruleId: String, severity: Severity, message: String, format: String, place: EventModelPlace) :
        this(ruleId, severity, message, format, place.sourceRef, place.endColumn)
}
