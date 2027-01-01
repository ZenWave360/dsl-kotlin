package io.zenwave360.language.docs.dossier

import io.zenwave360.language.docs.Dossier
import io.zenwave360.language.docs.DossierDesign
import io.zenwave360.language.docs.DossierInput
import io.zenwave360.language.docs.DossierProblem
import io.zenwave360.language.docs.DossierProblemKind
import io.zenwave360.language.docs.DossierSeverity
import io.zenwave360.language.docs.internal.Anchors
import io.zenwave360.language.docs.internal.Markdown
import io.zenwave360.language.docs.internal.PageText
import io.zenwave360.language.docs.internal.asMap
import io.zenwave360.language.docs.pages.FlowContent
import io.zenwave360.language.zdl.view.CommandAdapter
import io.zenwave360.language.zdl.view.ZdlAggregate
import io.zenwave360.language.zdl.view.ZdlCommandToMermaidClassDiagramTransformer
import io.zenwave360.language.zdl.view.ZdlEventToMermaidClassDiagramTransformer
import io.zenwave360.language.zfl.semantic.ZflEndVariant

/**
 * The document of spec:flows/dossier#dos-r35: `#` the dossier, `##` a part, `###` a use case, a guarantee, a flow or a lifecycle and
 * `####` what is inside one. Anchors are keyed by the ids of the elements.
 */
internal class DossierPage(private val input: DossierInput) {
    private val model = DossierModel(input.sources, input.base, input.since, input.from, input.root)
    private val page = PageText.DOSSIER
    private val problems = mutableListOf<DossierProblem>()

    /** The elements that are drawn or told, in the order of the document. */
    private val elements: List<DesignElement> = model.elements.mapNotNull { id -> model.contextOf(id)?.design?.get(id) }

    /** The parts of the event models that the document already has: each is drawn in the first use case that shows it. */
    private val drawn = mutableSetOf<String>()

    /** The diagrams by the id of their element: both passes have the same. */
    private val diagrams = mutableMapOf<String, String>()

    fun render(): Dossier {
        // First pass collects the headings and the problems, second pass links to the headings.
        val first = Anchors()
        build(first)
        val found = problems.distinct()
        drawn.clear()
        return Dossier(build(first.resolve()), model.problems + found)
    }

    private fun build(anchors: Anchors): String = buildString {
        append(anchors.heading(1, page.heading(input.title).ifEmpty { page.heading(model.system ?: model.contexts.singleOrNull()?.document?.title) }.ifEmpty { TITLE }))
        append(versions())
        // Before the parts, so its heading is numbered in page order, as Markdown viewers number it.
        append(anchors.toc { level, _ -> level == 2 })
        append(changes(anchors))
        val parts = listOf(iteration(anchors), useCases(anchors), guarantees(anchors), flows(anchors), lifecycles(anchors), glossary(anchors), adrs(anchors))
        parts.forEach(::append)
        if (parts.all { it.isEmpty() }) append("There is nothing to show.\n")
        input.design?.let { append(annex(it, anchors)) }
    }.trimEnd() + "\n"

    /** What [render] writes; a model it cannot write is a problem, and leaves no heading behind. */
    private fun guarded(anchors: Anchors, id: String, scopes: List<String>, levels: Int, render: (Anchors) -> String): String = try {
        anchors.section(scopes, levels, render)
    } catch (e: Exception) {
        problems += DossierProblem(DossierSeverity.ERROR, DossierProblemKind.UNREADABLE, "cannot write it: ${reason(e)}", id.substringBefore('#'))
        ""
    }

    private fun versions(): String = buildString {
        val draft = input.versions.any { it.uncommitted }
        val line = listOfNotNull(if (draft) "**Draft**" else null, input.date?.let { page.text(it) })
        if (line.isNotEmpty()) append(line.joinToString(" · ")).append("\n\n")
        val headers = listOf("Source", "Tag", "Commit") + if (draft) listOf("State") else emptyList()
        val rows = input.versions.map { v ->
            listOf(page.code(v.repository), v.tag?.let(page::code), v.commit?.let(page::code)) + if (draft) listOf(if (v.uncommitted) "uncommitted changes" else "") else emptyList()
        }
        append(table(headers, rows))
    }

