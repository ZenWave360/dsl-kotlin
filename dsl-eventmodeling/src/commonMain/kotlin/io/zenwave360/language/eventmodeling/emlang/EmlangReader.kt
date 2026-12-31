package io.zenwave360.language.eventmodeling.emlang

import io.zenwave360.language.eventmodeling.model.EventModel
import io.zenwave360.language.eventmodeling.model.EventModelBlock
import io.zenwave360.language.eventmodeling.model.EventModelField
import io.zenwave360.language.eventmodeling.model.EventModelFinding
import io.zenwave360.language.eventmodeling.model.EventModelFlow
import io.zenwave360.language.eventmodeling.model.EventModelPlace
import io.zenwave360.language.eventmodeling.model.EventModelReader
import io.zenwave360.language.eventmodeling.model.EventModelReading
import io.zenwave360.language.eventmodeling.model.EventModelSlice
import io.zenwave360.language.eventmodeling.model.EventModelTimeline
import io.zenwave360.language.eventmodeling.model.EventModelTimelineEntry
import io.zenwave360.language.eventmodeling.model.EventModelTriggerKind
import io.zenwave360.language.eventmodeling.model.ZdlReference
import io.zenwave360.language.eventmodeling.yaml.problem
import io.zenwave360.language.eventmodeling.yaml.yamlDocuments
import io.zenwave360.language.source.SourceRef
import io.zenwave360.language.zfl.semantic.Severity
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

    override fun recognises(text: String): Boolean = rootKeys(text).let { keys -> keys.isEmpty() || keys.any { it in ROOT_KEYS } }

    override fun read(fileName: String, text: String): EventModelReading = EmlangDocument(format, fileName, withoutBom(text)).read()

    private fun rootKeys(text: String): List<String> = try {
        yamlDocuments(withoutBom(text)).filterNot { it.isNull() }.flatMap { root ->
            (root as? MappingNode)?.value?.map { (it.keyNode as? ScalarNode)?.value ?: "" } ?: listOf("")
        }
    } catch (e: YamlEngineException) {
        // broken while it is being written: the keys that start a line say whose it is
        Regex("^([\\w-]+)\\s*:", RegexOption.MULTILINE).findAll(text).map { it.groupValues[1] }.toList()
    }

}

private val ROOT_KEYS = setOf("slices", "timelines", "imports")

