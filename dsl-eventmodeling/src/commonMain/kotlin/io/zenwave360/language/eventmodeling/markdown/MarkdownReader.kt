package io.zenwave360.language.eventmodeling.markdown

import io.zenwave360.language.eventmodeling.model.EventModel
import io.zenwave360.language.eventmodeling.model.EventModelBlock
import io.zenwave360.language.eventmodeling.model.EventModelField
import io.zenwave360.language.eventmodeling.model.EventModelFinding
import io.zenwave360.language.eventmodeling.model.EventModelPlace
import io.zenwave360.language.eventmodeling.model.EventModelReader
import io.zenwave360.language.eventmodeling.model.EventModelReading
import io.zenwave360.language.eventmodeling.model.EventModelSlice
import io.zenwave360.language.eventmodeling.model.ZdlReference

/**
 * The event models in the fences of a Markdown file, each read by the one of [readers] whose fence it is, as one model: one person and
 * one task (spec:flows/event-modeling#em-r18).
 */
internal class MarkdownReader(private val readers: List<EventModelReader>) : EventModelReader {

    override val format: String = "markdown"

    /** Most Markdown files have no event model. */
    override val ownsName: Boolean = false

    override fun acceptsName(fileName: String): Boolean = fileName.lowercase().endsWith(".md")

    override fun recognises(text: String): Boolean = parts(text).isNotEmpty()

    private fun parts(text: String): List<Pair<EventModelReader, MarkdownFence>> {
        if (readers.none { it.fence != null && it.fence!! in text }) return emptyList()
        return MarkdownFences(text).read().mapNotNull { fence -> readers.firstOrNull { it.fence == fence.language && it.recognises(fence.text) }?.let { it to fence } }
    }

    /** Each diagram apart, with its fence: its ids and its places are the ones of its own text. */
    fun readEach(fileName: String, text: String): List<Pair<MarkdownFence, EventModelReading>> = parts(text).map { (reader, fence) -> fence to reader.read(fileName, fence.text) }

    override fun read(fileName: String, text: String): EventModelReading {
        val slices = mutableListOf<EventModelSlice>()
        val references = mutableMapOf<String, ZdlReference>()
        val findings = mutableListOf<EventModelFinding>()
        val parts = parts(text)
        parts.forEachIndexed { index, (reader, fence) ->
            val reading = reader.read(fileName, fence.text)
            val part = Part("${index + 1}/", fence)
            slices += reading.model?.slices.orEmpty().map(part::slice)
            references += reading.references.mapKeys { (id, _) -> part.id(id) }
            findings += reading.findings.map { part.place(EventModelPlace(it.sourceRef, it.endColumn)).let { (at, end) -> it.copy(sourceRef = at, endColumn = end) } }
        }
        // the fences are in the order of the task, so they need no timeline of their own
        return EventModelReading(EventModel(parts.firstOrNull()?.first?.format ?: format, fileName, slices, emptyList()), references, findings)
    }
}

/** What is read of a fence, with its places in the file and its ids, which another fence may have too, after [prefix]. */
private class Part(private val prefix: String, private val fence: MarkdownFence) {

    fun id(id: String): String = prefix + id

    fun place(place: EventModelPlace): EventModelPlace {
        val at = place.sourceRef
        val margin = fence.margins.getOrElse(at.line - 1) { 0 }
        return EventModelPlace(at.copy(line = fence.firstLine + at.line - 1, column = at.column + margin), place.endColumn + margin)
    }

    fun slice(slice: EventModelSlice): EventModelSlice = slice.copy(
        name = listOfNotNull(fence.heading, slice.name).joinToString(": "),
        blocks = slice.blocks.map(::block),
        flows = slice.flows.map { it.copy(from = id(it.from), to = id(it.to), statedAt = it.statedAt?.let(::place)) },
        place = place(slice.place),
        task = fence.heading,
    )

    private fun field(field: EventModelField): EventModelField = field.copy(place = place(field.place), fields = field.fields?.map(::field))

    private fun block(block: EventModelBlock): EventModelBlock {
        val fields = block.fields?.map(::field)
        return when (block) {
            is EventModelBlock.Trigger -> block.copy(id = id(block.id), fields = fields, place = place(block.place))
            is EventModelBlock.Command -> block.copy(id = id(block.id), fields = fields, place = place(block.place))
            is EventModelBlock.Event -> block.copy(id = id(block.id), fields = fields, place = place(block.place))
            is EventModelBlock.View -> block.copy(id = id(block.id), fields = fields, place = place(block.place))
        }
    }
}
