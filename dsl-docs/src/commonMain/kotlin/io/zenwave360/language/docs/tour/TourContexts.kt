package io.zenwave360.language.docs.tour

import io.zenwave360.language.docs.SourceKind
import io.zenwave360.language.docs.SpecTourContext
import io.zenwave360.language.docs.internal.Anchors
import io.zenwave360.language.docs.internal.Markdown
import io.zenwave360.language.docs.internal.Sha256
import io.zenwave360.language.eventmodeling.navigation.NavigationCommand
import io.zenwave360.language.eventmodeling.navigation.NavigationReactionKind

/** The context of a use case (spec:flows/spec-walkthrough#walk-r13): from its links, what each step names, and what that names in turn. */
internal class TourContexts(private val spec: TourSpec) {
    private class Part(val path: String, val from: Int, val to: Int)

    private val parts = mutableListOf<Part>()
    private val ids = linkedSetOf<String>()
    private val types = linkedSetOf<TourBlock>()
    private val methods = linkedSetOf<String>()

    val context: SpecTourContext

    init {
        whole(spec.useCaseSource.path)
        val commands = linkedSetOf<NavigationCommand>()
        for (link in spec.useCase.links) {
            val path = link.path
            when {
                spec.of(SourceKind.EVENT_MODEL).any { it.path == path } -> sections(path, link.element).forEach { commands += steps(path, it) }
                spec.zdls.any { it.path == path } -> link.element?.split('.')?.takeIf { it.size == 2 }?.let { (service, name) -> commands += named(service, name, path) } ?: whole(path)
                else -> whole(path)
            }
        }
        for (command in commands) {
            if (command.service != null) method(command.service!!, command.name, command.zdl?.file)
            for (flow in spec.map.flows.filter { it.from == command.id }) reactions(flow.to)
        }
        for (block in types.sortedWith(compareBy({ it.file }, { it.from }))) add(block)
        background(methods + types.filter { it.kind == "entity" }.map { "#" + it.name } + spec.useCaseSource.path.substringAfterLast('/'))

        val sources = parts.joinToString("\n\n") { part ->
            val lines = spec.linesOf(part.path)!!
            "### " + nameOf(part, lines.size) + "\n" + (part.from..part.to).joinToString("\n") { "$it\t${lines[it - 1]}" }
        }
        val pointed = ids.joinToString("\n") { "- $it" }
        val version = Sha256.hex(pointed + "\n" + sources).take(VERSION)
        context = SpecTourContext("# Context: ${spec.useCase.title}\n\n- context: $version\n\n## Ids for `at`\n\n$pointed\n\n## Sources\n\n$sources\n", ids.toList(), version)
    }

    private fun nameOf(part: Part, size: Int) = part.path + if (part.from == 1 && part.to == size) "" else "#${part.from}-${part.to}"

    private fun add(path: String, from: Int, to: Int) {
        if (parts.none { it.path == path && it.from <= from && it.to >= to }) parts += Part(path, from, to)
    }

    private fun add(block: TourBlock) = add(block.file, block.from, block.to)

    private fun whole(path: String) {
        spec.linesOf(path)?.let { add(path, 1, it.size) }
    }

    /** The parts of an event model that a link names, and adds them: the heading of each one. All the file when there is no such heading. */
    private fun sections(path: String, element: String?): List<String?> {
        val lines = spec.linesOf(path)!!
        val headings = lines.withIndex().filter { HEADING.containsMatchIn(it.value) }.map { it.index to it.value.dropWhile { c -> c == '#' }.trim() }
        val found = Anchors.slugs(headings.map { it.second }).indexOf(element?.let(Markdown::anchor))
        if (found < 0) {
            whole(path)
            return listOf(null)
        }
        val (from, heading) = headings[found]
        val level = lines[from].takeWhile { it == '#' }.length
        val to = headings.drop(found + 1).firstOrNull { (line, _) -> lines[line].takeWhile { it == '#' }.length <= level }?.first ?: lines.size
        add(path, from + 1, (to downTo from + 1).first { lines[it - 1].isNotBlank() })
        return listOf(heading)
    }

