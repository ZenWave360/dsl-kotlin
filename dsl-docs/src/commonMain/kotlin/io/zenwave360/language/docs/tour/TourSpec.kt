package io.zenwave360.language.docs.tour

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.docs.DocsSource
import io.zenwave360.language.docs.SourceKind
import io.zenwave360.language.docs.SpecTourFile
import io.zenwave360.language.docs.SpecTourInput
import io.zenwave360.language.docs.dossier.Paths
import io.zenwave360.language.docs.dossier.UseCase
import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.lint.ZflFile
import io.zenwave360.language.eventmodeling.navigation.EventModelFile
import io.zenwave360.language.eventmodeling.navigation.NavigationGraph
import io.zenwave360.language.eventmodeling.navigation.NavigationMaps

/** The spec of a project as a tour sees it: its files by lines, and its navigation map. */
internal class TourSpec(input: SpecTourInput) {
    val paths = Paths(input.base)
    private val sources = input.sources.map { DocsSource(it.kind, paths.of(it.path), normal(it.content)) }
    val background = input.background.map { SpecTourFile(paths.of(it.path), normal(it.text)) }
    val files = input.files.map { SpecTourFile(paths.of(it.path), normal(it.text)) }
    private val texts = sources.associate { it.path to it.content } + background.associate { it.path to it.text }
    private val lines = mutableMapOf<String, List<String>>()

    val useCaseSource = paths.of(input.useCase).let { path -> requireNotNull(sources.firstOrNull { it.path == path && it.kind == SourceKind.USE_CASE }) { "$path is not a use case of the project" } }
    val useCase = UseCase(useCaseSource, paths) { it in texts }
    val zdls = of(SourceKind.ZDL).map(::TourZdl)

    val map: NavigationGraph = NavigationMaps().read(
        of(SourceKind.EVENT_MODEL).map { EventModelFile(it.path, it.content) }, of(SourceKind.ZDL).map { ZdlFile(it.path, it.content, isOfProject = true) },
        of(SourceKind.ZFL).map { ZflFile(it.path, it.content) },
    ).graph

    /** What a slide can point to on the map: a screen, an action, and what is behind them with its kind before. */
    val ids: Set<String> = (map.screens.map { it.id } + map.actions.map { it.id } + map.commands.map { "command:" + it.id } + map.views.map { "view:" + it.id } + map.events.map { "event:" + it.id }).toSet()

    fun hasDiagram(id: String): Boolean {
        val command = map.actions.firstOrNull { it.id == id }?.command ?: id.removePrefix("command:")
        return map.commands.any { it.id == command && it.diagram != null } ||
            map.views.any { "view:" + it.id == id && it.diagram != null } || map.events.any { "event:" + it.id == id && it.diagram != null }
    }

    fun of(kind: SourceKind): List<DocsSource> = sources.filter { it.kind == kind }

    /** The lines of a file of the spec, or null when there is none with that path. */
    fun linesOf(path: String): List<String>? = texts[path]?.let { lines.getOrPut(path) { it.removeSuffix("\n").split('\n') } }

    private fun normal(text: String) = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
}

/** A top level block of a ZDL with what is written over it: lines [from] to [to], from 1. */
internal class TourBlock(val file: String, val kind: String, val name: String, val from: Int, val to: Int, val text: String)

/** A ZDL by its blocks. They are told from the text, so one with errors has its blocks too. */
internal class TourZdl(source: DocsSource) {
    val path = source.path
    private val text = source.content
    private val lines = text.split('\n')
    val blocks: List<TourBlock> = blocks()

    private val locations: Map<*, *> by lazy { ZdlParser().parseModel(text)["locations"] as? Map<*, *> ?: emptyMap<String, Any>() }

    fun service(name: String): TourBlock? = blocks.firstOrNull { it.kind == "service" && it.name == name }

    /** A command or a query of [service], with its annotations and its comment. */
    fun method(service: String, name: String): TourBlock? {
        val block = service(service) ?: return null
        val prefix = "services.$service.methods."
        val methods = locations.entries.filter { (key, _) -> key is String && key.startsWith(prefix) && '.' !in key.removePrefix(prefix) }.mapNotNull { (key, at) -> (at as? IntArray)?.let { key.toString().removePrefix(prefix) to it } }
        val at = methods.firstOrNull { it.first == name }?.second ?: return null
        val before = methods.map { it.second[END_LINE] }.filter { it < at[START_LINE] }.maxOrNull() ?: header(block).to
        val from = (before + 1..at[START_LINE]).firstOrNull { lines[it - 1].isNotBlank() } ?: at[START_LINE]
        return TourBlock(path, "method", "$service.$name", from, at[END_LINE], slice(from, at[END_LINE]))
    }

    /** What is over the methods of a service, up to its brace. */
    fun header(block: TourBlock): TourBlock {
        val to = (block.from..block.to).firstOrNull { SERVICE.containsMatchIn(lines[it - 1]) } ?: block.from
        return TourBlock(path, "header", block.name, block.from, to, slice(block.from, to))
    }

    private fun slice(from: Int, to: Int) = lines.subList(from - 1, to).joinToString("\n")

    private fun blocks(): List<TourBlock> {
        val code = withoutTexts(text)
        val result = mutableListOf<TourBlock>()
        var depth = 0
        var from = 0
        var open = 0
        var offset = 0
        while (offset < code.length) {
            val char = code[offset++]
            if (char == '{' && depth == 0) open = offset
            if (char == '{' || char == '(') depth++
            if (char == ')') depth--
            if (char != '}' || --depth != 0) continue
            HEAD.find(code.substring(from, open))?.let { head ->
                val start = from + text.substring(from, offset).indexOfFirst { !it.isWhitespace() }
                val first = 1 + text.substring(0, start).count { it == '\n' }
                val last = 1 + text.substring(0, offset).count { it == '\n' }
                val kind = head.groupValues[1].let { if (it == "policies") "rules" else it }
                result += TourBlock(path, kind, head.groupValues[2], first, last, slice(first, last))
            }
            from = offset
        }
        return result
    }

    private companion object {
        const val START_LINE = 2
        const val END_LINE = 4
        val HEAD = Regex("(?:^|[\\s)}])(entity|aggregate|input|output|enum|event|service|rules|policies)\\b[ \\t]*\\(?[ \\t]*(\\w*)")
        val SERVICE = Regex("^\\s*service\\b|\\bservice\\s+\\w+\\s+for\\b")

        /** [text] with blanks for its comments and strings, each character in its place. */
        fun withoutTexts(text: String): String = TEXTS.replace(text) { match -> match.value.map { if (it == '\n') '\n' else ' ' }.joinToString("") }
        val TEXTS = Regex("/\\*[\\s\\S]*?\\*/|//[^\\n]*|\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\\\n])*\"|'(?:\\\\.|[^'\\\\\\n])*'")
    }
}
