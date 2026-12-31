package io.zenwave360.language.docs.dossier

import io.zenwave360.language.docs.Dossier
import io.zenwave360.language.docs.DossierChange
import io.zenwave360.language.docs.DossierInput
import io.zenwave360.language.docs.DossierNode
import io.zenwave360.language.docs.DossierNodeKind
import io.zenwave360.language.docs.DossierPreset
import io.zenwave360.language.docs.DossierProblem
import io.zenwave360.language.docs.DossierProblemKind
import io.zenwave360.language.docs.DossierSeverity
import io.zenwave360.language.docs.internal.Anchors
import io.zenwave360.language.docs.internal.Markdown
import io.zenwave360.language.docs.internal.PageText
import io.zenwave360.language.docs.internal.asMap
import io.zenwave360.language.docs.internal.ruleKey
import io.zenwave360.language.docs.internal.string
import io.zenwave360.language.docs.pages.FlowContent
import io.zenwave360.language.zdl.view.CommandAdapter
import io.zenwave360.language.zdl.view.ZdlAggregate
import io.zenwave360.language.zdl.view.ZdlCommand
import io.zenwave360.language.zdl.view.ZdlCommandToMermaidClassDiagramTransformer
import io.zenwave360.language.zdl.view.ZdlDomain
import io.zenwave360.language.zdl.view.ZdlEventToMermaidClassDiagramTransformer
import io.zenwave360.language.zdl.view.ZdlType
import io.zenwave360.language.zdl.view.ZdlTypeKind
import io.zenwave360.language.zfl.semantic.ZflEndVariant

/**
 * The document of what an outline has checked: `#` the dossier, `##` a part or a flow, `###` a use case, a block or a context,
 * `####` an aggregate or a group and `#####` a command or an event. Anchors are keyed by the ids of the outline.
 */
internal class DossierPage(private val input: DossierInput, private val outlines: DossierOutlines = DossierOutlines.of(input)) {
    private val model = outlines.model
    private val parts = shown(outlines.outline.parts)
    private val chosen = parts.flatMap(::ids).toSet()
    private val architects = input.selection.preset == DossierPreset.ARCHITECTS
    private val page = PageText.DOSSIER
    private val problems = mutableListOf<DossierProblem>()

    /** Per context, the entities whose fields the document already has, with the entry where they are: each thing is written once. */
    private val opened = mutableMapOf<String, String>()

    /** The parts of the event models that the document already has: each is drawn in the first use case that shows it. */
    private val drawn = mutableSetOf<String>()

    /** The diagrams of the aggregates and events, by their id: both passes have the same. */
    private val diagrams = mutableMapOf<String, String>()

    fun render(): Dossier {
        // First pass collects the headings and the problems, second pass links to the headings.
        val first = Anchors()
        build(first)
        val found = problems.toList()
        opened.clear()
        drawn.clear()
        return Dossier(build(first.resolve()), outlines.outline.problems + found)
    }

    /** What is checked under checked elements, without the groups that lose all their elements. */
    private fun shown(nodes: List<DossierNode>): List<DossierNode> = nodes.filter { it.checked && it.kind != DossierNodeKind.MISSING }.map { it.copy(children = shown(it.children)) }
        .filter { it.children.isNotEmpty() || it.kind != DossierNodeKind.PART && it.kind != DossierNodeKind.GROUP }

    private fun ids(node: DossierNode): List<String> = listOf(node.id) + node.children.flatMap(::ids)

    private fun build(anchors: Anchors): String = buildString {
        append(anchors.heading(1, page.heading(input.title).ifEmpty { page.heading(model.system ?: model.contexts.singleOrNull()?.document?.title) }.ifEmpty { TITLE }))
        append(versions())
        // Before the parts, so its heading is numbered in page order, as Markdown viewers number it.
        append(anchors.toc { level, key -> level == 2 || key != null && key.startsWith(CONTEXT) })
        append(changes(anchors))
        for (part in parts) {
            append(
                when (part.id) {
                    Ids.ITERATION -> iteration(part, anchors)
                    Ids.USE_CASES -> useCases(part, anchors)
                    Ids.GUARANTEES -> guarantees(part, anchors)
                    Ids.FLOWS -> part.children.joinToString("") { flow(it, anchors) }
                    Ids.BLUEPRINTS -> anchors.heading(2, "Blueprints") + part.children.joinToString("") { blueprint(it, anchors) }
                    Ids.ADRS -> adrs(part, anchors)
                    Ids.LIFECYCLES -> lifecycles(part, anchors)
                    else -> glossary(part, anchors)
                },
            )
        }
        if (parts.isEmpty()) append("Nothing is selected.\n")
    }.trimEnd() + "\n"

    /** What [render] writes; a model it cannot write is a problem, and leaves no heading behind. */
    private fun guarded(anchors: Anchors, id: String, scopes: List<String>, levels: Int, render: (Anchors) -> String): String = try {
        anchors.section(scopes, levels, render)
    } catch (e: Exception) {
        problems += DossierProblem(DossierSeverity.ERROR, DossierProblemKind.UNREADABLE, "cannot write it: ${reason(e)}", id.substringBefore('#'), id)
        ""
    }

    private fun versions(): String = buildString {
        val draft = input.versions.any { it.uncommitted }
        append(listOfNotNull(if (draft) "**Draft**" else null, input.selection.preset.title, input.date?.let { page.text(it) }).joinToString(" · ")).append("\n\n")
        val headers = listOf("Source", "Tag", "Commit") + if (draft) listOf("State") else emptyList()
        val rows = input.versions.map { v ->
            listOf(page.code(v.repository), v.tag?.let(page::code), v.commit?.let(page::code)) + if (draft) listOf(if (v.uncommitted) "uncommitted changes" else "") else emptyList()
        }
        append(table(headers, rows))
    }

