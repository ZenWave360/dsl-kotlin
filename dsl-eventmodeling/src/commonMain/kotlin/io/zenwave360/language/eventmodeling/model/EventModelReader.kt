package io.zenwave360.language.eventmodeling.model

import io.zenwave360.language.source.SourceRef
import io.zenwave360.language.zfl.semantic.Severity

/** One format of event models. Nothing else knows the format (spec:flows/event-modeling#em-r2). */
interface EventModelReader {
    /** The id of the format, in every finding. */
    val format: String

    /** Whether a file with this name may be of this format. */
    fun acceptsName(fileName: String): Boolean

    /** Whether the text of such a file is of this format. */
    fun recognises(text: String): Boolean

    fun read(fileName: String, text: String): EventModelReading
}

/** What a reader made of a text: the model, null when there is none, and the problems it found reading. */
data class EventModelReading(val model: EventModel?, val findings: List<EventModelFinding>)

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