    /** A table and an empty line, or nothing without rows. */
    private fun table(headers: List<String>, rows: List<List<String?>>): String = Markdown.table(headers, rows).let { if (it.isEmpty()) "" else it + "\n" }

    // ---- changes -----------------------------------------------------------------------------

    /** What changed since the other version, of what the dossier has (spec:flows/dossier#dos-r40). */
    private fun changes(anchors: Anchors): String {
        val changes = model.changes ?: return ""
        val contexts = (model.contexts.map { it.id } + changes.all.filter { it.element.context != null }.map { it.element.source }).distinct()

        // Two elements of a kind that read the same are told apart by their service or aggregate, or by their file.
        val alike = changes.all.groupBy { Triple(it.element.kind, it.element.name, it.element.context) }.filterValues { it.size > 1 }
        fun line(change: Change): String {
            val element = change.element
            val others = alike[Triple(element.kind, element.name, element.context)].orEmpty().map { it.element }
            val name = if (others.isEmpty()) element.name else element.fullName
            val context = model.contextOf(element.id)
            val design = context?.design?.get(element.id)
            val shown = when {
                change.change == DossierChange.REMOVED -> page.code(name)
                design != null -> source(context, design, page.code(name))
                // The parser does not keep the place of a rule.
                element.kind == ElementKind.RULE -> source(element.source, label = page.code(name))
                else -> anchors.link(element.id, page.heading(name))
            }
            return buildString {
                append("- ").append(change.change.word()).append(": ").append(shown)
                if (contexts.size > 1 && element.context != null) append(", in ").append(page.heading(Names.contextTitle(element.context, model.system)))
                if (others.any { it.source != element.source }) append(", in ").append(page.code(element.source))
                differences(change).let { if (it.isNotEmpty()) append(" (").append(it).append(")") }
                append('\n')
            }
        }
        return buildString {
            append(anchors.heading(2, if (changes.label.isBlank()) "Changes" else "Changes since " + label(changes.label)))
            for (kind in ElementKind.entries) {
                val group = changes.all.filter { it.element.kind == kind }.sortedBy { it.change }
                if (group.isNotEmpty()) append("**").append(kind.title).append("**\n\n").append(group.joinToString("") { line(it) }).append('\n')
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

    /** The mark of an element that is new or changed. */
    private fun mark(id: String): String = model.changes?.get(id)?.let { "**${it.change.word()}**" }.orEmpty()

    /** [mark] as a paragraph under the heading of the element, whose anchor stays. */
    private fun marked(id: String): String = mark(id).let { if (it.isEmpty()) "" else it + "\n\n" }

    // ---- links -------------------------------------------------------------------------------

    /**
     * A link to a file of the sources, at a [line] or a [heading] of it (spec:flows/dossier#dos-r28). Only the ones that an editor opens
     * as a diagram have a [title], see [DIAGRAM].
     */
    private fun source(path: String, line: Int? = null, heading: String? = null, label: String? = null, title: String? = null): String {
        val at = line?.let { "#L$it" } ?: heading?.ifEmpty { null }?.let { "#$it" }.orEmpty()
        val name = page.code(model.paths.shown(path) + line?.let { ":$it" }.orEmpty())
        return "[${label ?: name}](${if ("://" in path) path else Markdown.path(path)}$at${title?.let { " \"$it\"" }.orEmpty()})"
    }

    private fun source(context: Context, element: DesignElement, label: String = page.code(element.label)): String =
        source(context.id, context.lineOf(element.id), label = label, title = "${DIAGRAM.getValue(element.kind)} ${element.name}")

    /** The names of the elements with [ids], each a link to its diagram (spec:flows/dossier#dos-r36). */
    private fun design(ids: Collection<String>, anchors: Anchors): String {
        val own = elements.filter { it.id in ids }.sortedBy { it.kind }
        val repeated = own.groupBy { it.label }.filterValues { it.size > 1 }.keys
        return own.joinToString(" · ") { element ->
            val context = model.contextOf(element.id)!!
            val link = if (anchors.has(element.id)) anchors.link(element.id, page.code(element.label)) else source(context, element)
            val notes = listOfNotNull(if (element.label in repeated) page.text(model.title(context)) else null, mark(element.id).ifEmpty { null })
            link + if (notes.isEmpty()) "" else " (${notes.joinToString(", ")})"
        }
    }

    // ---- the iteration -----------------------------------------------------------------------

    /** What the iteration is for and what it leaves out (spec:flows/dossier#dos-r30). */
    private fun iteration(anchors: Anchors): String {
        val iteration = model.iteration ?: return ""
        return buildString {
            append(anchors.heading(2, "Iteration " + page.heading(iteration.title)))
            iteration.goal?.let { append("**Goal:** ").append(page.paragraph(it)).append("\n\n") }
            if (iteration.leftOut.isNotEmpty()) append("**Left out**\n\n").append(iteration.leftOut.joinToString("") { "- ${page.paragraph(it)}\n" }).append('\n')
            append("Source: ").append(source(iteration.source.path)).append(".\n\n")
        }
    }

    /** What must be demonstrated before release, and why. How is in the contract. */
    private fun guarantees(anchors: Anchors): String {
        val contract = model.contract?.takeIf { it.guarantees.isNotEmpty() } ?: return ""
        return buildString {
            append(anchors.heading(2, "Guarantees"))
            append(if (contract.approved == null) "Not approved yet." else "Approved: ${page.text(contract.approved)}.").append(" Source: ").append(source(contract.source.path)).append(".\n\n")
            for (guarantee in contract.guarantees) {
                append(anchors.heading(3, page.heading(guarantee.title), guarantee.id))
                if (guarantee.text.isNotEmpty()) append(page.paragraph(guarantee.text)).append("\n\n")
                guarantee.field(WHY)?.let { append("- **").append(WHY).append(":** ").append(page.paragraph(it)).append('\n') }
                append("- **Source:** ").append(source(contract.source.path, heading = guarantee.slug)).append("\n\n")
            }
        }
    }

    // ---- use cases ---------------------------------------------------------------------------

    private fun useCases(anchors: Anchors): String = if (model.useCases.isEmpty()) "" else buildString {
        append(anchors.heading(2, "Use cases"))
        for (useCase in model.useCases) {
            val id = useCase.source.path
            append(anchors.heading(3, page.heading(useCase.title), id)).append(marked(id))
            useCase.actor?.let { append("- **Actor:** ").append(page.paragraph(it)).append('\n') }
            useCase.goal?.let { append("- **Goal:** ").append(page.paragraph(it)).append('\n') }
            val taken = model.iteration?.useCases?.firstOrNull { it.path == id }?.outcomes.orEmpty()
            if (useCase.outcomes.isNotEmpty()) append("- **Outcomes:**\n").append(useCase.outcomes.mapIndexed { i, text -> "  ${if (taken.isEmpty()) "-" else "${i + 1}."} ${page.paragraph(text)}\n" }.joinToString(""))
            if (taken.isNotEmpty()) append("- **In this iteration:** ").append(if (taken.size == 1) "outcome " else "outcomes ").append(taken.joinToString(", ")).append('\n')
            val parts = useCase.links.flatMap { link -> model.eventModelParts(link).map { it to title(link, it) } }.distinctBy { it.first.id }
            val (elsewhere, here) = parts.partition { it.first.id in drawn }
            val models = useCase.links.flatMap(model::flows).distinctBy { it.id }.map { anchors.link(it.id, page.heading(it.title)) } + elsewhere.map { (part, title) -> anchors.link(part.id, title) }
            if (models.isNotEmpty()) append("- **Model:** ").append(models.joinToString(", ")).append('\n')
            design(model.reach.getValue(id), anchors).let { if (it.isNotEmpty()) append("- **Design:** ").append(it).append('\n') }
            append("- **Source:** ").append(source(id)).append("\n\n")
            for ((part, title) in here) append(eventModel(part, title, anchors))
        }
    }

    /** The diagrams of an event model as their author wrote them (spec:flows/dossier#dos-r26). */
    private fun eventModel(part: EventModelPart, title: String, anchors: Anchors): String {
        drawn += part.id
        return anchors.heading(4, title, part.id) + marked(part.id) + "Source: ${source(part.id.substringBefore('#'), heading = part.slug)}.\n\n" + part.diagrams.joinToString("") { Markdown.fence(it.language, it.text) + "\n" }
    }

    /** How a use case calls a part of an event model: as its [link], unless the link has several. */
    private fun title(link: ModelLink, part: EventModelPart): String =
        page.heading(if (model.eventModelParts(link).size == 1) link.label else part.title).ifEmpty { page.heading(part.title ?: model.fileName(link.path)) }

    // ---- flows -------------------------------------------------------------------------------

    private fun flows(anchors: Anchors): String {
        val flows = model.elements.mapNotNull { id -> model.flows.firstOrNull { it.id == id } }
        return if (flows.isEmpty()) "" else anchors.heading(2, "Flows") + flows.joinToString("") { flow(it, anchors) }
    }

    private fun flow(flow: Flow, anchors: Anchors): String = buildString {
        val line = flow.flow?.sourceRef?.line
        append(anchors.heading(3, page.heading(flow.title), flow.id)).append(marked(flow.id))
        append(FlowContent.description(flow.flow, flow.flow?.name.orEmpty(), page))
        // Its sequence diagrams are not in the document: an editor opens them from this link (spec:flows/dossier#dos-r35).
        flow.flow?.let { append("**Design:** ").append(source(flow.source.path, line, label = page.code(it.name), title = "${DIAGRAM.getValue(ElementKind.FLOW)} ${it.name}")).append("\n\n") }
        append("Source: ").append(source(flow.source.path, line)).append(".\n\n")
        val story = flow.story ?: return@buildString
        append(guarded(anchors, flow.id, listOf(""), 0) { steps(flow, story, it) + ends(flow, story, it) })
    }

    /** The commands of the happy path in order, each with who or what runs it and what the ZFL says about it (spec:flows/dossier#dos-r9). */
    private fun steps(flow: Flow, story: FlowStory, anchors: Anchors): String {
        if (story.steps.isEmpty()) return ""
        return buildString {
            append(anchors.heading(4, "Happy path"))
            story.steps.forEachIndexed { i, step ->
                val command = step.command
                val start = story.start.takeIf { i == 0 }
                append(i + 1).append(". ").append(actor(command.actor ?: start?.actor)).append(run(flow, command))
                if (step.waits.isNotEmpty()) append(", which also waits for ").append(step.waits.joinToString(" and ") { events -> events.joinToString(" or ") { page.code(it) } })
                append('.').append(sentences(start?.description, command.description)).append('\n')
            }
            if (story.ends.isNotEmpty()) append("\nEnds with ").append(story.ends.joinToString(" and ") { page.code(it) }).append(".\n")
            for ((start, commands) in story.otherStarts.filter { it.second.isNotEmpty() }) {
                append("\nIt can also start with ").append(actor(start.actor)).append(commands.joinToString(" and ") { run(flow, it) }).append('.')
                append(sentences(start.description, commands.first().description)).append('\n')
            }
            append('\n')
        }
    }

    private fun actor(name: String?): String = if (name == null) "" else "**${page.text(name)}**: "

    private fun sentences(vararg javadocs: String?): String = javadocs.filter { !it.isNullOrBlank() }.joinToString("") { " " + oneLine(it) }

    /** A Javadoc on one line, for a cell or an item of a list. */
    private fun oneLine(javadoc: String?): String = page.paragraph(Markdown.javadoc(javadoc))

    /** A command of a flow, with its system when another one has the same name. */
    private fun code(flow: Flow, command: FlowCommand): String =
        page.code(command.command?.let { command.context!!.name(it) } ?: command.name) + if (flow.ambiguous(command)) " (${page.text(command.system.orEmpty())})" else ""

    /** A command with its timer: `, 10 minutes after X`. */
    private fun run(flow: Flow, command: StoryCommand): String {
        val timer = command.timer ?: return code(flow, flow.command(command))
        val time = when {
            timer.after != null -> listOfNotNull(timer.duration?.let(page::text), "after", page.code(timer.after)).joinToString(" ")
            timer.at != null -> "at " + page.code(timer.at)
            else -> page.text(timer.text.orEmpty())
        }
        return code(flow, flow.command(command)) + ", " + time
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
            append(anchors.heading(4, "Ends"))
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

    // ---- lifecycles, glossary and ADRs -------------------------------------------------------

    /** The aggregates of the dossier, in its order. */
    private val aggregates: List<Triple<Context, ZdlAggregate, DesignElement>> = elements.filter { it.kind == ElementKind.AGGREGATE }.map { element ->
        val context = model.contextOf(element.id)!!
        Triple(context, context.aggregates.first { it.name == element.name }, element)
    }

    private fun lifecycles(anchors: Anchors): String {
        val all = aggregates.filter { (context, aggregate) -> aggregate.name in context.lifecycles }
        return if (all.isEmpty()) "" else anchors.heading(2, "Lifecycles") + all.joinToString("") { (context, aggregate, element) ->
            anchors.heading(3, page.code(aggregate.name), LIFECYCLE + element.id) + about(context, element, aggregate.javadoc) + Markdown.mermaid(context.lifecycles.getValue(aggregate.name).mermaid) + "\n"
        }
    }

    /** What an element is and where it is, under its heading. */
    private fun about(context: Context, element: DesignElement, javadoc: String?): String =
        javadoc?.let { page.javadoc(it) + "\n\n" }.orEmpty() + (if (model.contexts.size > 1) "In ${page.heading(model.title(context))}. " else "") +
            "Source: ${source(context.id, context.lineOf(element.id))}.\n\n"

    private fun glossary(anchors: Anchors): String {
        val rows = model.terms().map { term ->
            val written = term.written
            if (written != null) {
                // The word people use, and the identifier when it is another one.
                val name = if (written.name == written.term) page.text(written.term) else listOf(page.text(written.term), page.code(written.name)).filter { it.isNotEmpty() }.joinToString(" ")
                listOf(if (written.identifier == written.term) page.code(written.identifier) else name, page.text(written.group), page.paragraph(written.definition))
            } else {
                val (context, aggregate) = aggregates.first { it.third.id in term.elements }
                listOf(page.code(aggregate.name), page.heading(model.title(context)), oneLine(aggregate.javadoc))
            }
        }
        return if (rows.isEmpty()) "" else anchors.heading(2, "Glossary") + table(listOf("Term", "Context", "Description"), rows)
    }

    private fun adrs(anchors: Anchors): String = if (model.adrs.isEmpty()) "" else
        anchors.heading(2, "Architecture decisions") + model.adrs.joinToString("") { "- ${page.heading(MarkdownSections(it.content).title ?: it.path)}: ${source(it.path)}\n" } + "\n"

    // ---- the annex ---------------------------------------------------------------------------

    /** The class diagrams of what the dossier reaches, each once, and its APIs (spec:flows/dossier#dos-r37). */
    private fun annex(design: DossierDesign, anchors: Anchors): String {
        fun entries(title: String, kind: ElementKind, anchors: Anchors, write: (Context, DesignElement, Anchors) -> String): String {
            val own = elements.filter { it.kind == kind }
            return if (own.isEmpty()) "" else anchors.heading(3, title) + own.joinToString("") { element ->
                guarded(anchors, element.id, listOf(""), 0) { a -> a.heading(4, page.code(element.label), element.id) + write(model.contextOf(element.id)!!, element, a) }
            }
        }
        fun body(anchors: Anchors) = listOf(
            if (!design.aggregates) "" else entries("Aggregates", ElementKind.AGGREGATE, anchors) { context, element, a ->
                about(context, element, context.aggregates.first { it.name == element.name }.javadoc) +
                    (if (a.has(LIFECYCLE + element.id)) a.link(LIFECYCLE + element.id, "Lifecycle") + "\n\n" else "") + diagram(element.id) { context.classDiagrams[element.name] }
            },
            if (!design.commands) "" else entries("Commands", ElementKind.COMMAND, anchors) { context, element, _ ->
                val command = context.commands.first { context.commandId(it) == element.id }
                about(context, element, command.javadoc) + diagram(element.id) {
                    ZdlCommandToMermaidClassDiagramTransformer { client(context, it)?.domain }.transform(context.domain, command.owner, command.name)?.mermaid
                }
            },
            if (!design.events) "" else entries("Events", ElementKind.EVENT, anchors) { context, element, _ ->
                about(context, element, context.events.first { it.name == element.name }.javadoc) + diagram(element.id) { ZdlEventToMermaidClassDiagramTransformer().transform(context.domain, element.name) }
            },
            if (!design.apis) "" else apis(anchors),
        ).joinToString("")
        // Without the heading when there is nothing under it.
        return if (body(Anchors()).isEmpty()) "" else anchors.heading(2, "Design") + body(anchors)
    }

    private fun diagram(id: String, make: () -> String?): String = diagrams.getOrPut(id) { make()?.let { Markdown.mermaid(it) + "\n" }.orEmpty() }

    /** What the annotations of the ZDLs say of their APIs: the HTTP operations, and the channels of the events. */
    private fun apis(anchors: Anchors): String {
        val several = model.contexts.size > 1
        fun row(cells: List<String?>, context: Context) = cells + if (several) listOf(page.heading(model.title(context))) else emptyList()
        val last = if (several) listOf("Context") else emptyList()
        val operations = elements.filter { it.kind == ElementKind.COMMAND }.flatMap { element ->
            val context = model.contextOf(element.id)!!
            context.commands.first { context.commandId(it) == element.id }.adapters.filterIsInstance<CommandAdapter.Rest>()
                .map { row(listOf(page.code(it.method), page.code(it.path), design(listOf(element.id), anchors)), context) }
        }
        val events = elements.filter { it.kind == ElementKind.EVENT }.mapNotNull { element ->
            val context = model.contextOf(element.id)!!
            val event = context.events.first { it.name == element.name }
            if (event.channel == null && event.topic == null) null else row(listOf(design(listOf(element.id), anchors), event.channel?.let(page::code), event.topic?.let(page::code)), context)
        }
        return if (operations.isEmpty() && events.isEmpty()) "" else
            anchors.heading(3, "APIs") + table(listOf("Method", "URL", "Command") + last, operations) + table(listOf("Event", "Channel", "Topic") + last, events)
    }

    /** The context of `zdl client X "./x.zdl"`, or this one without a client. Null when it is not among the sources. */
    private fun client(context: Context, zdl: String?): Context? {
        if (zdl == null) return context
        val uri = context.document.apis[zdl].asMap()["uri"] as? String ?: return null
        return model.contexts.firstOrNull { it.id == model.paths.resolve(context.id, uri) }
    }

    private companion object {
        const val WHY = "Why it matters"
        const val TITLE = "Dossier"

        /** The names that a line of the changes tells, of each thing. */
        const val MAX_NAMES = 8

        /** The key of the heading of a lifecycle, before the id of its aggregate. The one of the annex has the id. */
        const val LIFECYCLE = "lifecycle:"

        /** What the title of a link to a diagram starts with, before the name of the element (spec:flows/dossier#dos-r42). */
        val DIAGRAM = mapOf(ElementKind.FLOW to "Flow", ElementKind.COMMAND to "Command", ElementKind.AGGREGATE to "Aggregate", ElementKind.ENTITY to "Entity", ElementKind.EVENT to "Event")
    }
}