    /** A table and an empty line, or nothing without rows. */
    private fun table(headers: List<String>, rows: List<List<String?>>): String = Markdown.table(headers, rows).let { if (it.isEmpty()) "" else it + "\n" }

    // ---- changes -----------------------------------------------------------------------------

    /** What changed since the other version, also what the document does not show (spec:flows/dossier#dos-r14). */
    private fun changes(anchors: Anchors): String {
        val changes = model.changes ?: return ""
        val shown = mutableSetOf<String>()
        fun visit(node: DossierNode) { shown += if (node.kind == DossierNodeKind.EVENT_MODEL) Ids.eventModelPart(node.id) else node.id; node.children.forEach(::visit) }
        parts.forEach(::visit)
        val contexts = (model.contexts.map { it.id } + changes.all.filter { it.element.context != null }.map { it.element.source }).distinct()

        fun context(element: Element) = page.heading(Names.contextTitle(element.context.orEmpty(), model.system))
        // Two elements of a kind that read the same are told apart by their service or aggregate, or by their file.
        val alike = changes.all.groupBy { Triple(it.element.kind, it.element.name, it.element.context) }.filterValues { it.size > 1 }
        fun line(change: Change): String {
            val element = change.element
            val others = alike[Triple(element.kind, element.name, element.context)].orEmpty().map { it.element }
            val name = (if (others.isEmpty()) element.name else element.fullName).let { if (element.kind == DossierNodeKind.BLUEPRINT) Names.contextTitle(it, model.system) else it }
            val label = if (element.context == null && element.id in shown) page.heading(name) else page.code(name)
            val key = when (element.kind) {
                DossierNodeKind.USE_CASE -> USE_CASE + element.id
                DossierNodeKind.BLUEPRINT -> CONTEXT + element.id
                DossierNodeKind.EVENT_MODEL -> EVENT_MODEL + element.id
                DossierNodeKind.RULE -> element.source + "#rules"
                else -> element.id
            }
            return buildString {
                append("- ").append(change.change.word()).append(": ").append(if (element.id in shown) anchors.link(key, label) else label)
                if (contexts.size > 1 && element.context != null) append(", in ").append(anchors.link(CONTEXT + element.source, context(element)))
                if (others.any { it.source != element.source }) append(", in ").append(page.code(element.source))
                val more = listOf(if (change.change != DossierChange.REMOVED && element.id !in shown) "left out" else "", differences(change)).filter { it.isNotEmpty() }
                if (more.isNotEmpty()) append(" (").append(more.joinToString("; ")).append(")")
                append('\n')
            }
        }
        return buildString {
            append(anchors.heading(2, if (changes.label.isBlank()) "Changes" else "Changes since " + label(changes.label)))
            for ((kind, title) in CHANGED_KINDS) {
                val group = changes.all.filter { it.element.kind == kind }.sortedBy { it.change }
                if (group.isNotEmpty()) append("**").append(title).append("**\n\n").append(group.joinToString("") { line(it) }).append('\n')
            }
            val files = changes.notCompared.joinToString(", ") { page.code(it) }
            val whole = changes.notCompared.isEmpty() && changes.missing.isEmpty()
            if (changes.all.isEmpty() && whole) append("No changes in the use cases, the flows and the models.\n\n")
            else if (changes.all.isEmpty() && changes.compared) append("No changes in the other files.\n\n")
            // Not a warning for who makes the document: who approves it must not take silence for no change.
            if (files.isNotEmpty()) append("Not compared, one of the two versions cannot be read: ").append(files).append(".\n\n")
            if (changes.missing.isNotEmpty()) {
                append("Not compared, there is no ").append(if (changes.label.isBlank()) "older version" else label(changes.label)).append(" for: ")
                append(changes.missing.joinToString(", ") { page.code(it.path) + if (it.files > 1) " (${it.files} files)" else "" }).append(".\n\n")
            }
        }
    }

    /** A tag or a commit as code; one with markup is escaped text, and none can close the heading. */
    private fun label(text: String): String = page.code(text).takeIf { it.startsWith("`") } ?: page.heading(text)

    private fun DossierChange.word(): String = name.lowercase().replaceFirstChar { it.uppercase() }

    /** `fields: +a, -b, c`: what came, what went and what is not the same. */
    private fun differences(change: Change): String = change.differences.joinToString("; ") { d ->
        val names = d.added.map { "+" + page.code(it) } + d.removed.map { "-" + page.code(it) } + d.changed.map(page::code)
        val told = names.take(MAX_NAMES) + if (names.size > MAX_NAMES) listOf("${names.size - MAX_NAMES} more") else emptyList()
        d.label + if (told.isEmpty()) "" else ": " + told.joinToString(", ")
    }

    /** The mark of an element that is new or changed. It is never in the heading, whose anchor stays. */
    private fun mark(id: String): String = model.changes?.get(id)?.let { "**${it.change.word()}**" }.orEmpty()

    /** [mark] as a paragraph under the heading of the element. */
    private fun marked(id: String): String = mark(id).let { if (it.isEmpty()) "" else it + "\n\n" }

    /** A link to a file of the sources, at a [line] or a [heading] of it (spec:flows/dossier#dos-r28). */
    private fun source(path: String, line: Int? = null, heading: String? = null, label: String? = null): String {
        val at = line?.let { "#L$it" } ?: heading?.ifEmpty { null }?.let { "#$it" }.orEmpty()
        val name = page.code(model.paths.shown(path) + line?.let { ":$it" }.orEmpty())
        return "[${label ?: name}](${if ("://" in path) path else Markdown.path(path)}$at)"
    }

    /** The source of an element of a model. */
    private fun source(context: Context, elementId: String, label: String? = null): String = source(context.id, context.lineOf(elementId), label = label)

    // ---- the iteration -----------------------------------------------------------------------

