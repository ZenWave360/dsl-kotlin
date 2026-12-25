package io.zenwave360.language.eventmodeling.model

import io.zenwave360.language.source.SourceRef

/**
 * An event model, whatever the format it was written in (spec:flows/event-modeling#em-r1). [format] is the id of the reader
 * that read it. Everything in it has its place in the original text.
 */
data class EventModel(val format: String, val file: String, val slices: List<EventModelSlice>, val timelines: List<EventModelTimeline>) {

    /** The timelines written, and one more without name for the slices that none of them has. */
    val allTimelines: List<EventModelTimeline> get() {
        val named = timelines.flatMap { timeline -> timeline.entries.mapNotNull { it.slice } }.toSet()
        val others = slices.filter { it !in named }.map { EventModelTimelineEntry(it.name, it, it.place) }
        return if (others.isEmpty()) timelines else timelines + EventModelTimeline(null, others, others.first().place)
    }
}

/** Where something is in the original text. Lines and columns are 1-based and count characters, not UTF-16 units; [endColumn] is the one after the last. */
data class EventModelPlace(val sourceRef: SourceRef, val endColumn: Int)

data class EventModelSlice(val name: String, val elements: List<EventModelElement>, val place: EventModelPlace)

data class EventModelTimeline(val name: String?, val entries: List<EventModelTimelineEntry>, val place: EventModelPlace)

/** A slice in a timeline. [slice] is null when the model has none with that name. */
data class EventModelTimelineEntry(val name: String, val slice: EventModelSlice?, val place: EventModelPlace)

/** An element of a slice. Its module or service is null when the text does not say it: the reader has reported it. */
sealed interface EventModelElement {
    val place: EventModelPlace

    data class Trigger(val actor: String?, val screen: String, override val place: EventModelPlace) : EventModelElement

    /** [input] is null when the model does not declare the input data of the command. */
    data class Command(
        val module: String?, val service: String?, val name: String, val input: List<EventModelInput>?, override val place: EventModelPlace,
    ) : EventModelElement

    data class Event(val module: String?, val name: String, override val place: EventModelPlace) : EventModelElement

    data class View(val module: String?, val service: String?, val name: String, override val place: EventModelPlace) : EventModelElement
}

/** A datum that a command takes. [type] is null when the text does not give a name of a type. */
data class EventModelInput(val name: String, val type: String?, val place: EventModelPlace)
