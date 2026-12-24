package io.zenwave360.language.docs.dossier

import io.zenwave360.language.docs.Dossier
import io.zenwave360.language.docs.DossierInput
import io.zenwave360.language.docs.DossierNode
import io.zenwave360.language.docs.DossierNodeKind
import io.zenwave360.language.docs.DossierPreset
import io.zenwave360.language.docs.internal.Anchors
import io.zenwave360.language.docs.internal.Markdown
import io.zenwave360.language.docs.internal.PageText
import io.zenwave360.language.docs.internal.ruleKey
import io.zenwave360.language.docs.internal.asMap
import io.zenwave360.language.docs.internal.asList
import io.zenwave360.language.docs.internal.string
import io.zenwave360.language.docs.pages.FlowContent
import io.zenwave360.language.zdl.view.CommandAdapter
import io.zenwave360.language.zdl.view.ZdlAggregate
import io.zenwave360.language.zdl.view.ZdlAggregateToMermaidClassDiagramTransformer
import io.zenwave360.language.zdl.view.ZdlCommand
import io.zenwave360.language.zdl.view.ZdlDomain
import io.zenwave360.language.zdl.view.ZdlEventToMermaidClassDiagramTransformer
import io.zenwave360.language.zdl.view.ZdlLifecycleToMermaidStateDiagramTransformer
import io.zenwave360.language.zdl.view.ZdlType
import io.zenwave360.language.zdl.view.ZdlTypeKind
import io.zenwave360.language.zfl.semantic.ZflEndVariant

/**
 * The document of what an outline has checked: `#` the dossier, `##` a part or a flow, `###` a use case, a block or a context,
 * `####` a group and `#####` an element. Anchors are keyed by the ids of the outline.
 */
internal class DossierPage(private val input: DossierInput) {
    private val outlines = DossierOutlines(input)
    private val model = outlines.model
    private val parts = shown(outlines.outline.parts)
    private val architects = input.selection.preset == DossierPreset.ARCHITECTS
    private val page = PageText.DOSSIER
    private val problems = mutableListOf<String>()

    fun render(): Dossier {
        // First pass collects the headings and the problems, second pass links to the headings.
        val first = Anchors()
        build(first)
        val found = problems.toList()
        return Dossier(build(first.resolve()), outlines.outline.problems + found)
    }

    /** What is checked under checked elements, without the groups that lose all their elements. */
    private fun shown(nodes: List<DossierNode>): List<DossierNode> = nodes.filter { it.checked }.map { it.copy(children = shown(it.children)) }
        .filter { it.children.isNotEmpty() || it.kind != DossierNodeKind.PART && it.kind != DossierNodeKind.GROUP }

    private fun build(anchors: Anchors): String {
        problems.clear()
        return buildString {
            append(anchors.heading(1, page.heading(input.selection.title).ifEmpty { TITLE }))
            append(versions())
            // Before the parts, so its heading is numbered in page order, as Markdown viewers number it.
            append(anchors.toc { level, key -> level == 2 || key != null && key.startsWith(LISTED) })
            for (part in parts) {
                append(
                    when (part.id) {
                        Ids.USE_CASES -> useCases(part, anchors)
                        Ids.FLOWS -> part.children.joinToString("") { flow(it, anchors) }
                        Ids.BLUEPRINTS -> blueprints(part, anchors)
                        Ids.ADRS -> adrs(part, anchors)
                        else -> glossary(part, anchors)
                    },
                )
            }
            if (parts.isEmpty()) append("Nothing is selected.\n")
        }.trimEnd() + "\n"
    }

    private fun versions(): String = buildString {
        val draft = input.versions.any { it.uncommitted }
        append(listOfNotNull(if (draft) "**Draft**" else null, input.selection.preset.title, input.date?.let { page.text(it) }).joinToString(" · ")).append("\n\n")
        val rows = input.versions.map { v ->
            listOf(page.code(v.repository), v.tag?.let(page::code), v.commit?.let(page::code), if (v.uncommitted) "uncommitted changes" else "")
        }
        val table = Markdown.table(listOf("Source", "Tag", "Commit", "State"), rows)
        if (table.isNotEmpty()) append(table).append('\n')
    }