    /** What the iteration is for and what it leaves out (spec:flows/dossier#dos-r30). */
    private fun iteration(part: DossierNode, anchors: Anchors): String = buildString {
        val iteration = model.iteration!!
        append(anchors.heading(2, "Iteration " + page.heading(iteration.title), Ids.ITERATION))
        for (block in part.children) {
            if (block.id.endsWith(Ids.GOAL)) append("**Goal:** ").append(page.paragraph(iteration.goal!!)).append("\n\n")
            else append("**Left out**\n\n").append(iteration.leftOut.joinToString("") { "- ${page.paragraph(it)}\n" }).append('\n')
        }
        append("Source: ").append(source(iteration.source.path)).append(".\n\n")
    }

    /** What must be demonstrated before release: for stakeholders what and why, for architects also how. */
    private fun guarantees(part: DossierNode, anchors: Anchors): String = buildString {
        val contract = model.contract!!
        append(anchors.heading(2, "Guarantees"))
        append(if (contract.approved == null) "Not approved yet." else "Approved: ${page.text(contract.approved)}.").append(" Source: ").append(source(contract.source.path)).append(".\n\n")
        for (node in part.children) {
            val guarantee = contract.guarantees.first { it.id == node.id }
            append(anchors.heading(3, page.heading(guarantee.title), guarantee.id))
            if (guarantee.text.isNotEmpty()) append(page.paragraph(guarantee.text)).append("\n\n")
            for ((name, text) in guarantee.fields) {
                val why = name.equals(WHY, ignoreCase = true)
                if (!architects && !why) continue
                if (name.equals("Source", ignoreCase = true)) append("- **Comes from:** ").append(linked(contract.source.path, text, anchors)) else append("- **").append(page.text(name)).append(":** ").append(page.paragraph(text))
                append('\n')
            }
            append("- **Source:** ").append(source(contract.source.path, heading = guarantee.slug)).append("\n\n")
        }
    }

    /** The [text] of the file [from], with the links to what the dossier knows. */
    private fun linked(from: String, text: String, anchors: Anchors): String = buildString {
        var end = 0
        for (match in LINK.findAll(text)) {
            append(page.paragraph(text.substring(end, match.range.first)).let { if (end > 0 && text[end] == ' ') " " + it.trimStart() else it })
            val (label, href) = match.destructured
            val link = ModelLink(label.trim('`'), model.paths.resolve(from, href.substringBefore('#')), href.substringAfter('#', "").ifEmpty { null })
            if (isNotEmpty() && !last().isWhitespace() && text.getOrNull(match.range.first - 1) == ' ') append(' ')
            append(when {
                "://" in href -> page.paragraph(match.value)
                anchors.has(USE_CASE + link.path) -> anchors.link(USE_CASE + link.path, page.heading(label))
                model.knows(link.path) -> modelLink(link, anchors)
                else -> source(link.path, heading = link.element, label = page.heading(label))
            })
            end = match.range.last + 1
        }
        append(page.paragraph(text.substring(end)).let { if (text.getOrNull(end) == ' ') " " + it.trimStart() else it })
    }

    // ---- use cases ---------------------------------------------------------------------------

    private fun useCases(part: DossierNode, anchors: Anchors): String = buildString {
        append(anchors.heading(2, "Use cases"))
        for (node in part.children) {
            val useCase = model.useCases.first { it.source.path == node.id }
            append(anchors.heading(3, page.heading(useCase.title), USE_CASE + node.id)).append(marked(node.id))
            useCase.actor?.let { append("- **Actor:** ").append(page.paragraph(it)).append('\n') }
            useCase.goal?.let { append("- **Goal:** ").append(page.paragraph(it)).append('\n') }
            val taken = model.iteration?.useCases?.firstOrNull { it.path == node.id }?.outcomes.orEmpty()
            if (useCase.outcomes.isNotEmpty()) append("- **Outcomes:**\n").append(useCase.outcomes.mapIndexed { i, text -> "  ${if (taken.isEmpty()) "-" else "${i + 1}."} ${page.paragraph(text)}\n" }.joinToString(""))
            if (taken.isNotEmpty()) append("- **In this iteration:** ").append(if (taken.size == 1) "outcome " else "outcomes ").append(taken.joinToString(", ")).append('\n')
            if (useCase.links.isNotEmpty()) {
                append("- **Model:** ").append(useCase.links.joinToString(", ") { modelLink(it, anchors) })
                val contexts = useCase.links.flatMap { link ->
                    model.flows(link).flatMap { flow -> flow.commands.mapNotNull { it.context } } + model.eventModelParts(link).flatMap(model::reach).mapNotNull(model::contextOf)
                }.distinct()
                if (architects && contexts.isNotEmpty()) append(". Contexts: ").append(contexts.joinToString(", ") { contextLink(it, anchors) })
                append('\n')
            }
            append("- **Source:** ").append(source(node.id)).append("\n\n")
            node.children.forEach { append(eventModel(useCase, it, anchors)) }
        }
    }

    /** The diagrams of an event model that [useCase] links to, as their author wrote them, the first time only (spec:flows/dossier#dos-r26). */
    private fun eventModel(useCase: UseCase, node: DossierNode, anchors: Anchors): String {
        val id = Ids.eventModelPart(node.id)
        if (!drawn.add(id)) return ""
        val (link, part) = useCase.links.firstNotNullOf { link -> model.eventModelParts(link).firstOrNull { it.id == id }?.let { link to it } }
        val title = if (model.eventModelParts(link).size == 1) link.label else part.title.orEmpty()
        return anchors.heading(4, page.heading(title).ifEmpty { page.heading(node.title) }, EVENT_MODEL + id) + marked(id) + "Source: ${source(id.substringBefore('#'), heading = part.slug)}.\n\n" + part.diagrams.joinToString("") { Markdown.fence(it.language, it.text) + "\n" }
    }

