package io.zenwave360.language.docs.pages

import io.zenwave360.language.docs.internal.Anchors
import io.zenwave360.language.docs.internal.Markdown
import io.zenwave360.language.docs.internal.PageText
import io.zenwave360.language.docs.internal.resolveRuleRef
import io.zenwave360.language.docs.internal.ruleAnchor
import io.zenwave360.language.docs.internal.ruleKey
import io.zenwave360.language.zdl.architecture.ZdlArchitecture
import io.zenwave360.language.zdl.view.AggregateLifecycle
import io.zenwave360.language.zdl.view.CommandAdapter
import io.zenwave360.language.zdl.view.ZdlAggregateToMermaidClassDiagramTransformer
import io.zenwave360.language.zdl.view.ZdlArchitectureToMermaidTransformer
import io.zenwave360.language.zdl.view.ZdlCommand
import io.zenwave360.language.zdl.view.ZdlDomain
import io.zenwave360.language.zdl.view.ZdlEventToMermaidClassDiagramTransformer
import io.zenwave360.language.zdl.view.ZdlField
import io.zenwave360.language.zdl.view.ZdlLifecycleToMermaidStateDiagramTransformer
import io.zenwave360.language.zdl.view.ZdlServiceToEventStormingTransformer
import io.zenwave360.language.zdl.view.ZdlTypeKind

/**
 * The sections of a module page that come from its ZDL: Architecture, Services, Aggregates,
 * Domain events, Commands and (last) Glossary. Shared by `modules/<slug>.md` and `domain.md`.
 *
 * Intra-page links go through [Anchors], keyed `type:<Name>` for glossary terms and nested event
 * types and `event:<Name>` for the event headings of the glossary.
 *
 * [moduleId] is this module's id (null when the architecture has none for the file). [resolvedAdapters]
 * gives the adapters of a command with the owner module of listener and AsyncAPI events resolved (null:
 * use the unresolved ones). [modulePage] is the page of a module, relative to this page.
 *
 * [page] says how the text the user wrote (descriptions, names) is written; in a safe page it cannot add HTML, images or links.
 * [apis] is the `apis` block of the model, for [apis].
 */
