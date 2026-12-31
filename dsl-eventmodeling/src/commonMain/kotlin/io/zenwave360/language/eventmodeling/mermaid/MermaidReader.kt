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
import io.zenwave360.language.eventmodeling.yaml.problem
import io.zenwave360.language.eventmodeling.yaml.yamlDocuments
import io.zenwave360.language.source.SourceRef
import io.zenwave360.language.zfl.semantic.Severity
import it.krzeminski.snakeyaml.engine.kmp.exceptions.YamlEngineException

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
    private val isSketch = diagram.frames.none { it.hasModule }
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
        checkFrontMatter()
        val flows = flows(arrows).groupBy({ maxOf(it.from, it.to) }) { EventModelFlow("${it.from}", "${it.to}", it.stated?.let(::place)) }
        // the diagram has no slices: each one starts where someone, or something, acts
        val starts = frames.indices.filter { it == 0 || frames[it].isReset || frames[it].kind.band == 0 }
        val slices = starts.mapIndexed { index, start ->
            val own = start until (starts.getOrNull(index + 1) ?: frames.size)
            EventModelSlice("${frames[start].number} ${frames[start].name.text}", blocks.slice(own), own.flatMap { flows[it].orEmpty() }, blocks[start].place,
                isSketch = isSketch, startsAgain = start != 0 && frames[start].isReset)
        }
        return EventModelReading(EventModel(format, file, slices, emptyList()), references, findings)
    }

    /** Mermaid does not draw a diagram with a front matter that it cannot read. */
    private fun checkFrontMatter() {
        val front = diagram.source.frontMatter ?: return
        try {
            yamlDocuments(front.yaml)
        } catch (e: YamlEngineException) {
            val problem = e.problem()
            val column = problem.column + 1 + front.indent
            error("em.syntax", problem.message, EventModelPlace(SourceRef(file, lines[front.start] + problem.line, column), column + 1))
        }
    }

    /** An event that no command has an arrow to is in no flow from one, so the checks would pass it without a word. */
    private fun checkEvents(arrows: List<Arrow>) {
        val emitted = arrows.filter { diagram.frames[it.from].kind == FrameKind.COMMAND }.map { it.to }.toSet()
        diagram.frames.forEachIndexed { at, frame ->
            val hadHappened = at == 0 || frame.isReset
            if (frame.kind != FrameKind.EVENT || !frame.hasModule || hadHappened || at in emitted || diagram.isMissingArrows(at)) return@forEachIndexed
            val message = "No command has an arrow to this event, so nobody can check who emits it. Write `->> <number of the command>`, or `rf` instead of `tf` if it had already happened."
            findings += EventModelFinding("em.event-without-command", Severity.WARNING, message, format, place(frame.name))
        }
    }

    /** The arrows that join two blocks as Event Modeling does, each once. */
    private fun flows(arrows: List<Arrow>): List<Arrow> {
        val frames = diagram.frames
        // the screens that show each view: the ones it is drawn after, by itself or after another view of theirs
        val screens = mutableMapOf<Int, Set<Int>>()
        val responses = responses(arrows)
        val goingOn = goingOn(arrows)
        // the screens that ask for each command, whose person sees what comes back
        val asking = mutableMapOf<Int, Set<Int>>()
        return (arrows.filter { it.to !in responses || it.stated != null } + responses.map { (view, command) -> Arrow(command, view, null) }).sortedBy { it.to }.flatMap { arrow ->
            val from = frames[arrow.from].kind
            val to = frames[arrow.to].kind
            val shownIn = if (from == FrameKind.UI) setOf(arrow.from) else screens[arrow.from].orEmpty()
            when {
                to == FrameKind.VIEW && from == FrameKind.COMMAND -> {
                    screens[arrow.to] = screens[arrow.to].orEmpty() + asking[arrow.from].orEmpty()
                    listOf(arrow)
                }
                to == FrameKind.VIEW && from != FrameKind.EVENT -> {
                    screens[arrow.to] = screens[arrow.to].orEmpty() + shownIn
                    if (arrow.to in goingOn) emptyList() else shownIn.map { Arrow(arrow.to, it, arrow.stated) }
                }
                to == FrameKind.COMMAND && (from == FrameKind.VIEW || from == FrameKind.UI) -> {
                    asking[arrow.to] = asking[arrow.to].orEmpty() + shownIn
                    shownIn.map { Arrow(it, arrow.to, arrow.stated) }
                }
                else -> listOf(arrow).filter { to in FLOWS.getValue(from) }
            }
        }.distinctBy { it.from to it.to }
    }

    /**
     * The views that go to a screen after them, and the ones before in a row with them: the screen that they are drawn after asks for them,
     * and does not show them (spec:flows/event-modeling#em-r17).
     */
    private fun goingOn(arrows: List<Arrow>): Set<Int> {
        val frames = diagram.frames
        val going = arrows.filter { frames[it.from].kind == FrameKind.VIEW && frames[it.to].kind == FrameKind.UI }.map { it.from }.toMutableSet()
        for (at in frames.indices.reversed()) {
            val next = frames.getOrNull(at + 1) ?: continue
            if (at + 1 in going && next.kind == FrameKind.VIEW && !next.isReset && next.sources.isEmpty() && frames[at].kind == FrameKind.VIEW) going += at
        }
        return going
    }

    /**
     * The command that each view without `->>` comes back from: the one right before it, or before the views in a row with it
     * (spec:flows/event-modeling#em-r21). Mermaid draws its arrow from the screen when both are in one lane.
     */
    private fun responses(arrows: List<Arrow>): Map<Int, Int> {
        val frames = diagram.frames
        val stated = arrows.filter { it.stated != null && frames[it.from].kind == FrameKind.COMMAND }.associate { it.to to it.from }
        val responses = mutableMapOf<Int, Int>()
        frames.forEachIndexed { at, frame ->
            if (at == 0 || frame.kind != FrameKind.VIEW || frame.isReset || frame.sources.isNotEmpty() || diagram.followsFailed(at)) return@forEachIndexed
            val command = if (frames[at - 1].kind == FrameKind.COMMAND) at - 1 else (responses[at - 1] ?: stated[at - 1])?.takeIf { frames[at - 1].kind == FrameKind.VIEW }
            if (command != null) responses[at] = command
        }
        return responses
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
                refer(id, written, 2..3, "A command is written Module.command, Aggregate.command or Module.Service.command, not '$written'.", place)
                EventModelBlock.Command(id, name, lane, fields, place)
            }
            FrameKind.VIEW -> {
                refer(id, written, 2..3, "A view is written Module.query, Aggregate.query or Module.Service.query, not '$written'.", place)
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

    private fun fieldsOf(data: Piece, isInList: Boolean = false): List<EventModelField> = DataFields(data).read().map { datum ->
        val isList = if (datum.element != null) true else datum.type?.endsWith("[]")
        val fields = datum.element?.takeUnless { isInList }?.let { fieldsOf(it, isInList = true) }
        EventModelField(datum.name.text, datum.type?.removeSuffix("[]"), isList, place(datum.name), fields)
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
            FrameKind.COMMAND to setOf(FrameKind.EVENT, FrameKind.VIEW),
            FrameKind.EVENT to setOf(FrameKind.VIEW, FrameKind.COMMAND, FrameKind.UI, FrameKind.PROCESSOR),
            FrameKind.VIEW to setOf(FrameKind.UI, FrameKind.PROCESSOR),
        )
    }
}