    /** The exact name of what a use case links to, and its context, linked when they are in the document. */
    private fun modelLink(link: ModelLink, anchors: Anchors): String {
        model.flows(link).let { flows -> if (flows.isNotEmpty()) return flows.joinToString(", ") { flow ->
            page.heading(flow.title).let { if (anchors.has(flow.id)) anchors.link(flow.id, it) else source(flow.source.path, flow.flow?.sourceRef?.line, label = it) }
        } }
        model.eventModelParts(link).let { parts ->
            if (parts.isNotEmpty()) return parts.joinToString(", ") { part ->
                val label = page.heading(if (parts.size == 1) link.label else part.title ?: link.label)
                if (anchors.has(EVENT_MODEL + part.id)) anchors.link(EVENT_MODEL + part.id, label) else source(link.path, heading = part.slug, label = label)
            }
        }
        val target = model.target(link) ?: return page.heading(link.label)
        val context = model.contextOf(target)!!
        if (context.id == target) return contextLink(context, anchors)
        if (context.domain.services.any { it.name == link.element }) return page.code(link.element!!) + ", in " + contextLink(context, anchors)
        val name = context.commands.firstOrNull { context.commandId(it) == target && link.element!!.endsWith("." + it.name) }?.let(context::name) ?: link.element!!
        return (if (anchors.has(target)) anchors.link(target, page.code(name)) else source(context, target, page.code(name))) + ", in " + contextLink(context, anchors)
    }

    private fun contextLink(context: Context, anchors: Anchors) = anchors.link(CONTEXT + context.id, page.heading(model.title(context)))

    // ---- flows -------------------------------------------------------------------------------

    private fun flow(node: DossierNode, anchors: Anchors): String {
        val flow = model.flows.first { it.id == node.id }
        val content = flow.document.rendered
        return buildString {
            append(anchors.heading(2, page.heading(flow.title), flow.id)).append(marked(flow.id))
            append(FlowContent.description(flow.flow, flow.flow?.name.orEmpty(), page))
            append("Source: ").append(source(flow.source.path, flow.flow?.sourceRef?.line)).append(".\n\n")
            if (content == null || flow.flow == null) return@buildString
            val both = node.children.map { it.id }.containsAll(listOf("${flow.id}#steps", "${flow.id}#happyPath"))
            for (block in node.children) {
                append(guarded(anchors, block.id, listOf(flow.id + "/", ""), 1) { section ->
                    val blocks = FlowContent(content, section, page = page)
                    val story = flow.story!!
                    when (block.id.substringAfterLast('#')) {
                        "steps" -> steps(flow, story, if (both) "Happy path, step by step" else "Happy path", section)
                        "happyPath" -> blocks.happyPath()
                        "flowchart" -> blocks.flowchart()
                        "alternativePaths" -> alternativePaths(flow, story, section)
                        "ends" -> ends(flow, story, section)
                        "systems" -> systems(flow, section)
                        "rules" -> flowRules(flow, section)
                        else -> blocks.alternativePaths()
                    }
                })
            }
        }
    }

    /** The commands of the happy path in order, each with who or what runs it and what the ZFL says about it (spec:flows/dossier#dos-r9). */
    private fun steps(flow: Flow, story: FlowStory, title: String, anchors: Anchors): String {
        if (story.steps.isEmpty()) return ""
        return buildString {
            append(anchors.heading(2, title))
            story.steps.forEachIndexed { i, step ->
                val command = step.command
                val start = story.start.takeIf { i == 0 }
                append(i + 1).append(". ").append(actor(command.actor ?: start?.actor)).append(run(flow, command, anchors))
                if (step.waits.isNotEmpty()) append(", which also waits for ").append(step.waits.joinToString(" and ") { events -> events.joinToString(" or ") { page.code(it) } })
                append('.').append(sentences(start?.description, command.description)).append('\n')
            }
            if (story.ends.isNotEmpty()) append("\nEnds with ").append(story.ends.joinToString(" and ") { page.code(it) }).append(".\n")
            for ((start, commands) in story.otherStarts.filter { it.second.isNotEmpty() }) {
                append("\nIt can also start with ").append(actor(start.actor)).append(commands.joinToString(" and ") { run(flow, it, anchors) }).append('.')
                append(sentences(start.description, commands.first().description)).append('\n')
            }
            append('\n')
        }
    }

    private fun actor(name: String?): String = if (name == null) "" else "**${page.text(name)}**: "

    private fun sentences(vararg javadocs: String?): String = javadocs.filter { !it.isNullOrBlank() }.joinToString("") { " " + oneLine(it) }

    /** A Javadoc on one line, for a cell or an item of a list. */
    private fun oneLine(javadoc: String?): String = page.paragraph(Markdown.javadoc(javadoc))

    /** A command of a flow, linked to its entry when the document has it, with its system when another one has the same name. */
    private fun code(flow: Flow, command: FlowCommand, anchors: Anchors): String {
        val label = page.code(command.command?.let { command.context!!.name(it) } ?: command.name)
        val link = if (command.command == null) label else anchors.link(command.context!!.commandId(command.command), label)
        return link + if (flow.ambiguous(command)) " (${page.text(command.system.orEmpty())})" else ""
    }

    /** A command with its timer: `, 10 minutes after X`. */
    private fun run(flow: Flow, command: StoryCommand, anchors: Anchors): String {
        val timer = command.timer ?: return code(flow, flow.command(command), anchors)
        val time = when {
            timer.after != null -> listOfNotNull(timer.duration?.let(page::text), "after", page.code(timer.after)).joinToString(" ")
            timer.at != null -> "at " + page.code(timer.at)
            else -> page.text(timer.text.orEmpty())
        }
        return code(flow, flow.command(command), anchors) + ", " + time
    }