    // ---- use cases ---------------------------------------------------------------------------

    private fun useCases(part: DossierNode, anchors: Anchors): String = buildString {
        append(anchors.heading(2, "Use cases"))
        for (node in part.children) {
            val useCase = model.useCases.first { it.id == node.id }
            append(anchors.heading(3, page.heading(useCase.title), LISTED + node.id))
            useCase.actor?.let { append("- **Actor:** ").append(page.paragraph(it)).append('\n') }
            useCase.goal?.let { append("- **Goal:** ").append(page.paragraph(it)).append('\n') }
            if (useCase.ends.isNotEmpty()) append("- **Ends:**\n").append(useCase.ends.joinToString("") { "  - ${page.paragraph(it)}\n" })
            if (useCase.links.isNotEmpty()) append("- **Model:** ").append(useCase.links.joinToString(", ") { modelLink(it, anchors) }).append('\n')
            append('\n')
        }
    }

    /** To the element when it is in the document, else its name and its context. */
    private fun modelLink(link: ModelLink, anchors: Anchors): String {
        val label = page.heading(link.label)
        val target = model.target(link) ?: return label
        val key = if (anchors.has(target)) target else LISTED + target
        val linked = anchors.link(key, label)
        val context = model.contextOf(target)?.takeIf { it.id != target } ?: return linked
        return "$linked, in ${contextLink(context, anchors)}"
    }

    private fun contextLink(context: Context, anchors: Anchors) = anchors.link(LISTED + context.id, page.heading(context.title))

    /** `Used by [Place an order]`, of the use cases in the document. */
    private fun usedBy(node: DossierNode, anchors: Anchors): String {
        val names = node.usedBy.filter { anchors.has(LISTED + it) }.map { id -> anchors.link(LISTED + id, page.heading(model.useCases.first { it.id == id }.title)) }
        return if (names.isEmpty()) "" else "Used by ${names.joinToString(", ")}.\n\n"
    }

    private fun source(path: String): String {
        val href = input.hrefs[path]?.takeIf(Markdown::absoluteLink)?.replace("(", "%28")?.replace(")", "%29")
        return if (href == null) page.code(path) else "[${Markdown.safeLiteral(path)}]($href)"
    }

    // ---- flows -------------------------------------------------------------------------------

    private fun flow(node: DossierNode, anchors: Anchors): String {
        val flow = model.flows.first { it.id == node.id }
        val content = flow.document.rendered
        return buildString {
            append(anchors.heading(2, page.heading(Names.flowTitle(flow.name)), flow.id))
            append(FlowContent.description(flow.flow, flow.name, page))
            append(usedBy(node, anchors))
            if (architects) append("Source: ").append(source(flow.id)).append("\n\n")
            if (content == null) return@buildString
            append(anchors.section(listOf(flow.id + "/", ""), 1) { section ->
                val blocks = FlowContent(content, section, page = page)
                node.children.joinToString("") { block ->
                    when (block.id.substringAfterLast('#')) {
                        "steps" -> steps(flow, section)
                        "happyPath" -> blocks.happyPath()
                        "flowchart" -> blocks.flowchart()
                        "alternativePaths" -> alternativePaths(flow, section)
                        "ends" -> ends(flow, section)
                        "systems" -> systems(flow, section)
                        "rules" -> flowRules(flow, section)
                        else -> blocks.alternativePaths()
                    }
                }
            })
        }
    }

