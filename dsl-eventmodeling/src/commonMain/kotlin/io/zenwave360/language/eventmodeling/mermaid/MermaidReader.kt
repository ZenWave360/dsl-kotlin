package io.zenwave360.language.eventmodeling.mermaid

import io.zenwave360.language.eventmodeling.model.EventModel
import io.zenwave360.language.eventmodeling.model.EventModelBlock
import io.zenwave360.language.eventmodeling.model.EventModelField
import io.zenwave360.language.eventmodeling.model.EventModelFinding
import io.zenwave360.language.eventmodeling.model.EventModelFlow
import io.zenwave360.language.eventmodeling.model.EventModelPlace
import io.zenwave360.language.eventmodeling.model.EventModelReader
import io.zenwave360.language.eventmodeling.model.EventModelReading
import io.zenwave360.language.eventmodeling.model.EventModelSlice
import io.zenwave360.language.eventmodeling.model.EventModelTriggerKind
import io.zenwave360.language.eventmodeling.model.ZdlReference
import io.zenwave360.language.source.SourceRef
import io.zenwave360.language.zfl.semantic.Severity

/** The `eventmodeling` diagram of Mermaid, https://mermaid.js.org/syntax/eventmodeling.html (spec:flows/event-modeling#em-r17). */
class MermaidReader : EventModelReader {

    override val format: String = "mermaid"

    override val fence: String = "mermaid"

    /** The other diagrams of Mermaid have the same names. */
    override val ownsName: Boolean = false

    override fun acceptsName(fileName: String): Boolean = fileName.lowercase().let { it.endsWith(".mmd") || it.endsWith(".mermaid") }

    override fun recognises(text: String): Boolean = "eventmodeling" in text && MermaidText(text.removePrefix("\uFEFF")).isEventModel

    override fun read(fileName: String, text: String): EventModelReading {
        val source = text.removePrefix("\uFEFF")
        return DiagramModel(format, fileName, source, MermaidDiagram(MermaidText(source))).read()
    }
}

/** The model that a diagram says. */
private class DiagramModel(private val format: String, private val file: String, private val text: String, private val diagram: MermaidDiagram) {
    private val findings = mutableListOf<EventModelFinding>()

    /** Without the module of anything, there is nothing to look for in a ZDL. */
    private val isSketch = diagram.frames.none { it.kind.band > 0 && '.' in it.name.text && !it.isExternal }
    private val references = mutableMapOf<String, ZdlReference>()

    /** Those of each data, which several frames may share. */
    private val fields = mutableMapOf<Piece, List<EventModelField>>()

    /** The line and the column of each character, which are counted once: a whole diagram may be in one line. */
    private val lines = IntArray(text.length + 1)
    private val columns = IntArray(text.length + 1)

    init {
        var line = 1
        var column = 1
        for (at in 0..text.length) {
            lines[at] = line
            columns[at] = column
            if (at == text.length) break
            val c = text[at]
            if (c == '\n' || (c == '\r' && text.getOrNull(at + 1) != '\n')) {
                line++
                column = 1
            } else if (!(c.isLowSurrogate() && at > 0 && text[at - 1].isHighSurrogate())) column++
        }
    }

    fun read(): EventModelReading {
        diagram.errors.forEach { (message, piece) -> error("em.syntax", message, place(piece)) }
        val frames = diagram.frames
        val blocks = frames.mapIndexed { index, frame -> block("$index", frame) }
        val arrows = diagram.arrows()
        if (!isSketch) checkEvents(arrows)
        val flows = arrows.filter { FLOWS[frames[it.from].kind]!!.contains(frames[it.to].kind) }
            .groupBy({ it.to }) { EventModelFlow("${it.from}", "${it.to}", it.stated?.let(::place)) }
        // the diagram has no slices: each one starts where someone, or something, acts
        val starts = frames.indices.filter { it == 0 || frames[it].isReset || frames[it].kind.band == 0 }
        val slices = starts.mapIndexed { index, start ->
            val own = start until (starts.getOrNull(index + 1) ?: frames.size)
            EventModelSlice("${frames[start].number} ${frames[start].name.text}", blocks.slice(own), own.flatMap { flows[it].orEmpty() }, blocks[start].place)
        }
        return EventModelReading(EventModel(format, file, slices, emptyList()), references, findings)
    }

    /** An arrow between two events is no flow, so no check would say that the second is not looked at. */
    private fun checkEvents(arrows: List<Arrow>) {
        val frames = diagram.frames
        arrows.filter { it.from != it.to && frames[it.to].kind == FrameKind.EVENT && !frames[it.to].isExternal }.groupBy({ it.to }, { frames[it.from].kind }).forEach { (event, from) ->
            if (FrameKind.EVENT in from && FrameKind.COMMAND !in from) {
                val message = "This event comes from another event, so nobody can check who emits it. If a command does, write `->> <number of the command>`."
                findings += EventModelFinding("em.event-from-event", Severity.WARNING, message, format, place(frames[event].name))
            }
        }
    }