    private fun alternativePaths(flow: Flow, story: FlowStory, anchors: Anchors): String {
        val rows = story.branches.sortedBy { b -> flow.commands.indexOfFirst { it.name == b.command.name && it.system == b.command.system } }.map { b ->
            val from = actor(b.start?.actor) + run(flow, b.command, anchors) + (if (b.on.isEmpty()) "" else ", on " + b.on.joinToString(" and ") { page.code(it) })
            val end = b.ends.takeIf { it.isNotEmpty() }?.joinToString(" and ") { page.code(it) } ?: b.back?.let { "back to " + page.code(it.name) } ?: "no end"
            listOf(from, b.steps.joinToString(" → ") { page.code(it) }, end)
        }.distinct()
        return if (rows.isEmpty()) "" else anchors.heading(2, "Alternative paths") + table(listOf("Starts at", "Path", "End"), rows)
    }

    private fun ends(flow: Flow, story: FlowStory, anchors: Anchors): String {
        val end = flow.flow!!.end
        if (end.endOutcomes.isEmpty()) return ""
        val states = end.outcomes.associate { it.name to it.variants.map(::state).filter(String::isNotEmpty).distinct().joinToString("<br>") }
        val withStates = states.values.any { it.isNotEmpty() }
        val rows = end.endOutcomes.map { (name, events) ->
            listOf(page.code(name), events.joinToString(", ") { page.code(it) }) + if (withStates) listOf(states[name]) else emptyList()
        }
        return buildString {
            append(anchors.heading(2, "Ends"))
            append(table(listOf("End", "Event") + if (withStates) listOf("State") else emptyList(), rows))
            if (story.unreached.isNotEmpty()) append("No path of the flow gets to ").append(story.unreached.joinToString(" or ") { page.code(it) }).append(".\n\n")
            end.description?.takeIf { it.isNotBlank() }?.let { append(page.javadoc(it).trim()).append("\n\n") }
        }
    }

    /** `Order: CANCELLED, Payment: none, DECLINED or VOIDED`, and `no Order` for one that does not exist. */
    private fun state(variant: ZflEndVariant): String = variant.expectedStates.entries.joinToString(", ") { (member, states) ->
        if (states == listOf(ZflEndVariant.NONE)) "no ${page.text(member)}"
        else page.text(member) + ": " + (listOf(states.dropLast(1).joinToString(", ")) + states.takeLast(1)).filter { it.isNotEmpty() }.joinToString(" or ") { page.text(it) }
    }

    private fun systems(flow: Flow, anchors: Anchors): String {
        // The systems in the order of the story, as the blueprints.
        val rows = (flow.commands.mapNotNull { it.system } + flow.systems.keys).distinct().map { name ->
            val commands = flow.commands.filter { it.system == name }.joinToString(", ") { code(flow, it, anchors) }
            listOf(page.code(name), commands, flow.systems[name]?.let { contextLink(it, anchors) })
        }
        return if (rows.isEmpty()) "" else anchors.heading(2, "Systems") + table(listOf("System", "Commands in this flow", "Blueprint"), rows)
    }

    /** The rules of a flow, then the ones that always hold (`@invariant`). */
    private fun flowRules(flow: Flow, anchors: Anchors): String {
        val rules = flow.flow!!.rules
        if (rules.isEmpty()) return ""
        val (always, others) = rules.partition { "invariant" in it.options }
        fun list(title: String, items: List<String>) = if (items.isEmpty()) "" else title + items.joinToString("") + "\n"
        return anchors.heading(2, "Rules") + list("", others.map { rule(it.name, it.value, it.javadoc) }) +
            list("Always true:\n\n", always.map { rule(it.name, it.value, it.javadoc) })
    }

    private fun rule(name: String, text: String, javadoc: String?, mark: String = ""): String =
        "- ${page.code(name)}${if (mark.isEmpty()) "" else " ($mark)"}: " + listOf(page.paragraph(text), oneLine(javadoc)).filter { it.isNotEmpty() }.joinToString(". ") + "\n"

    // ---- blueprints --------------------------------------------------------------------------

    private fun blueprint(node: DossierNode, anchors: Anchors): String {
        val context = model.contexts.first { it.id == node.id }
        val shown = node.children.flatMap { it.children }.map { it.id }.toSet()
        return buildString {
            append(anchors.heading(3, page.heading(model.title(context)), CONTEXT + context.id)).append(marked(context.id))
            context.document.model.string("javadoc")?.let { append(page.javadoc(it)).append("\n\n") }
            val users = node.usedBy.filter { anchors.has(USE_CASE + it) }.map { id -> anchors.link(USE_CASE + id, page.heading(model.useCases.first { it.source.path == id }.title)) }
            if (users.isNotEmpty()) append("Used by ${users.joinToString(", ")}. ")
            append("Source: ").append(source(context.id)).append(".\n\n")
            if (architects) append(leftOut(context, shown))
            for (group in node.children) {
                val ids = group.children.map { it.id }
                fun entries(title: String, write: (String, Anchors) -> String) {
                    append(anchors.heading(4, title))
                    for (id in ids) append(guarded(anchors, id, listOf(""), 0) { write(id, it) })
                }
                when (group.id.substringAfterLast('#')) {
                    "apis" -> append(apis(context, shown, anchors))
                    "aggregates" -> {
                        val byId = context.aggregates.associateBy(context::aggregateId)
                        for (id in ids) append(guarded(anchors, id, listOf(""), 0) { aggregate(context, byId.getValue(id), id, it) })
                    }
                    "entities" -> {
                        val byId = context.entities.associateBy { context.entityId(it.name) }
                        for (id in ids) append(guarded(anchors, id, listOf(""), 0) { entity(context, byId.getValue(id), id, it) })
                    }
                    "commands" -> context.commands.associateBy(context::commandId).let { byId -> entries("Commands") { id, a -> command(context, byId.getValue(id), id, a) } }
                    "events" -> context.events.associateBy { context.eventId(it.name) }.let { byId -> entries("Events") { id, a -> event(context, byId.getValue(id), id, a) } }
                    "rules" -> {
                        val byId = context.rules.associateBy(context::ruleId)
                        val repeated = context.rules.groupBy { it.name }.filterValues { it.size > 1 }.keys
                        append(anchors.heading(4, "Rules", group.id))
                        for (r in ids.map(byId::getValue)) append(rule(if (r.name in repeated) ruleKey(r.aggregate, r.name) else r.name, r.value, r.javadoc, mark(context.ruleId(r))))
                        append('\n')
                    }
                }
            }
        }
    }