    /** The commands of the happy path in order, each with what the ZFL says about it (spec:flows/dossier#dos-r9). */
    private fun steps(flow: Flow, anchors: Anchors): String {
        if (flow.happy.isEmpty()) return ""
        val content = flow.document.rendered!!
        val happy = content.view.sequences.first { it.happy }
        val start = flow.flow!!.starts.firstOrNull { it.name == happy.startLabel }
        return buildString {
            append(anchors.heading(2, "Happy path, step by step"))
            flow.happy.forEachIndexed { i, name ->
                val command = flow.occurrence(name)
                val occurrences = command?.occurrences.orEmpty()
                val text = occurrences.firstNotNullOfOrNull { it.description?.takeIf(String::isNotBlank) } ?: start?.description?.takeIf { i == 0 }
                append(i + 1).append(". ")
                if (i == 0) start?.actor?.let { append("**").append(page.text(it)).append("**: ") }
                append(code(flow, name, anchors)).append('.')
                text?.let { append(' ').append(page.paragraph(Markdown.javadoc(it))) }
                append('\n')
            }
            append("\nEnds with ").append(page.code(happy.endOutcome)).append(".\n\n")
        }
    }

    /** A command of a flow, linked to its entry when the document has it. */
    private fun code(flow: Flow, name: String, anchors: Anchors): String {
        val command = flow.commands.firstOrNull { it.name == name.substringAfterLast('.') }
        val label = page.code(name.substringAfterLast('.'))
        return if (command?.command == null) label else anchors.link(command.context!!.commandId(command.command), label)
    }

    private fun alternativePaths(flow: Flow, anchors: Anchors): String {
        val rows = io.zenwave360.language.eventflow.view.zflFlowVariants(flow.flow!!).map { it.variant }
            .filter { v -> flow.document.rendered!!.view.sequences.none { it.happy && it.title == v.title } }
            .map { v -> listOf(v.steps.joinToString(" → ") { page.code(it) }, page.code(v.outcome)) }
        if (rows.isEmpty()) return ""
        return anchors.heading(2, "Alternative paths") + "Every other way through the flow, by the choices it takes.\n\n" + Markdown.table(listOf("Path", "End"), rows) + "\n"
    }

    private fun ends(flow: Flow, anchors: Anchors): String {
        val end = flow.flow!!.end
        if (end.endOutcomes.isEmpty()) return ""
        val states = end.outcomes.associate { it.name to it.variants.map(::state).filter(String::isNotEmpty).distinct().joinToString("<br>") }
        val withStates = states.values.any { it.isNotEmpty() }
        val rows = end.endOutcomes.map { (name, events) ->
            listOf(page.code(name), events.joinToString(", ") { page.code(it) }) + if (withStates) listOf(states[name]) else emptyList()
        }
        return buildString {
            append(anchors.heading(2, "Ends"))
            append(Markdown.table(listOf("End", "Event") + if (withStates) listOf("State") else emptyList(), rows)).append('\n')
            end.description?.takeIf { it.isNotBlank() }?.let { append(page.javadoc(it).trim()).append("\n\n") }
        }
    }

    private fun state(variant: ZflEndVariant): String =
        variant.expectedStates.entries.joinToString(", ") { (member, states) -> page.text(member) + ": " + states.joinToString(" or ") { page.text(it) } }

    private fun systems(flow: Flow, anchors: Anchors): String {
        if (flow.systems.isEmpty()) return ""
        // The systems in the order of the story, as the blueprints.
        val names = (flow.commands.mapNotNull { it.system } + flow.systems.keys).distinct()
        val rows = names.map { name ->
            val commands = flow.commands.filter { it.system == name }.joinToString(", ") { code(flow, it.name, anchors) }
            listOf(page.code(name), commands, flow.systems[name]?.let { contextLink(it, anchors) })
        }
        return anchors.heading(2, "Systems") + Markdown.table(listOf("System", "Commands in this flow", "Blueprint"), rows) + "\n"
    }

    private fun flowRules(flow: Flow, anchors: Anchors): String {
        val rules = flow.flow!!.rules
        return if (rules.isEmpty()) "" else anchors.heading(2, "Rules") + ruleList(rules.map { Rule(it.name, it.value, "invariant" in it.options) })
    }

    // ---- blueprints --------------------------------------------------------------------------

    private class Rule(val name: String, val text: String, val invariant: Boolean)