internal class ModuleContent(
    private val domain: ZdlDomain,
    private val anchors: Anchors,
    private val moduleId: String? = null,
    private val resolvedAdapters: (service: String, method: String) -> List<CommandAdapter>? = { _, _ -> null },
    private val modulePage: (moduleId: String) -> String? = { null },
    private val page: PageText = PageText.GENERATED,
    private val apis: Map<String, Any?> = emptyMap(),
) {

    private fun inline(text: String?): String = page.heading(text)

    private fun text(text: String): String = page.text(text)

    private fun code(text: String): String = page.code(text)

    private fun javadoc(text: String?): String = page.javadoc(text)

    /** `## Architecture`: the module flowchart, or nothing when the module has no commands or events. */
    fun architecture(architecture: ZdlArchitecture, moduleId: String): String {
        val mermaid = ZdlArchitectureToMermaidTransformer().moduleDiagram(architecture, moduleId)
        if (mermaid.lines().count { it.isNotBlank() } <= 1) return ""
        return buildString {
            append(anchors.heading(2, "Architecture"))
            append("This module's commands and events, and the commands and events of other modules that connect to them.\n\n")
            append(Markdown.mermaid(mermaid)).append('\n')
            append(ZdlArchitectureToMermaidTransformer.MODULE_LEGEND).append("\n\n")
        }
    }

    /** `## APIs`: the APIs the model provides or uses. The generated folder has pages of its own for them. */
    @Suppress("UNCHECKED_CAST")
    fun apis(): String {
        val rows = apis.mapNotNull { (key, raw) ->
            val api = raw as? Map<String, Any?> ?: return@mapNotNull null
            val name = (api["name"] as? String) ?: key
            val type = api["type"] as? String ?: ""
            val role = api["role"] as? String ?: ""
            val location = api["uri"] as? String ?: ""
            listOf(text(name), text(type), text(role), location(location))
        }
        if (rows.isEmpty()) return ""
        return buildString {
            append(anchors.heading(2, "APIs"))
            append("The APIs this model provides or uses.\n\n")
            append(Markdown.table(listOf("API", "Kind", "Role", "Location"), rows)).append('\n')
        }
    }

    /** Only paths the preview host can follow are links, and in a dossier only absolute ones. Everything else remains escaped text. */
    private fun location(uri: String): String {
        val href = uri.takeIf { linkableLocation(it) && (page != PageText.DOSSIER || Markdown.absoluteLink(it)) }?.replace("(", "%28")?.replace(")", "%29")
        return if (href == null) Markdown.safeLiteral(uri) else "[${Markdown.safeLiteral(uri)}]($href)"
    }

    private fun linkableLocation(uri: String): Boolean =
        (uri.startsWith("http://", ignoreCase = true) || uri.startsWith("https://", ignoreCase = true) || !uri.contains(':') && !uri.startsWith('/')) &&
            uri.matches(Regex("[-A-Za-z0-9._~:!$&'*+,;=@%/?#()]+"))

    /** `## Services`: one EventStorming diagram per service. */
    fun services(): String {
        if (domain.services.isEmpty()) return ""
        val diagrams = ZdlServiceToEventStormingTransformer().transform(domain)
        return buildString {
            append(anchors.heading(2, "Services"))
            append("Each service with its commands (blue), queries (pale yellow) and the events commands emit (orange), inside the aggregate it works on.\n\n")
            for ((service, diagram) in domain.services.zip(diagrams)) {
                append(anchors.heading(3, inline(service.name)))
                service.javadoc?.let { append(javadoc(it)).append("\n\n") }
                diagram.mermaid?.let { append(Markdown.mermaid(it)).append('\n') }
                if (page.safe) {
                    // The generator's line puts names between backticks, which a name with a backtick would close.
                    diagram.queries.takeIf { it.isNotEmpty() }?.let { append("Queries: ").append(it.joinToString(", ") { q -> code(q) }).append(".\n\n") }
                } else {
                    diagram.queriesLine?.let { append(it).append("\n\n") }
                }
            }
        }
    }

    /** `## Aggregates`: class diagrams for aggregates, inputs, outputs and unused entities and enums. */
    fun aggregates(): String {
        val classes = ZdlAggregateToMermaidClassDiagramTransformer().transform(domain)
        if (classes.aggregates.isEmpty() && classes.inputs == null && classes.outputs == null && classes.unused == null) return ""
        val lifecycles = ZdlLifecycleToMermaidStateDiagramTransformer().transform(domain).associateBy { it.aggregate }
        return buildString {
            append(anchors.heading(2, "Aggregates"))
            append("Each aggregate root with the entities and enums it owns, and how they relate.\n\n")
            for (diagram in classes.aggregates) {
                append(anchors.heading(3, inline(diagram.aggregate)))
                append(Markdown.mermaid(diagram.mermaid)).append('\n')
                lifecycles[diagram.aggregate]?.let { lifecycle ->
                    append(anchors.heading(4, "Lifecycle"))
                    append(Markdown.mermaid(lifecycle.mermaid)).append('\n')
                    append(if (page.safe) lifecycleCaption(lifecycle) else lifecycle.caption).append("\n\n")
                }
            }
            classes.inputs?.let {
                append(anchors.heading(3, "Inputs"))
                append("Inputs and the entities and enums they reach.\n\n")
                append(Markdown.mermaid(it)).append('\n')
            }
            classes.outputs?.let {
                append(anchors.heading(3, "Outputs"))
                append("Outputs and the entities and enums they reach.\n\n")
                append(Markdown.mermaid(it)).append('\n')
            }
            classes.unused?.let {
                append(anchors.heading(3, "Unused entities and enums"))
                append("Entities and enums that no aggregate, input, output, event or service method reaches.\n\n")
                append(Markdown.mermaid(it)).append('\n')
            }
        }
    }

    /** `## Domain events`: a class diagram per service with the events its commands emit, then the events no command emits. */
    fun domainEvents(): String {
        val diagram = ZdlEventToMermaidClassDiagramTransformer().transform(domain) ?: return ""
        return buildString {
            append(anchors.heading(2, "Domain events"))
            append("The events this module declares, with their fields. Fields copied with `@copy` are included; field descriptions are in the glossary.\n\n")
            append(Markdown.mermaid(diagram)).append('\n')
        }
    }

    /**
     * `## Rules`: one `### <rule>` per business rule with its aggregate, its text and the commands that apply it
     * (`@rules(...)`); the Commands table links back to these headings.
     */
    fun rules(): String {
        if (domain.rules.isEmpty()) return ""
        val ruleList = domain.rules.map { it.aggregate to it.name }
        return buildString {
            append(anchors.heading(2, "Rules"))
            append("The business rules of the module, and the commands that apply them.\n\n")
            for (rule in domain.rules) {
                append(anchors.heading(3, inline(rule.name), ruleAnchor(rule.aggregate, rule.name)))
                if (rule.options.isNotEmpty()) append(page.tags(rule.options)).append("\n\n")
                rule.javadoc?.takeIf { it.isNotBlank() }?.let { append(page.paragraph(it)).append("\n\n") }
                rule.aggregate?.let { append("Aggregate: ").append(text(it)).append("\n\n") }
                if (rule.value.isNotBlank()) append(page.paragraph(rule.value)).append("\n\n")
                val appliedBy = domain.services.flatMap { s ->
                    s.methods.filter { m -> m.rules.any { resolveRuleRef(it, ruleList) == ruleKey(rule.aggregate, rule.name) } }.map { "${s.name}.${it.name}" }
                }
                if (appliedBy.isNotEmpty()) append("Applied by: ").append(appliedBy.joinToString(", ") { code(it) }).append("\n\n")
            }
        }
    }

    /**
     * `## Commands`: the methods of the services; input, return type and events link to their headings, and
     * `Triggered by` lists the REST endpoints, listeners and AsyncAPI channels. One `### <Service>` table per
     * service when there are several.
     */
    fun commands(): String {
        val services = domain.services.filter { it.methods.isNotEmpty() }
        if (services.isEmpty()) return ""
        val ruleList = domain.rules.map { it.aggregate to it.name }
        val withRules = services.any { s -> s.methods.any { it.rules.isNotEmpty() } }
        val headers = listOf("Command", "Input", "Returns", "Events", "Triggered by") + listOfNotNull(if (withRules) "Rules" else null) + "Description"
        return buildString {
            append(anchors.heading(2, "Commands"))
            append("The methods of the module's services, the events each one emits and what triggers it.\n\n")
            for (service in services) {
                if (services.size > 1) append(anchors.heading(3, inline(service.name)))
                val rows = service.methods.map { m ->
                    listOf(
                        text(m.name), input(m), returns(m),
                        m.events.joinToString(", ") { group -> group.joinToString(" | ") { anchors.link("event:$it", text(it)) } },
                        (resolvedAdapters(service.name, m.name) ?: m.adapters).joinToString("<br>") { adapter(it) },
                    ) + listOfNotNull(if (withRules) m.rules.joinToString(", ") { resolveRuleRef(it, ruleList)?.let { key -> anchors.link("rule:$key", text(it)) } ?: text(it) } else null) + javadoc(m.javadoc)
                }
                append(Markdown.table(headers, rows)).append('\n')
            }
        }
    }

    private fun adapter(a: CommandAdapter): String = when (a) {
        is CommandAdapter.Rest -> code("${a.method} ${a.path}")
        is CommandAdapter.Listener -> "listener " + listenerEvent(a)
        is CommandAdapter.AsyncApi -> "asyncapi ${code(a.channel)}" + (a.api?.let { " (${text(it)})" } ?: "")
    }

    private fun lifecycleCaption(lifecycle: AggregateLifecycle): String =
        "Field ${code(lifecycle.field)}" + (lifecycle.initial?.let { ", initial ${code(it)}" } ?: "") + "."

    private fun listenerEvent(a: CommandAdapter.Listener): String {
        val own = if (a.module != null) a.module == moduleId else a.zdl == null
        if (own) return anchors.link("event:${a.event}", text(a.event))
        val page = a.module?.let(modulePage) ?: return text(a.event)
        return "[${text(a.event)}]($page)"
    }

    private fun input(m: ZdlCommand): String =
        listOfNotNull(if (m.hasId) "id" else null, m.parameter?.let { typeLink(it, false) }).joinToString(", ")

    private fun returns(m: ZdlCommand): String? = m.returnType?.let { typeLink(it, m.returnIsArray) }

    private fun typeLink(type: String, array: Boolean): String = anchors.link("type:$type", text(type)) + if (array) "[]" else ""

    /** `## Glossary`: aggregates with their entities, enums, inputs, outputs and domain events. No services. */
    fun glossary(): String {
        val roots = domain.aggregates.filter { domain.kindOf(it.root) == ZdlTypeKind.ENTITY }.map { it.root }.distinct()
        val reachable = roots.associateWith { domain.reachableFrom(it) }
        val placed = mutableSetOf<String>().apply { addAll(roots) }
        val entitiesOf = roots.associateWith { root -> reachable.getValue(root).entities.filter { placed.add(it) } }
        val loose = domain.typesOf(ZdlTypeKind.ENTITY).map { it.name }.filter { it !in placed }
        val enums = domain.typesOf(ZdlTypeKind.ENUM)
        val inputs = domain.typesOf(ZdlTypeKind.INPUT)
        val outputs = domain.typesOf(ZdlTypeKind.OUTPUT)
        val events = domain.events
        if (roots.isEmpty() && loose.isEmpty() && enums.isEmpty() && inputs.isEmpty() && outputs.isEmpty() && events.isEmpty()) return ""

        return buildString {
            append(anchors.heading(2, "Glossary"))
            append("Every named type of this module, by kind.\n\n")
            if (roots.isNotEmpty() || loose.isNotEmpty()) {
                append(anchors.heading(3, "Aggregates"))
                for (root in roots) {
                    append(term(root, "Aggregate root"))
                    for (entity in entitiesOf.getValue(root)) append(term(entity, "${embedded(entity)}entity of ${code(root)}".replaceFirstChar { it.uppercase() }))
                }
                for (entity in loose) append(term(entity, "${embedded(entity)}entity".replaceFirstChar { it.uppercase() }))
            }
            if (enums.isNotEmpty()) {
                append(anchors.heading(3, "Enums"))
                for (e in enums) {
                    append(anchors.heading(4, inline(e.name), "type:${e.name}"))
                    e.javadoc?.let { append(javadoc(it)).append("\n\n") }
                    val rows = domain.enumValues(e.name).map { v -> listOf(v.value?.let { "${text(v.name)} (${text(it)})" } ?: text(v.name), javadoc(v.javadoc)) }
                    append(Markdown.table(listOf("Value", "Description"), rows)).append('\n')
                }
            }
            if (inputs.isNotEmpty()) {
                append(anchors.heading(3, "Inputs"))
                for (t in inputs) append(term(t.name, null))
            }
            if (outputs.isNotEmpty()) {
                append(anchors.heading(3, "Outputs"))
                for (t in outputs) append(term(t.name, null))
            }
            if (events.isNotEmpty()) {
                append(anchors.heading(3, "Domain events"))
                for (event in events) {
                    append(anchors.heading(4, inline(event.name), "event:${event.name}"))
                    event.javadoc?.let { append(javadoc(it)).append("\n\n") }
                    val where = listOfNotNull(event.channel?.let { "Channel: ${code(it)}." }, event.topic?.let { "Topic: ${code(it)}." })
                    if (where.isNotEmpty()) append(where.joinToString(" ")).append("\n\n")
                    append(fieldTable(event.name)).append('\n')
                    for (nested in domain.nestedTypesOf(event.name)) append(term(nested, null))
                }
            }
        }
    }

    private fun embedded(type: String) = if (domain.types[type]?.embedded == true) "embedded " else ""

    /** `#### <Type>`, an optional kind line, its javadoc and its field table. */
    private fun term(type: String, kind: String?): String = buildString {
        append(anchors.heading(4, inline(type), "type:$type"))
        kind?.let { append(it).append("\n\n") }
        domain.types[type]?.javadoc?.let { append(javadoc(it)).append("\n\n") }
        append(fieldTable(type)).append('\n')
    }

    private fun fieldTable(type: String): String =
        Markdown.table(listOf("Field", "Type", "Description"), domain.fieldsOf(type).map { f -> listOf(text(f.name), fieldType(f), javadoc(f.javadoc)) })

    private fun fieldType(f: ZdlField): String = (if (f.json) "@json " else "") + typeLink(f.type, f.isArray)

    companion object {
        /** The blocks of a ZDL that come from the document alone, in the order of its preview. */
        val BLOCKS: List<Block<ModuleContent>> = listOf(
            Block("apis", "APIs") { it.apis() },
            Block("services", "Services") { it.services() },
            Block("aggregates", "Aggregates") { it.aggregates() },
            Block("rules", "Rules") { it.rules() },
            Block("domainEvents", "Domain events") { it.domainEvents() },
            Block("commands", "Commands") { it.commands() },
            Block("glossary", "Glossary") { it.glossary() },
        )
    }
}