    /** One line with what the context has and the document does not (spec:flows/dossier#dos-r7). */
    private fun leftOut(context: Context, shown: Set<String>): String {
        val names = (context.commands.map { context.commandId(it) to context.name(it) } + context.aggregates.map { context.aggregateId(it) to it.name } +
            context.entities.map { context.entityId(it.name) to it.name } + context.events.map { context.eventId(it.name) to it.name }).filter { it.first !in shown }.map { page.code(it.second) }
        val rules = context.rules.count { context.ruleId(it) !in shown }
        val all = names + if (rules == 0) emptyList() else listOf(if (rules == 1) "1 rule" else "$rules rules")
        return if (all.isEmpty()) "" else "Left out: ${all.joinToString(", ")}.\n\n"
    }

    private fun apis(context: Context, shown: Set<String>, anchors: Anchors): String {
        val rows = context.commands.filter { context.commandId(it) in shown }.flatMap { c ->
            c.adapters.filterIsInstance<CommandAdapter.Rest>().map { listOf(page.code("${it.method} ${it.path}"), anchors.link(context.commandId(c), page.code(context.name(c)))) }
        }
        return if (rows.isEmpty()) "" else anchors.heading(4, "APIs") + table(listOf("Operation", "Command"), rows)
    }

    /** Its class diagram, its lifecycle and its fields folded (spec:flows/dossier#dos-r20). */
    private fun aggregate(context: Context, aggregate: ZdlAggregate, id: String, anchors: Anchors): String = buildString {
        append(anchors.heading(4, "Aggregate " + page.code(aggregate.name), id)).append(marked(id))
        aggregate.javadoc?.let { append(page.javadoc(it)).append("\n\n") }
        append("Source: ").append(source(context, id)).append(".\n\n")
        if (id + Ids.CLASSES in chosen) append(diagram(id + Ids.CLASSES) { context.classDiagrams[aggregate.name] })
        if (id + Ids.STATES in chosen) append(diagram(id + Ids.STATES) { context.lifecycles[aggregate.name]?.mermaid })
        append(fields(context, "Fields of", aggregate.root, id, anchors))
    }

    private fun diagram(id: String, make: () -> String?): String = diagrams.getOrPut(id) { make()?.let { Markdown.mermaid(it) + "\n" }.orEmpty() }

    private fun entity(context: Context, entity: ZdlType, id: String, anchors: Anchors): String = buildString {
        append(anchors.heading(4, "Entity " + page.code(entity.name), id)).append(marked(id))
        entity.javadoc?.let { append(page.javadoc(it)).append("\n\n") }
        append("Source: ").append(source(context, id)).append(".\n\n")
        append(fields(context, "Fields of", entity.name, id, anchors))
    }

    /** What triggers a command, what it calls and emits, and its input and output folded (spec:flows/dossier#dos-r22). */
    private fun command(context: Context, command: ZdlCommand, id: String, anchors: Anchors): String = buildString {
        append(anchors.heading(5, page.code(context.name(command)), id)).append(marked(id))
        command.javadoc?.let { append(page.javadoc(it)).append("\n\n") }
        val folded = StringBuilder()

        /** An aggregate of the document is a link, a type with fields is folded, and anything else is its name. */
        fun type(label: String, type: String?, array: Boolean, optional: Boolean): String? {
            if (type == null) return null
            val marks = listOfNotNull(if (array) "list" else null, if (optional) "optional" else null)
            val after = if (marks.isEmpty()) "" else " (${marks.joinToString(", ")})"
            aggregateLink(context, type, anchors)?.let { return it + after }
            opened["${context.id}#$type"]?.let { return anchors.link(it, page.code(type)) + after }
            val block = fields(context, label, type, id, anchors, marks)
            folded.append(block)
            return if (block.isEmpty()) page.code(type) + after else null
        }
        val input = listOfNotNull(if (command.hasId) page.code("id") else null, type("Input", command.parameter, false, command.parameterIsOptional))
        val output = listOfNotNull(type("Output", command.returnType, command.returnIsArray, command.returnIsOptional))
        val errors = command.errors.mapNotNull { type("Error", it, false, false) }
        val lines = listOf(
            "Triggered by" to command.adapters.map { trigger(context, it, anchors) } + timers(context, command),
            "Calls" to calls(context, command).map { (zdl, name) -> call(context, zdl, name, anchors) },
            "Emits" to command.events.map { group -> group.joinToString(" or ") { anchors.link(context.eventId(it), page.code(it)) } },
            "Input" to input,
            "Output" to output,
            "Errors" to errors,
            "Source" to listOf(source(context, id)),
        )
        append(lines(lines, command.javadoc))
        if (id + Ids.CLASSES in chosen) {
            val diagram = diagram(id + Ids.CLASSES) {
                ZdlCommandToMermaidClassDiagramTransformer { client(context, it)?.domain }.transform(context.domain, command.owner, command.name)?.mermaid
            }
            if (diagram.isNotEmpty()) append(details("Diagram of ${context.name(command)}", diagram))
        }
        append(folded)
    }