/** [type] when the value is the name of one, and [element] when it is a list with the fields of its elements, `[{ … }]`. */
private class Datum(val name: Piece, val type: String?, val element: Piece?)

/** The `name: Type` of the data of a frame, which are free text for Mermaid. A `name?`, as in TypeScript, is the same: the ZDL says what is required. What is not one is passed, and so is what is inside another. */
private class DataFields(data: Piece) {
    private val text = data.text
    private val offset = data.start
    private val end = text.length - 1
    private var at = 1

    fun read(): List<Datum> {
        val fields = mutableListOf<Datum>()
        while (at < end) {
            at = text.pass(at) { isSpace(it) || it == ',' }
            if (at >= end) break
            val name = name()
            at = text.pass(at, ::isBlank)
            if (name != null && at < end && text[at] == '?') at = text.pass(at + 1, ::isBlank)
            if (name != null && at < end && text[at] == ':') {
                at++
                val element = element()
                val value = value().trim()
                fields += Datum(name, value.takeIf { element == null && TYPE.matches(it) }, element)
            } else value()
        }
        return fields
    }

    private fun name(): Piece? {
        val quote = text[at].takeIf { it == '"' || it == '\'' }
        val start = if (quote == null) at else at + 1
        val close = text.pass(start, ::isWord)
        val after = if (text[close] == '?') close + 1 else close
        if (close == start || text[start] in '0'..'9' || (quote != null && text[after] != quote)) return null
        at = if (quote == null) after else after + 1
        return Piece(text.substring(start, close), offset + start, offset + close)
    }

    /** The `{ … }` of a list that has nothing else, or null and nothing is read. */
    private fun element(): Piece? {
        val start = at
        at = text.pass(at, ::isBlank)
        if (text[at] == '[') {
            at = text.pass(at + 1, ::isSpace)
            val open = at
            if (at < end && text[at] == '{') {
                value(isOneBracket = true)
                val element = Piece(text.substring(open, at), offset + open, offset + at)
                at = text.pass(at, ::isSpace)
                if (at < end && text[at] == ']' && element.text.endsWith('}')) {
                    at++
                    return element
                }
            }
        }
        at = start
        return null
    }

    /** Up to the comma or the end of the line that ends it, or only the bracket that starts here, without its comments. */
    private fun value(isOneBracket: Boolean = false): String {
        val value = StringBuilder()
        var depth = 0
        var quote: Char? = null
        while (at < end) {
            val c = text[at]
            if (depth <= 0 && (isBreak(c) || (quote == null && c == ','))) break
            val comment = if (quote == null) endOfComment() else at
            if (comment > at) {
                at = comment
                continue
            }
            when {
                quote != null -> if (c == quote || isBreak(c)) quote = null
                c == '"' || c == '\'' -> quote = c
                c == '{' || c == '[' || c == '(' -> depth++
                c == '}' || c == ']' || c == ')' -> depth--
            }
            value.append(c)
            at++
            if (isOneBracket && depth == 0) break
        }
        return value.toString()
    }

    /** The end of the comment that starts here, or here: `//` and `%%`, but not the one of an address, `#` after a blank and `/* … */`. */
    private fun endOfComment(): Int {
        val before = text[at - 1]
        return when {
            text.startsWith("/*", at) -> text.indexOf("*/", at + 2).let { if (it < 0) end else minOf(it + 2, end) }
            text.startsWith("%%", at) || (text.startsWith("//", at) && before != ':') || (text[at] == '#' && isSpace(before)) -> minOf(text.pass(at) { !isBreak(it) }, end)
            else -> at
        }
    }

    private companion object {
        val TYPE = Regex("[A-Z]\\w*(?:\\[\\])?")
    }
}