    private fun block(id: String, frame: Frame): EventModelBlock {
        val written = frame.name.text
        val place = place(frame.name)
        val lane = written.substringBefore('.', "").ifEmpty { null }
        val name = written.substringAfter('.')
        val fields = diagram.dataOf(frame)?.let { fields.getOrPut(it) { fieldsOf(it) } }
        return when (frame.kind) {
            FrameKind.UI -> EventModelBlock.Trigger(id, name, EventModelTriggerKind.PERSON, lane, fields, place)
            FrameKind.PROCESSOR -> EventModelBlock.Trigger(id, written, EventModelTriggerKind.AUTOMATION, null, fields, place)
            FrameKind.COMMAND -> {
                refer(id, written, 2..3, "A command is written Module.command or Module.Service.command, not '$written'.", place)
                EventModelBlock.Command(id, name, lane, fields, place)
            }
            FrameKind.VIEW -> {
                refer(id, written, 2..3, "A view is written Module.query or Module.Service.query, not '$written'.", place)
                EventModelBlock.View(id, name, lane, fields, place)
            }
            FrameKind.EVENT -> {
                if (!frame.isExternal) refer(id, written, 2..2, "An event is written Module.Event, not '$written'.", place)
                EventModelBlock.Event(id, name, lane, frame.isExternal, fields, place)
            }
        }
    }

    private fun refer(id: String, written: String, size: IntRange, problem: String, place: EventModelPlace) {
        val parts = written.split('.')
        if (parts.size in size) references[id] = ZdlReference(parts.first(), parts.getOrNull(1)?.takeIf { parts.size == 3 }, parts.last())
        else if (!isSketch) error("em.name", problem, place)
    }

    private fun fieldsOf(data: Piece): List<EventModelField> = DataFields(data).read().map { (name, type) ->
        EventModelField(name.text, type?.removeSuffix("[]"), type?.endsWith("[]"), null, place(name))
    }

    private fun place(piece: Piece): EventModelPlace {
        val line = lines[piece.start]
        // of what has several lines, the first
        var end = minOf(piece.end, text.length)
        if (lines[end] != line) end = text.pass(piece.start) { !isBreak(it) }
        return EventModelPlace(SourceRef(file, line, columns[piece.start]), maxOf(columns[end], columns[piece.start] + 1))
    }

    private fun error(ruleId: String, message: String, place: EventModelPlace) {
        findings += EventModelFinding(ruleId, Severity.ERROR, message, format, place)
    }

    private companion object {
        /** What Event Modeling joins, from the first to the others (spec:flows/event-modeling#em-r1). */
        val FLOWS = mapOf(
            FrameKind.UI to setOf(FrameKind.COMMAND),
            FrameKind.PROCESSOR to setOf(FrameKind.COMMAND),
            FrameKind.COMMAND to setOf(FrameKind.EVENT),
            FrameKind.EVENT to setOf(FrameKind.VIEW, FrameKind.COMMAND, FrameKind.UI, FrameKind.PROCESSOR),
            FrameKind.VIEW to setOf(FrameKind.UI, FrameKind.PROCESSOR),
        )
    }
}

/** The `name: Type` of the data of a frame, which are free text for Mermaid. What is not one is passed, and so is what is inside another. */
private class DataFields(data: Piece) {
    private val text = data.text
    private val offset = data.start
    private val end = text.length - 1
    private var at = 1

    /** Each name, and its type when the value is the name of one. */
    fun read(): List<Pair<Piece, String?>> {
        val fields = mutableListOf<Pair<Piece, String?>>()
        while (at < end) {
            at = text.pass(at) { isSpace(it) || it == ',' }
            if (at >= end) break
            if (text.startsWith("%%", at) || text.startsWith("//", at)) {
                at = text.pass(at) { !isBreak(it) }
                continue
            }
            val name = name()
            at = text.pass(at, ::isBlank)
            if (name != null && at < end && text[at] == ':') {
                at++
                fields += name to value().trim().takeIf(TYPE::matches)
            } else value()
        }
        return fields
    }

    private fun name(): Piece? {
        val quote = text[at].takeIf { it == '"' || it == '\'' }
        val start = if (quote == null) at else at + 1
        val close = text.pass(start, ::isWord)
        if (close == start || text[start] in '0'..'9' || (quote != null && text[close] != quote)) return null
        at = if (quote == null) close else close + 1
        return Piece(text.substring(start, close), offset + start, offset + close)
    }

    /** Up to the comma or the end of the line that ends it. */
    private fun value(): String {
        val start = at
        var depth = 0
        var quote: Char? = null
        while (at < end) {
            val c = text[at]
            if (depth <= 0 && (isBreak(c) || (quote == null && c == ','))) break
            when {
                quote != null -> if (c == quote || isBreak(c)) quote = null
                c == '"' || c == '\'' -> quote = c
                c == '{' || c == '[' || c == '(' -> depth++
                c == '}' || c == ']' || c == ')' -> depth--
            }
            at++
        }
        return text.substring(start, at)
    }

    private companion object {
        val TYPE = Regex("[A-Z]\\w*(?:\\[\\])?")
    }
}