    /** A list of [lines], after the description [javadoc]: one that ends in a list with the same marker would take them as its own. */
    private fun lines(lines: List<Pair<String, List<String>>>, javadoc: String?): String {
        val shown = lines.filter { it.second.isNotEmpty() }
        val last = page.javadoc(javadoc).trim().split(Regex("\\n\\s*\\n")).last().lines().lastOrNull { LIST_ITEM.containsMatchIn(it) }
        val marker = if (last?.first() == '-') "*" else "-"
        return if (shown.isEmpty()) "" else shown.joinToString("") { (label, values) -> "$marker $label: ${values.joinToString(", ")}\n" } + "\n"
    }

    /** The `@timer` of a command: `timer`, with the channel or the text it is written with. */
    private fun timers(context: Context, command: ZdlCommand): List<String> = context.annotations(command).filter { it["name"] == "timer" }.map { option ->
        val value = option["value"]
        val name = value as? String ?: value.asMap().string("channel") ?: value.asMap().string("cron")
        "timer" + name?.let { " " + page.code(it) }.orEmpty()
    }

    private fun trigger(context: Context, adapter: CommandAdapter, anchors: Anchors): String = when (adapter) {
        is CommandAdapter.Rest -> page.code("${adapter.method} ${adapter.path}")
        is CommandAdapter.Listener -> event(client(context, adapter.zdl), adapter.event, context, anchors)
        is CommandAdapter.AsyncApi -> {
            // An AsyncAPI channel is the event that the only context with it publishes there.
            val owner = model.contexts.flatMap { c -> c.events.filter { it.channel == adapter.channel }.map { c to it.name } }.singleOrNull()
            if (owner == null) "channel ${page.code(adapter.channel)}" else event(owner.first, owner.second, context, anchors)
        }
    }

    /** `event X, in Payments`; the context only when it is another one. */
    private fun event(owner: Context?, name: String, from: Context, anchors: Anchors): String =
        "event " + if (owner == null) page.code(name) else anchors.link(owner.eventId(name), page.code(name)) + otherContext(owner, from, anchors)

    private fun otherContext(owner: Context, from: Context, anchors: Anchors) = if (owner === from) "" else ", in " + contextLink(owner, anchors)

    private fun call(context: Context, zdl: String?, name: String, anchors: Anchors): String {
        val owner = client(context, zdl) ?: return page.code(name)
        val called = owner.commands.singleOrNull { "${it.owner}.${it.name}" == name || it.name == name }
        return (if (called == null) page.code(name) else anchors.link(owner.commandId(called), page.code(name))) + otherContext(owner, context, anchors)
    }

    /** Where an event goes, its diagram and its fields folded (spec:flows/dossier#dos-r21). */
    private fun event(context: Context, event: ZdlType, id: String, anchors: Anchors): String = buildString {
        append(anchors.heading(5, page.code(event.name), id)).append(marked(id))
        event.javadoc?.let { append(page.javadoc(it)).append("\n\n") }
        append(
            lines(
                listOf(
                    "Emitted by" to context.commands.filter { event.name in it.eventNames }.map { anchors.link(context.commandId(it), page.code(context.name(it))) },
                    "Channel" to listOfNotNull(event.channel?.let(page::code)),
                    "Topic" to listOfNotNull(event.topic?.let(page::code)),
                    "Key" to listOfNotNull(event.key?.let(page::code)),
                    "Source" to listOf(source(context, id)),
                ),
                event.javadoc,
            ),
        )
        append(diagram(id) { ZdlEventToMermaidClassDiagramTransformer().transform(context.domain, event.name) })
        append(fields(context, "Fields of", event.name, id, anchors))
    }

    /** The context of `zdl client X "./x.zdl"`, or this one without a client. Null when it is not among the sources. */
    private fun client(context: Context, zdl: String?): Context? {
        if (zdl == null) return context
        val uri = context.document.apis[zdl].asMap()["uri"] as? String ?: return null
        return model.contexts.firstOrNull { it.id == model.paths.resolve(context.id, uri) }
    }

    /** The `@calls(zdl: X, command: Service.method)` of a command. */
    private fun calls(context: Context, command: ZdlCommand): List<Pair<String?, String>> =
        context.annotations(command).filter { it["name"] == "calls" }.mapNotNull { option -> option["value"].asMap().let { args -> args.string("command")?.let { args.string("zdl") to it } } }

    // ---- fields ------------------------------------------------------------------------------

    /** The link to the aggregate whose root is [type], or to the entity without one, when the document has it. */
    private fun aggregateLink(context: Context, type: String, anchors: Anchors): String? {
        val aggregate = context.aggregates.firstOrNull { it.root == type } 
        return (aggregate?.let(context::aggregateId) ?: context.entityId(type)).takeIf(anchors::has)?.let { anchors.link(it, page.code(type)) }
    }

    private fun fieldsOf(domain: ZdlDomain, type: String) = domain.fieldsOf(type) + domain.relationshipFieldsOf(type)

    /**
     * The types that the fields of [type] reach, each once and in order of appearance; the enums go last for an aggregate. An aggregate
     * root, or an entity with its own entry, is not one of them, and an entity that is [opened] in another entry is not followed.
     */
    private fun typesInside(context: Context, type: String, anchors: Anchors): List<String> {
        val domain = context.domain
        val found = linkedSetOf<String>()
        fun visit(name: String) {
            for (t in fieldsOf(domain, name).map { it.type }) {
                if (t != type && domain.kindOf(t) != null && t !in domain.aggregateRoots && !anchors.has(context.entityId(t)) && found.add(t) && "${context.id}#$t" !in opened) visit(t)
            }
        }
        visit(type)
        return if (type in domain.aggregateRoots) found.sortedBy { domain.kindOf(it) == ZdlTypeKind.ENUM } else found.toList()
    }

