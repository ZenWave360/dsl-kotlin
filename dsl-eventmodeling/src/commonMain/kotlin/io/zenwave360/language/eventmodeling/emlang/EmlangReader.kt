package io.zenwave360.language.eventmodeling.emlang

import io.zenwave360.language.eventmodeling.model.EventModel
import io.zenwave360.language.eventmodeling.model.EventModelElement
import io.zenwave360.language.eventmodeling.model.EventModelFinding
import io.zenwave360.language.eventmodeling.model.EventModelInput
import io.zenwave360.language.eventmodeling.model.EventModelPlace
import io.zenwave360.language.eventmodeling.model.EventModelReader
import io.zenwave360.language.eventmodeling.model.EventModelReading
import io.zenwave360.language.eventmodeling.model.EventModelSlice
import io.zenwave360.language.eventmodeling.model.EventModelTimeline
import io.zenwave360.language.eventmodeling.model.EventModelTimelineEntry
import io.zenwave360.language.source.SourceRef
import io.zenwave360.language.zfl.semantic.Severity
import it.krzeminski.snakeyaml.engine.kmp.api.LoadSettings
import it.krzeminski.snakeyaml.engine.kmp.api.lowlevel.Compose
import it.krzeminski.snakeyaml.engine.kmp.exceptions.MarkedYamlEngineException
import it.krzeminski.snakeyaml.engine.kmp.exceptions.YamlEngineException
import it.krzeminski.snakeyaml.engine.kmp.nodes.MappingNode
import it.krzeminski.snakeyaml.engine.kmp.nodes.Node
import it.krzeminski.snakeyaml.engine.kmp.nodes.ScalarNode
import it.krzeminski.snakeyaml.engine.kmp.nodes.SequenceNode
import it.krzeminski.snakeyaml.engine.kmp.nodes.Tag

/** Emlang 1.2, https://emlang-project.github.io/spec-1.2.html: what we use of it (spec:flows/event-modeling#em-r5). */
class EmlangReader : EventModelReader {

    override val format: String = "emlang"

    override fun acceptsName(fileName: String): Boolean = fileName.lowercase().let { it.endsWith(".em.yaml") || it.endsWith(".em.yml") }

    override fun recognises(text: String): Boolean = rootKeys(text).all { it in ROOT_KEYS }

    override fun read(fileName: String, text: String): EventModelReading = EmlangDocument(format, fileName, withoutBom(text)).read()

    private fun rootKeys(text: String): List<String> = try {
        documents(withoutBom(text)).filterNot { it.isNull() }.flatMap { root ->
            (root as? MappingNode)?.value?.map { (it.keyNode as? ScalarNode)?.value ?: "" } ?: listOf("")
        }
    } catch (e: YamlEngineException) {
        // broken while it is being written: the keys that start a line say whose it is
        Regex("^([\\w-]+)\\s*:", RegexOption.MULTILINE).findAll(text).map { it.groupValues[1] }.toList()
    }

    private companion object {
        val ROOT_KEYS = setOf("slices", "timelines", "imports")
    }
}

private fun withoutBom(text: String) = text.removePrefix("\uFEFF")

private fun documents(text: String): List<Node> = Compose(LoadSettings()).composeAll(text).toList()

private fun Node.isNull() = this is ScalarNode && tag == Tag.NULL

private enum class Kind(vararg val spellings: String) {
    TRIGGER("t", "trg", "trigger"), COMMAND("c", "cmd", "command"), EVENT("e", "evt", "event"), VIEW("v", "view"), EXCEPTION("x", "err", "exception");

    companion object {
        fun of(node: Node): Kind? = (node as? ScalarNode)?.let { key -> entries.firstOrNull { key.value in it.spellings } }
    }
}

private class EmlangDocument(private val format: String, private val file: String, private val text: String) {
    private val lines = text.split(Regex("\r\n|\r|\n"))
    private val findings = mutableListOf<EventModelFinding>()

    fun read(): EventModelReading {
        val roots = try {
            documents(text)
        } catch (e: YamlEngineException) {
            val mark = (e as? MarkedYamlEngineException)?.let { it.problemMark ?: it.contextMark }
            val at = SourceRef(file, (mark?.line ?: 0) + 1, (mark?.column ?: 0) + 1)
            error("em.syntax", "This is not YAML: ${(e as? MarkedYamlEngineException)?.problem ?: e.message}.", EventModelPlace(at, at.column + 1))
            return EventModelReading(null, findings)
        }
        val slices = mutableListOf<EventModelSlice>()
        val timelines = mutableListOf<Pair<List<EventModelSlice>, MappingNode>>()
        roots.filterIsInstance<MappingNode>().forEach { root ->
            root.child("imports")?.let { (key, value) -> if (!value.isNull()) error("em.imports-unsupported", "'imports' is not supported yet: put the slices in this file.", place(key)) }
            val own = root.section("slices").map { (key, value) -> EventModelSlice(key.value, elements(key, value), place(key)) }
            slices += own
            root.child("timelines")?.let { (key, value) -> mapping(key, value)?.let { timelines += own to it } }
        }
        return EventModelReading(EventModel(format, file, slices, timelines.flatMap { (own, node) -> node.entries().map { (key, value) -> timeline(key, value, own, slices) } }), findings)
    }