    /** The rules a command applies, then the ones that always hold (`@invariant`). */
    private fun ruleList(rules: List<Rule>): String {
        fun list(items: List<Rule>) = items.joinToString("") { "- ${page.code(it.name)}: ${page.paragraph(it.text)}\n" } + "\n"
        val (always, others) = rules.partition { it.invariant }
        return (if (others.isEmpty()) "" else list(others)) + if (always.isEmpty()) "" else "Always true:\n\n" + list(always)
    }

    private fun blueprints(part: DossierNode, anchors: Anchors): String = buildString {
        append(anchors.heading(2, "Blueprints"))
        for (node in part.children) {
            try {
                // A failure leaves no heading of the context behind.
                append(anchors.section(listOf(""), 0) { blueprint(node, model.contexts.first { it.id == node.id }, it) })
            } catch (e: Exception) {
                problems += "${node.id}: cannot write its blueprint: ${e.message?.lineSequence()?.firstOrNull() ?: e::class.simpleName}"
            }
        }
    }

    private fun blueprint(node: DossierNode, context: Context, anchors: Anchors): String = buildString {
        val shown = node.children.flatMap { it.children }.map { it.id }.toSet()
        append(anchors.heading(3, page.heading(context.title), LISTED + context.id))
        context.document.model.string("javadoc")?.let { append(page.javadoc(it)).append("\n\n") }
        append(usedBy(node, anchors))
        if (architects) {
            append("Source: ").append(source(context.id)).append("\n\n")
            val out = context.commands.filter { context.commandId(it) !in shown }.map { it.name } +
                context.aggregates.filter { context.aggregateId(it) !in shown }.map { it.name } +
                context.events.filter { context.eventId(it.name) !in shown }.map { it.name }
            val rules = context.rules.count { context.ruleId(it) !in shown }
            val rest = out.map { page.code(it) } + if (rules > 0) listOf(if (rules == 1) "1 rule" else "$rules rules") else emptyList()
            if (rest.isNotEmpty()) append("Left out: ").append(rest.joinToString(", ")).append(".\n\n")
        }
        for (group in node.children) {
            val ids = group.children.map { it.id }
            when (group.id.substringAfterLast('#')) {
                "apis" -> append(apis(context, shown, anchors))
                "aggregates" -> {
                    append(anchors.heading(4, "Aggregates"))
                    val byId = context.aggregates.associateBy(context::aggregateId)
                    ids.forEach { append(aggregate(context, byId.getValue(it), it, anchors)) }
                }
                "commands" -> {
                    append(anchors.heading(4, "Commands"))
                    val byId = context.commands.associateBy(context::commandId)
                    ids.forEach { append(command(context, byId.getValue(it), it, anchors)) }
                }
                "events" -> {
                    append(anchors.heading(4, "Events"))
                    val byId = context.events.associateBy { context.eventId(it.name) }
                    ids.forEach { append(event(context, byId.getValue(it), it, shown, anchors)) }
                }
                "rules" -> {
                    append(anchors.heading(4, "Rules"))
                    val byId = context.rules.associateBy(context::ruleId)
                    append(ruleList(ids.map { id -> byId.getValue(id).let { Rule(it.name, it.value, "invariant" in it.options) } }))
                }
            }
        }
    }

    private fun apis(context: Context, shown: Set<String>, anchors: Anchors): String {
        val rows = context.commands.filter { context.commandId(it) in shown }.flatMap { c ->
            c.adapters.filterIsInstance<CommandAdapter.Rest>().map { listOf(page.code("${it.method} ${it.path}"), anchors.link(context.commandId(c), page.code(c.name))) }
        }
        return if (rows.isEmpty()) "" else anchors.heading(4, "APIs") + Markdown.table(listOf("Operation", "Command"), rows) + "\n"
    }

