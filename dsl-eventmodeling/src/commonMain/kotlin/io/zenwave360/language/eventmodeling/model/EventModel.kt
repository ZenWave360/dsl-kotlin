package io.zenwave360.language.eventmodeling.model

import io.zenwave360.language.source.SourceRef

/**
 * An event model in the terms of Event Modeling, whatever the format it was written in (spec:flows/event-modeling#em-r1).
 * [format] is the id of the reader that read it. What the text does not say is null: a reader never makes it up.
 */
data class EventModel(val format: String, val file: String, val slices: List<EventModelSlice>, val timelines: List<EventModelTimeline>) {

    val blocks: List<EventModelBlock> get() = slices.flatMap { it.blocks }

    val flows: List<EventModelFlow> get() = slices.flatMap { it.flows }

    /** The timelines written, and one more without name for the slices that none of them has. */
    val allTimelines: List<EventModelTimeline> get() {
        val named = timelines.flatMap { timeline -> timeline.entries.mapNotNull { it.slice } }.toSet()
        val others = slices.filter { it !in named }.map { EventModelTimelineEntry(it.name, it, it.place) }
        return if (others.isEmpty()) timelines else timelines + EventModelTimeline(null, others, others.first().place)
    }
}

/** Where something is in the original text. Lines and columns are 1-based and count characters, not UTF-16 units; [endColumn] is the one after the last. */
data class EventModelPlace(val sourceRef: SourceRef, val endColumn: Int)

/**
 * A group of blocks and their flows, as the author cut it. It may have any number of patterns. [task] is what the person is doing, in
 * the formats that say it apart from the timelines. It [isSketch] when it has no module of anything yet (spec:flows/event-modeling#em-r17).
 * It [startsAgain] when the author says that it does not go on from the slice before.
 */
data class EventModelSlice(
    val name: String, val blocks: List<EventModelBlock>, val flows: List<EventModelFlow>, val place: EventModelPlace,
    val task: String? = null, val isSketch: Boolean = false, val startsAgain: Boolean = false,
)

data class EventModelTimeline(val name: String?, val entries: List<EventModelTimelineEntry>, val place: EventModelPlace)

/** A slice in a timeline. [slice] is null when the model has none with that name. */
data class EventModelTimelineEntry(val name: String, val slice: EventModelSlice?, val place: EventModelPlace)

sealed interface EventModelBlock {
    /** What the flows call it, unique in the model. The reader gives it: it is not in the text. */
    val id: String

    /** As it is written, without its context. */
    val name: String

    /** Null when the text does not give its data. */
    val fields: List<EventModelField>?

    val place: EventModelPlace

    /** What asks for a command. Its [name] is the screen of a person, or the process or the system. */
    data class Trigger(
        override val id: String, override val name: String, val kind: EventModelTriggerKind, val actor: String?,
        override val fields: List<EventModelField>?, override val place: EventModelPlace,
    ) : EventModelBlock

    data class Command(
        override val id: String, override val name: String, val context: String?,
        override val fields: List<EventModelField>?, override val place: EventModelPlace,
    ) : EventModelBlock

    /** [external] says whether it comes from another system. */
    data class Event(
        override val id: String, override val name: String, val context: String?, val external: Boolean?,
        override val fields: List<EventModelField>?, override val place: EventModelPlace,
    ) : EventModelBlock

    data class View(
        override val id: String, override val name: String, val context: String?,
        override val fields: List<EventModelField>?, override val place: EventModelPlace,
    ) : EventModelBlock
}

enum class EventModelTriggerKind {
    PERSON,

    /** A process of ours. */
    AUTOMATION,

    /** Another system. */
    EXTERNAL,
}

/** Whether it is required is said in the ZDL. [fields] are those of the elements of a list, null when they are not written. They have none of their own (spec:flows/event-modeling#em-r19). */
data class EventModelField(
    val name: String, val type: String?, val isList: Boolean?, val place: EventModelPlace, val fields: List<EventModelField>? = null,
)

/**
 * From one block to another, by their ids. [statedAt] is where the text says it, null when the reader infers it. It
 * [hasOtherReading] when the order explains the blocks as well without it, so it may not be true (spec:flows/event-modeling#em-r8).
 */
data class EventModelFlow(val from: String, val to: String, val statedAt: EventModelPlace?, val hasOtherReading: Boolean = false) {
    val isStated: Boolean get() = statedAt != null
}