    /** The commands of a journey. The ids of its steps, with what is behind them, can be pointed to. */
    private fun steps(path: String, heading: String?): List<NavigationCommand> {
        val map = spec.map
        val steps = map.sequences.filter { spec.paths.of(it.file) == path && (heading == null || it.name == heading) }.flatMap { it.steps }.distinct()
        val commands = mutableListOf<NavigationCommand>()
        for (step in steps) {
            ids += step
            map.screens.firstOrNull { it.id == step }?.views.orEmpty().forEach { ids += "view:$it" }
            val command = map.actions.firstOrNull { it.id == step }?.let { action -> map.commands.firstOrNull { it.id == action.command } } ?: continue
            commands += command
            pointed(command)
        }
        return commands.distinct()
    }

    /** What a link to a command of a ZDL names: the ids of it and of the forms that ask for it. */
    private fun named(service: String, name: String, path: String): List<NavigationCommand> {
        method(service, name, path)
        return spec.map.commands.filter { it.service == service && it.name == name && it.zdl?.file == path }.onEach { command ->
            for (action in spec.map.actions.filter { it.id in command.actions }) {
                ids += action.screen
                ids += action.id
            }
            pointed(command)
        }
    }

    private fun pointed(command: NavigationCommand) {
        ids += "command:" + command.id
        for (flow in spec.map.flows.filter { it.from == command.id }) ids += (if (spec.map.events.any { it.id == flow.to }) "event:" else "view:") + flow.to
    }

    /** What happens by an event: the listeners, and the flows that wait for it. */
    private fun reactions(event: String) {
        for (reaction in spec.map.events.firstOrNull { it.id == event }?.reactions.orEmpty()) {
            if (reaction.kind == NavigationReactionKind.LISTENER) method(reaction.service ?: continue, reaction.command ?: continue, reaction.place.file)
            else whole(reaction.place.file)
        }
    }

    /** A command or a query with what it takes, what it gives, the aggregates of its service and what it calls. */
    private fun method(service: String, name: String, file: String?) {
        val zdl = (spec.zdls.filter { it.path == file } + spec.zdls).firstOrNull { it.method(service, name) != null } ?: return
        if (!methods.add("$service.$name")) return
        val header = zdl.header(zdl.service(service)!!)
        val method = zdl.method(service, name)!!
        add(header)
        add(method)
        (names(method) + names(header)).forEach { type(it, zdl) }
        for (call in CALLS.findAll(method.text)) method(call.groupValues[1], call.groupValues[2], zdl.path)
    }

    /** A type with the ones it names, and with its rules. The one of the same file goes first. */
    private fun type(name: String, zdl: TourZdl) {
        val block = (listOf(zdl) + spec.zdls).firstNotNullOfOrNull { file -> file.blocks.firstOrNull { it.name == name && it.kind != "service" && it.kind != "rules" } } ?: return
        if (!types.add(block)) return
        val home = spec.zdls.first { it.path == block.file }
        types += home.blocks.filter { it.kind == "rules" && it.name == name }
        names(block).forEach { type(it, home) }
    }

    private fun names(block: TourBlock): Set<String> = TYPE.findAll(block.text.replace(COMMENT, "")).map { it.value }.toSet()

    /** The brief and the scope whole, the beginning of each ADR, and the guarantees that name one of [names]. */
    private fun background(names: Set<String>) {
        for (file in spec.background) {
            val lines = spec.linesOf(file.path)!!
            if (!file.path.endsWith(CONTRACT)) {
                add(file.path, 1, if (ADR.containsMatchIn(file.path)) minOf(ADR_LINES, lines.size) else lines.size)
                continue
            }
            val named = Regex(names.joinToString("|", "(?:", ")(?!\\w)") { Regex.escape(it) })
            val headings = lines.indices.filter { lines[it].startsWith("## ") } + lines.size
            for ((from, to) in headings.zipWithNext()) {
                val section = lines.subList(from, to)
                if (section.any { named.containsMatchIn(it) }) add(file.path, from + 1, from + 1 + section.indexOfLast { it.isNotBlank() })
            }
        }
    }

    private companion object {
        const val VERSION = 12
        const val ADR_LINES = 40
        const val CONTRACT = "verification-contract.md"
        val ADR = Regex("(?:^|/)adrs?/", RegexOption.IGNORE_CASE)
        val HEADING = Regex("^#{1,6} ")
        val TYPE = Regex("\\b[A-Z]\\w+")
        val COMMENT = Regex("/\\*[\\s\\S]*?\\*/|//[^\\n]*")
        val CALLS = Regex("@calls\\([^)]*?\\bcommand:\\s*\"?(\\w+)\\.(\\w+)")
    }
}