    private fun aggregate(context: Context, aggregate: ZdlAggregate, id: String, anchors: Anchors): String = buildString {
        val domain = context.domain
        append(anchors.heading(5, page.heading(aggregate.name), id))
        aggregate.javadoc?.let { append(page.javadoc(it)).append("\n\n") }
        val diagram = ZdlLifecycleToMermaidStateDiagramTransformer().transform(domain, aggregate)?.mermaid
            ?: ZdlAggregateToMermaidClassDiagramTransformer().transform(domain).aggregates.firstOrNull { it.aggregate == aggregate.name }?.mermaid
        diagram?.let { append(Markdown.mermaid(it)).append('\n') }
        append(fields(domain, "Fields of", aggregate.root, domain.reachableFrom(aggregate.root).let { it.entities + it.enums }))
    }

    /** What triggers a command, what it calls and emits, and its input and output folded (spec:flows/dossier#dos-r21). */
    private fun command(context: Context, command: ZdlCommand, id: String, anchors: Anchors): String = buildString {
        append(anchors.heading(5, page.heading(command.name), id))
        command.javadoc?.let { append(page.javadoc(it)).append("\n\n") }
        fun line(label: String, values: List<String>) { if (values.isNotEmpty()) append("- ").append(label).append(": ").append(values.joinToString(", ")).append('\n') }
        val before = length
        line("Triggered by", command.adapters.map { adapter ->
            when (adapter) {
                is CommandAdapter.Rest -> page.code("${adapter.method} ${adapter.path}")
                is CommandAdapter.Listener -> eventLink(context, adapter.zdl, adapter.event, anchors)
                is CommandAdapter.AsyncApi -> channelLink(adapter.channel, anchors)
            }
        })
        line("Calls", calls(context, command).map { (zdl, name) ->
            val target = client(context, zdl)
            val called = target?.commands?.singleOrNull { "${it.owner}.${it.name}" == name || it.name == name }
            if (called == null) page.code(name) else anchors.link(target.commandId(called), page.code(name))
        })
        line("Emits", command.events.map { group -> group.joinToString(" or ") { anchors.link(context.eventId(it), page.code(it)) } })
        val returned = command.returnType?.let { type -> context.aggregates.firstOrNull { it.root == type }?.takeIf { anchors.has(context.aggregateId(it)) } }
        returned?.let { line("Returns", listOf(anchors.link(context.aggregateId(it), page.code(it.name)) + if (command.returnIsArray) " (list)" else "")) }
        if (length > before) append('\n')
        command.parameter?.let { append(fields(context.domain, "Input", it, context.domain.nestedTypesOf(it))) }
        // The aggregate has its own table of fields.
        command.returnType?.takeIf { returned == null }?.let { append(fields(context.domain, "Output", it, context.domain.nestedTypesOf(it))) }
    }

    /** Where an event goes, its diagram and its fields folded (spec:flows/dossier#dos-r21). */
    private fun event(context: Context, event: ZdlType, id: String, shown: Set<String>, anchors: Anchors): String = buildString {
        append(anchors.heading(5, page.heading(event.name), id))
        event.javadoc?.let { append(page.javadoc(it)).append("\n\n") }
        val before = length
        val emitters = context.commands.filter { event.name in it.eventNames && context.commandId(it) in shown }
        if (emitters.isNotEmpty()) append("- Emitted by: ").append(emitters.joinToString(", ") { anchors.link(context.commandId(it), page.code(it.name)) }).append('\n')
        event.channel?.let { append("- Channel: ").append(page.code(it)).append('\n') }
        event.topic?.let { append("- Topic: ").append(page.code(it)).append('\n') }
        model.messageKey(event)?.let { append("- Key: ").append(page.code(it)).append('\n') }
        if (length > before) append('\n')
        ZdlEventToMermaidClassDiagramTransformer().transform(context.domain, event.name)?.let { append(Markdown.mermaid(it)).append('\n') }
        append(fields(context.domain, "Fields of", event.name, context.domain.nestedTypesOf(event.name)))
    }

    /** The other context of `zdl client X "./x.zdl"`, or this one without a client. */
    private fun client(context: Context, zdl: String?): Context? {
        if (zdl == null) return context
        val uri = context.document.apis[zdl].asMap()["uri"] as? String ?: return null
        return model.contexts.firstOrNull { it.id == resolvePath(context.id, uri) }
    }