private fun withoutBom(text: String) = text.removePrefix("\uFEFF")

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
    private val references = mutableMapOf<String, ZdlReference>()
    private var lastId = 0

    fun read(): EventModelReading {
        val roots = try {
            yamlDocuments(text)
        } catch (e: YamlEngineException) {
            val problem = e.problem()
            val at = SourceRef(file, problem.line + 1, problem.column + 1)
            error("em.syntax", problem.message, EventModelPlace(at, at.column + 1))
            return EventModelReading(null, emptyMap(), findings)
        }
        val slices = mutableListOf<EventModelSlice>()
        val timelines = mutableListOf<Pair<List<EventModelSlice>, MappingNode>>()
        roots.forEach(::checkRoot)
        val documents = roots.filterIsInstance<MappingNode>().map { root ->
            root.child("imports")?.let { (key, value) -> if (!value.isNull()) error("em.imports-unsupported", "'imports' is not supported yet: put the slices in this file.", place(key)) }
            root to root.section("slices").map { (key, value) -> blocks(key, value).let { EventModelSlice(key.value, it, flows(it), place(key)) } }
        }
        // without the module of anything there is nothing to look for in a ZDL (spec:flows/event-modeling#em-r17)
        val isSketch = documents.none { (_, own) -> own.any { slice -> slice.blocks.any(::hasModule) } }
        if (isSketch) findings.removeAll { it.ruleId == "em.name" }
        documents.forEach { (root, read) ->
            val own = read.map { it.copy(isSketch = isSketch) }
            slices += own
            root.child("timelines")?.let { (key, value) -> mapping(key, value)?.let { timelines += own to it } }
        }
        return EventModelReading(EventModel(format, file, slices, timelines.flatMap { (own, node) -> node.entries().map { (key, value) -> timeline(key, value, own, slices) } }), references, findings)
    }

    private fun checkRoot(root: Node) {
        val foreign = if (root is MappingNode) root.value.map { it.keyNode }.filterNot { it is ScalarNode && it.value in ROOT_KEYS } else listOf(root).filterNot { it.isNull() }
        foreign.forEach { error("em.format-unknown", "This is not of $format, which has only ${ROOT_KEYS.joinToString(", ")} here.", place(it)) }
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

    private fun blocks(key: ScalarNode, value: Node): List<EventModelBlock> {
        val steps = if (value is MappingNode) value.child("steps")?.second else value
        if (steps is SequenceNode) return steps.value.mapNotNull(::block)
        if (steps == null || !steps.isNull()) error("em.syntax", "Slice '${key.value}' has to be a list of elements, or to have them in 'steps'.", place(key))
        return emptyList()
    }

    private fun block(node: Node): EventModelBlock? {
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
        val written = if (value.isNull()) "" else value.value.trim()
        val place = if (written.isEmpty()) place(key) else place(value)
        val lane = written.substringBefore('/', "").trim().ifEmpty { null }
        val name = written.substringAfter('/').trim()
        val id = "${++lastId}"
        return when (kind) {
            Kind.COMMAND -> {
                refer(id, lane, name, "A command is written Module/command or Module/Service.command, not '$written'.", place)
                EventModelBlock.Command(id, name, lane, props(node as MappingNode), place)
            }
            Kind.VIEW -> {
                refer(id, lane, name, "A view is written Module/query or Module/Service.query, not '$written'.", place)
                EventModelBlock.View(id, name, lane, props(node as MappingNode), place)
            }
            Kind.EVENT -> {
                if (lane == null || name.isEmpty()) error("em.name", "An event is written Module/Event, not '$written'.", place)
                else references[id] = ZdlReference(lane, null, name)
                EventModelBlock.Event(id, name, lane, null, null, place)
            }
            else -> EventModelBlock.Trigger(id, name, EventModelTriggerKind.PERSON, lane, null, place)
        }
    }

    private fun hasModule(block: EventModelBlock): Boolean = when (block) {
        is EventModelBlock.Trigger -> false
        is EventModelBlock.Command -> block.context != null
        is EventModelBlock.Event -> block.context != null
        is EventModelBlock.View -> block.context != null
    }

    /** The method that a command or a view is, or [problem]. */
    private fun refer(id: String, module: String?, name: String, problem: String, place: EventModelPlace) {
        val service = name.substringBeforeLast('.', "").trim()
        val method = name.substringAfterLast('.').trim()
        if (module == null || (service.isEmpty() && '.' in name) || method.isEmpty()) error("em.name", problem, place)
        else references[id] = ZdlReference(module, service.ifEmpty { null }, method)
    }

    /**
     * `props` are the input data of a command, and what a view shows, by our own convention: Emlang gives them no meaning, so any other
     * shape is not an error.
     */
    private fun props(element: MappingNode): List<EventModelField>? = (element.child("props")?.second as? MappingNode)?.let { fields(it, isInList = false) }

    private fun fields(node: MappingNode, isInList: Boolean): List<EventModelField> = node.entries().map { (key, value) ->
        val type = (value as? ScalarNode)?.takeIf { it.tag == Tag.STR }?.value?.trim()?.takeUnless { it.isEmpty() || it == "[]" }
        val element = (value as? SequenceNode)?.value?.singleOrNull() as? MappingNode
        val isList = if (element != null) true else type?.endsWith("[]")
        // `name?`, as in TypeScript, says nothing here: the ZDL says what is required
        val name = key.value.removeSuffix("?")
        val place = place(key).let { it.copy(endColumn = it.endColumn - (key.value.length - name.length)) }
        EventModelField(name, type?.removeSuffix("[]"), isList, place, element?.takeUnless { isInList }?.let { fields(it, isInList = true) })
    }

    /** The order of a slice as flows (spec:flows/event-modeling#em-r5). */
    private fun flows(blocks: List<EventModelBlock>): List<EventModelFlow> = blocks.flatMapIndexed { index, block ->
        fun isStep(other: EventModelBlock) = other is EventModelBlock.Command || other is EventModelBlock.Trigger
        fun isView(other: EventModelBlock) = other is EventModelBlock.View
        val earlier = blocks.take(index)
        val later = blocks.drop(index + 1)
        when (block) {
            is EventModelBlock.Trigger -> listOfNotNull(later.firstOrNull { it is EventModelBlock.Command }).map { flow(block, it) }
            is EventModelBlock.Command -> {
                val following = later.takeWhile { !isStep(it) }
                earlier.takeLastWhile { !isStep(it) }.filterIsInstance<EventModelBlock.Event>().map { flow(it, block) } +
                    following.mapIndexedNotNull { at, event ->
                        // after a view, an event may be only what the next view reads
                        val isBetweenViews = following.take(at).any(::isView) && later.drop(at).any(::isView)
                        if (event is EventModelBlock.Event) flow(block, event, isBetweenViews) else null
                    }
            }
            is EventModelBlock.View -> {
                // what the person has on the screen while deciding
                val deciding = earlier.lastOrNull(::isStep)?.takeIf { it is EventModelBlock.Trigger && later.any { next -> next is EventModelBlock.Command } }
                // what comes back from a command without an event (spec:flows/event-modeling#em-r21)
                val answered = earlier.lastOrNull { !isView(it) } as? EventModelBlock.Command
                earlier.takeLastWhile { !isView(it) }.filterIsInstance<EventModelBlock.Event>().map { flow(it, block) } + listOfNotNull(answered).map { flow(it, block) } +
                    listOfNotNull(deciding, later.firstOrNull { it is EventModelBlock.Trigger }).map { flow(block, it) }
            }
            is EventModelBlock.Event -> emptyList()
        }
    }

    private fun flow(from: EventModelBlock, to: EventModelBlock, hasOtherReading: Boolean = false) = EventModelFlow(from.id, to.id, null, hasOtherReading)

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