    private fun timeline(key: ScalarNode, value: Node, own: List<EventModelSlice>, all: List<EventModelSlice>): EventModelTimeline {
        if (value !is SequenceNode && !value.isNull()) error("em.syntax", "Timeline '${key.value}' has to be a list of slices.", place(key))
        val entries = (value as? SequenceNode)?.value.orEmpty().mapNotNull { node ->
            if (node !is ScalarNode) {
                error("em.syntax", "A timeline lists the names of its slices.", place(node))
                return@mapNotNull null
            }
            // several documents of a file may each have a slice with the name
            val slice = own.firstOrNull { it.name == node.value } ?: all.firstOrNull { it.name == node.value }
            EventModelTimelineEntry(node.value, slice, place(node))
        }
        return EventModelTimeline(key.value, entries, place(key))
    }

    private fun elements(key: ScalarNode, value: Node): List<EventModelElement> {
        val steps = if (value is MappingNode) value.child("steps")?.second else value
        if (steps is SequenceNode) return steps.value.mapNotNull(::element)
        if (steps == null || !steps.isNull()) error("em.syntax", "Slice '${key.value}' has to be a list of elements, or to have them in 'steps'.", place(key))
        return emptyList()
    }

    private fun element(node: Node): EventModelElement? {
        val named = (node as? MappingNode)?.value.orEmpty().mapNotNull { tuple -> Kind.of(tuple.keyNode)?.let { Triple(it, tuple.keyNode, tuple.valueNode) } }
        if (named.size != 1) {
            val at = named.getOrNull(1)?.second ?: (node as? MappingNode)?.value?.firstOrNull()?.keyNode ?: node
            error("em.syntax", "An element has one of t (trigger), c (command), e (event), v (view) or x (exception).", place(at))
            return null
        }
        val (kind, key, value) = named.single()
        if (kind == Kind.EXCEPTION) return null
        if (value !is ScalarNode) {
            error("em.syntax", "The name of an element is text.", place(key))
            return null
        }
        val name = if (value.isNull()) "" else value.value.trim()
        val place = if (name.isEmpty()) place(key) else place(value)
        val module = name.substringBefore('/', "").trim().ifEmpty { null }
        val rest = name.substringAfter('/').trim()
        val service = rest.substringBeforeLast('.', "").trim().ifEmpty { null }
        val method = rest.substringAfterLast('.').trim()
        return when (kind) {
            Kind.COMMAND -> {
                if (module == null || service == null || method.isEmpty()) error("em.name", "A command is written Module/Service.command, not '$name'.", place)
                EventModelElement.Command(module, service, method, input((node as MappingNode)), place)
            }
            Kind.VIEW -> {
                if (module == null || service == null || method.isEmpty()) error("em.name", "A view is written Module/Service.query, not '$name'.", place)
                EventModelElement.View(module, service, method, place)
            }
            Kind.EVENT -> {
                if (module == null || rest.isEmpty()) error("em.name", "An event is written Module/Event, not '$name'.", place)
                EventModelElement.Event(module, rest, place)
            }
            else -> EventModelElement.Trigger(module, rest, place)
        }
    }

    /** `props` are the input data of a command by our own convention: Emlang gives them no meaning, so any other shape is not an error. */
    private fun input(element: MappingNode): List<EventModelInput>? =
        (element.child("props")?.second as? MappingNode)?.entries()?.map { (key, value) ->
            EventModelInput(key.value, (value as? ScalarNode)?.takeIf { it.tag == Tag.STR }?.value?.trim(), place(key))
        }

    private fun MappingNode.child(name: String): Pair<Node, Node>? = value.firstOrNull { (it.keyNode as? ScalarNode)?.value == name }?.let { it.keyNode to it.valueNode }

    private fun MappingNode.entries(): List<Pair<ScalarNode, Node>> = value.mapNotNull { tuple -> (tuple.keyNode as? ScalarNode)?.let { it to tuple.valueNode } }

    private fun MappingNode.section(name: String): List<Pair<ScalarNode, Node>> = child(name)?.let { (key, value) -> mapping(key, value) }?.entries().orEmpty()

    /** [value] when it is a mapping; an error at [key] when it is anything else but empty. */
    private fun mapping(key: Node, value: Node): MappingNode? {
        if (value !is MappingNode && !value.isNull()) error("em.syntax", "'${(key as ScalarNode).value}' has to be a mapping, by name.", place(key))
        return value as? MappingNode
    }

    private fun error(ruleId: String, message: String, place: EventModelPlace) {
        findings += EventModelFinding(ruleId, Severity.ERROR, message, format, place)
    }

    /** The place of a node: of its text without quotes, anchor or tag, and only its first line when it has several. */
    private fun place(node: Node): EventModelPlace {
        val start = checkNotNull(node.startMark)
        val end = node.endMark
        // the columns of the YAML parser are code points
        val line = codePoints(lines.getOrElse(start.line) { "" })
        var from = start.column
        while (line.getOrNull(from) == "&" || line.getOrNull(from) == "!") {
            while (from < line.size && line[from].isNotBlank()) from++
            while (from < line.size && line[from].isBlank()) from++
        }
        val quoted = node is ScalarNode && (line.getOrNull(from) == "\"" || line.getOrNull(from) == "'")
        val oneLine = end != null && end.line == start.line
        val to = if (oneLine) end!!.column - (if (quoted) 1 else 0) else line.indexOfLast { it.isNotBlank() } + 1
        if (quoted) from++
        return EventModelPlace(SourceRef(file, start.line + 1, from + 1), maxOf(to, from) + 1)
    }

    private fun codePoints(line: String): List<String> = buildList {
        var index = 0
        while (index < line.length) {
            val size = if (line[index].isHighSurrogate() && index + 1 < line.length) 2 else 1
            add(line.substring(index, index + size))
            index += size
        }
    }
}