    private fun eventLink(context: Context, zdl: String?, event: String, anchors: Anchors): String {
        val owner = client(context, zdl)
        return "event " + if (owner == null) page.code(event) else anchors.link(owner.eventId(event), page.code(event))
    }

    /** An AsyncAPI channel, with the event that some context publishes there. */
    private fun channelLink(channel: String, anchors: Anchors): String {
        val owner = model.contexts.firstNotNullOfOrNull { c -> c.events.firstOrNull { it.channel == channel }?.let { c to it } }
        return "channel ${page.code(channel)}" + owner?.let { (c, e) -> " (" + anchors.link(c.eventId(e.name), page.code(e.name)) + ")" }.orEmpty()
    }

    /** The `@calls(zdl: X, command: Service.method)` of a command. */
    private fun calls(context: Context, command: ZdlCommand): List<Pair<String?, String>> =
        context.document.model["services"].asMap()[command.owner].asMap()["methods"].asMap()[command.name].asMap()["optionsList"].asList()
            .map { it.asMap() }.filter { it["name"] == "calls" }.mapNotNull { option -> option["value"].asMap().let { args -> args.string("command")?.let { args.string("zdl") to it } } }

    /** The fields of [type] and of the types [inside] it, in one folded block (spec:flows/dossier#dos-r20). */
    private fun fields(domain: ZdlDomain, label: String, type: String, inside: List<String>): String {
        val own = domain.fieldsOf(type)
        if (own.isEmpty()) return ""
        return buildString {
            append("<details>\n<summary>").append(summary("$label $type (${own.size})")).append("</summary>\n\n")
            append(table(domain, type)).append('\n')
            for (nested in inside) {
                val rows = table(domain, nested)
                if (rows.isEmpty()) continue
                append(page.code(nested)).append("\n\n").append(rows).append('\n')
            }
            append("</details>\n\n")
        }
    }

    private fun table(domain: ZdlDomain, type: String): String =
        if (domain.kindOf(type) == ZdlTypeKind.ENUM) {
            Markdown.table(listOf("Value", "Description"), domain.enumValues(type).map { listOf(page.code(it.name), page.paragraph(Markdown.javadoc(it.javadoc))) })
        } else {
            Markdown.table(listOf("Field", "Type", "Required", "Description"), domain.fieldsOf(type).map { f ->
                listOf(page.code(f.name), page.text(f.type) + if (f.isArray) "\\[\\]" else "", if (f.required) "yes" else "", page.paragraph(Markdown.javadoc(f.javadoc)))
            })
        }

    /** One line without markup, as the preview needs (MP-R21). */
    private fun summary(text: String): String = Markdown.inline(text).replace("&", "&amp;").replace("<", "").replace(">", "")

    // ---- ADRs and glossary -------------------------------------------------------------------

    private fun adrs(part: DossierNode, anchors: Anchors): String =
        anchors.heading(2, "Architecture decisions") + part.children.joinToString("") { "- ${page.heading(it.title)}: ${source(it.id)}\n" } + "\n"

    private fun glossary(part: DossierNode, anchors: Anchors): String {
        val written = model.glossary.associateBy { (source, term) -> DossierOutlines.termId(source.path, term) }
        val rows = part.children.map { node ->
            written[node.id]?.second?.let { listOf(page.code(it.identifier), page.paragraph(it.group), page.paragraph(it.definition)) } ?: run {
                val id = node.id.removePrefix(DossierOutlines.TERM_PREFIX)
                val context = model.contextOf(id)!!
                val aggregate = context.aggregates.first { context.aggregateId(it) == id }
                listOf(anchors.link(id, page.code(aggregate.name)), page.heading(context.title), page.paragraph(Markdown.javadoc(aggregate.javadoc)))
            }
        }
        return anchors.heading(2, "Glossary") + Markdown.table(listOf("Term", "Context", "Description"), rows) + "\n"
    }

    private companion object {
        const val TITLE = "Dossier"

        /** The key prefix of the `###` headings that the contents list: the use cases and the contexts. */
        const val LISTED = "listed:"
    }
}