    /**
     * The fields of [type] and of the types inside it, in one folded block (spec:flows/dossier#dos-r20). Nothing without fields. An
     * entity is written the first time only, in the [entry] of an aggregate, a command or an event; the others have a link to it.
     */
    private fun fields(context: Context, label: String, type: String, entry: String, anchors: Anchors, marks: List<String> = emptyList()): String {
        val domain = context.domain
        val own = fieldTable(context, type, anchors)
        if (own.isEmpty()) return ""
        val (elsewhere, inside) = typesInside(context, type, anchors).partition { "${context.id}#$it" in opened }
        (inside + type).filter { domain.kindOf(it) == ZdlTypeKind.ENTITY }.forEach { opened["${context.id}#$it"] = entry }
        val count = if (domain.kindOf(type) == ZdlTypeKind.ENUM) domain.enumValues(type).size else fieldsOf(domain, type).size
        return details((listOf("$label $type") + marks).joinToString(", ") + " ($count)", buildString {
            append(own)
            for (nested in inside) fieldTable(context, nested, anchors).let { if (it.isNotEmpty()) append(page.code(nested)).append("\n\n").append(it) }
            for ((where, types) in elsewhere.groupBy { opened.getValue("${context.id}#$it") }) {
                append(types.joinToString(", ") { page.code(it) }).append(if (types.size == 1) " is" else " are").append(" in ").append(anchors.link(where, page.code(where.substringAfterLast('.')))).append(".\n\n")
            }
        })
    }

    /** A folded block with [body], which ends with an empty line. The summary is one line of plain text, as the preview needs (MP-R21). */
    private fun details(summary: String, body: String): String =
        "<details>\n<summary>${Markdown.inline(summary).replace(Regex("[<>&]"), "")}</summary>\n\n$body</details>\n\n"

    private fun fieldTable(context: Context, type: String, anchors: Anchors): String {
        val domain = context.domain
        if (domain.kindOf(type) != ZdlTypeKind.ENUM) {
            val rows = fieldsOf(domain, type).map { f ->
                val link = if (f.isArray) null else aggregateLink(context, f.type, anchors)
                listOf(page.code(f.name), link ?: typeName(f.type, f.isArray), if (f.required) "yes" else "", oneLine(f.javadoc))
            }
            return table(listOf("Field", "Type", "Required", "Description"), rows)
        }
        val values = domain.enumValues(type)
        val described = values.any { !it.javadoc.isNullOrBlank() }
        return table(listOf("Value") + if (described) listOf("Description") else emptyList(), values.map { v -> listOf(page.code(v.name)) + if (described) listOf(oneLine(v.javadoc)) else emptyList() })
    }

    /** `OrderItem[]` as code: the brackets are the generator's, so they cannot be markup of the user. */
    private fun typeName(type: String, array: Boolean): String =
        if (array && type.matches(Regex("[A-Za-z0-9_.]+"))) Markdown.code("$type[]") else page.code(type) + if (array) "\\[\\]" else ""

    /** The states of the aggregates apart from the design, for the ones who do not read the blueprints (spec:flows/dossier#dos-r29). */
    private fun lifecycles(part: DossierNode, anchors: Anchors): String = anchors.heading(2, "Lifecycles") + part.children.joinToString("") { node ->
        val id = Ids.lifecycleAggregate(node.id)
        val context = model.contextOf(id)!!
        val aggregate = context.aggregates.first { context.aggregateId(it) == id }
        buildString {
            append(anchors.heading(3, page.code(aggregate.name), node.id))
            aggregate.javadoc?.let { append(page.javadoc(it)).append("\n\n") }
            append(if (model.contexts.size > 1) "In ${contextLink(context, anchors)}. " else "").append("Source: ").append(source(context, id)).append(".\n\n")
            append(diagram(id + Ids.STATES) { context.lifecycles[aggregate.name]?.mermaid })
        }
    }

    // ---- ADRs and glossary -------------------------------------------------------------------

    private fun adrs(part: DossierNode, anchors: Anchors): String =
        anchors.heading(2, "Architecture decisions") + part.children.joinToString("") { "- ${page.heading(it.title)}: ${source(it.id)}\n" } + "\n"

    private fun glossary(part: DossierNode, anchors: Anchors): String {
        val rows = part.children.map { node ->
            val term = outlines.terms.getValue(node.id)
            val written = term.written
            if (written != null) {
                // The word people use, and the identifier when it is another one.
                val name = if (written.name == written.term) page.text(written.term) else listOf(page.text(written.term), page.code(written.name)).filter { it.isNotEmpty() }.joinToString(" ")
                listOf(if (written.identifier == written.term) page.code(written.identifier) else name, page.text(written.group), page.paragraph(written.definition))
            } else {
                val id = term.elements.single()
                val context = model.contextOf(id)!!
                val aggregate = context.aggregates.first { context.aggregateId(it) == id }
                listOf(anchors.link(id, page.code(aggregate.name)), page.heading(model.title(context)), oneLine(aggregate.javadoc))
            }
        }
        return anchors.heading(2, "Glossary") + table(listOf("Term", "Context", "Description"), rows)
    }

    private companion object {
        const val WHY = "Why it matters"
        const val TITLE = "Dossier"

        /** The names that a line of the changes tells, of each thing. */
        const val MAX_NAMES = 8
        val CHANGED_KINDS = listOf(
            DossierNodeKind.USE_CASE to "Use cases", DossierNodeKind.EVENT_MODEL to "Event models", DossierNodeKind.FLOW to "Flows", DossierNodeKind.BLUEPRINT to "Bounded contexts", DossierNodeKind.COMMAND to "Commands", DossierNodeKind.AGGREGATE to "Aggregates",
            DossierNodeKind.ENTITY to "Entities", DossierNodeKind.EVENT to "Events", DossierNodeKind.RULE to "Rules",
        )
        val LIST_ITEM = Regex("^(?:[-*+]|\\d+[.)])[ \\t]")

        /** The key prefixes of the headings of a context and of a use case, whose ids are the paths of their files. */
        const val CONTEXT = "context:"
        const val USE_CASE = "useCase:"

        /** The one of a part of an event model. */
        const val EVENT_MODEL = "eventModel:"
    }
}
