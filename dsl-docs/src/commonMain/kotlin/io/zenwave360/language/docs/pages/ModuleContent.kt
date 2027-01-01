package io.zenwave360.language.docs.pages

import io.zenwave360.language.docs.internal.Anchors
import io.zenwave360.language.docs.internal.Markdown
import io.zenwave360.language.docs.internal.PageText
import io.zenwave360.language.docs.internal.resolveRuleRef
import io.zenwave360.language.docs.internal.ruleAnchor
import io.zenwave360.language.docs.internal.ruleKey
import io.zenwave360.language.docs.internal.ruleTags
import io.zenwave360.language.zdl.architecture.ZdlArchitecture
import io.zenwave360.language.zdl.view.AggregateLifecycle
import io.zenwave360.language.zdl.view.CommandAdapter
import io.zenwave360.language.zdl.view.ZdlAggregateToMermaidClassDiagramTransformer
import io.zenwave360.language.zdl.view.ZdlArchitectureToMermaidTransformer
import io.zenwave360.language.zdl.view.ZdlCommand
import io.zenwave360.language.zdl.view.ZdlCommandToMermaidClassDiagramTransformer
import io.zenwave360.language.zdl.view.ZdlDomain
import io.zenwave360.language.zdl.view.ZdlEventToMermaidClassDiagramTransformer
import io.zenwave360.language.zdl.view.ZdlField
import io.zenwave360.language.zdl.view.ZdlLifecycleToMermaidStateDiagramTransformer
import io.zenwave360.language.zdl.view.ZdlRule
import io.zenwave360.language.zdl.view.ZdlService
import io.zenwave360.language.zdl.view.ZdlServiceToEventStormingTransformer
import io.zenwave360.language.zdl.view.ZdlTypeKind

/**
 * The sections of a module page that come from its ZDL: Architecture, Aggregates, Rules,
 * Services with their commands, Domain events and (last) Glossary. Inputs and outputs are in the diagrams of the commands and in the glossary. Each element is a folded block (spec:dsl-kotlin/zdl-diagrams#zd-r3). Shared by `modules/<slug>.md` and `domain.md`.
 *
 * Intra-page links go through [Anchors], keyed `type:<Name>` for glossary terms and nested event
 * types and `event:<Name>` for the event headings of the glossary.
 *
 * [moduleId] is this module's id (null when the architecture has none for the file). [resolvedAdapters]
 * gives the adapters of a command with the owner module of listener and AsyncAPI events resolved (null:
 * use the unresolved ones). [modulePage] is the page of a module, relative to this page.
 *
 * [clients] gives the ZDL of a `zdl client X`, when it is one of the sources.
 *
 * [page] says how the text the user wrote (descriptions, names) is written; in a safe page it cannot add HTML, images or links.
 */
internal class ModuleContent(
    private val domain: ZdlDomain,
    private val anchors: Anchors,
    private val moduleId: String? = null,
    private val resolvedAdapters: (service: String, method: String) -> List<CommandAdapter>? = { _, _ -> null },
    private val modulePage: (moduleId: String) -> String? = { null },
    private val page: PageText = PageText.GENERATED,
    private val clients: (client: String) -> ZdlDomain? = { null },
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

    /** The sections between the architecture and what the module consumes, in page order. */
    fun elements(): String = aggregates() + rules() + services() + domainEvents()

    /** `## Aggregates`: a class diagram, the lifecycle and the rules of each one, and the entities and enums that nothing uses. */
    private fun aggregates(): String {
        val classes = ZdlAggregateToMermaidClassDiagramTransformer().transform(domain)
        if (classes.aggregates.isEmpty() && classes.unused == null) return ""
        val lifecycles = ZdlLifecycleToMermaidStateDiagramTransformer().transform(domain).associateBy { it.aggregate }
        return buildString {
            append(anchors.heading(2, "Aggregates"))
            append("Each aggregate root with the entities and enums it owns, and how they relate.\n\n")
            for (diagram in classes.aggregates) append(anchors.folded(3, diagram.aggregate, inline(diagram.aggregate)) {
                buildString {
                    append(Markdown.mermaid(diagram.mermaid)).append('\n')
                    lifecycles[diagram.aggregate]?.let { lifecycle ->
                        append("**Lifecycle**\n\n")
                        append(Markdown.mermaid(lifecycle.mermaid)).append('\n')
                        append(if (page.safe) lifecycleCaption(lifecycle) else lifecycle.caption).append("\n\n")
                    }
                    val rules = domain.rules.filter { aggregateOf(it) == diagram.aggregate }
                    if (rules.isNotEmpty()) append("**Rules**\n\n")
                    for (rule in rules) append(rule(rule, 4))
                }
            })
            classes.unused?.let {
                append(anchors.folded(3, "Unused entities and enums", "Unused entities and enums") {
                    "Entities and enums that no aggregate, input, output, event or service method reaches.\n\n" + Markdown.mermaid(it)
                })
            }
        }
    }

    /** `## Domain events`: one folded diagram per event (spec:dsl-kotlin/zdl-diagrams#zd-r2). */
    private fun domainEvents(): String {
        if (domain.events.isEmpty()) return ""
        val transformer = ZdlEventToMermaidClassDiagramTransformer()
        return buildString {
            append(anchors.heading(2, "Domain events"))
            append("The events this module declares, with their fields. Fields copied with `@copy` are included; field descriptions are in the glossary.\n\n")
            for (event in domain.events) {
                transformer.transform(domain, event.name)?.let { append(folded(event.name, it)) }
            }
        }
    }

    /** `## Rules`: the business rules that are not of an aggregate of the page; the others are inside their aggregate. */
    private fun rules(): String {
        val global = domain.rules.filter { aggregateOf(it) == null }
        if (global.isEmpty()) return ""
        return buildString {
            append(anchors.heading(2, "Rules"))
            append("The business rules that do not belong to one aggregate, and the commands that apply them.\n\n")
            for (rule in global) append(rule(rule, 3))
        }
    }

    /** The aggregate with the block where [rule] goes, by its name or by that of its root. Null for a global rule. */
    private fun aggregateOf(rule: ZdlRule): String? {
        val shown = domain.aggregates.filter { domain.kindOf(it.root) == ZdlTypeKind.ENTITY }
        return (shown.firstOrNull { it.name == rule.aggregate } ?: shown.firstOrNull { it.root == rule.aggregate })?.name
    }

    private fun ownerKind(name: String): String = when (domain.kindOf(name)) {
        ZdlTypeKind.INPUT -> "Input"
        ZdlTypeKind.OUTPUT -> "Output"
        ZdlTypeKind.EVENT -> "Event"
        ZdlTypeKind.ENTITY -> "Entity"
        else -> "Aggregate"
    }

    /** One folded block with the text of the rule and the commands that apply it (`@rules(...)`); the table of commands links to it. */
    private fun rule(rule: ZdlRule, level: Int): String = anchors.folded(level, rule.name, inline(rule.name), ruleAnchor(rule.aggregate, rule.name)) {
        buildString {
            if (rule.options.isNotEmpty()) append(ruleTags(rule.options)).append("\n\n")
            rule.javadoc?.takeIf { it.isNotBlank() }?.let { append(page.paragraph(it)).append("\n\n") }
            // Only for a rule that is not in the block of its aggregate, as one of an input.
            rule.aggregate?.takeIf { aggregateOf(rule) == null }?.let { append(ownerKind(it)).append(": ").append(typeLink(it, false)).append("\n\n") }
            if (rule.value.isNotBlank()) append(page.paragraph(rule.value)).append("\n\n")
            val ruleList = domain.rules.map { it.aggregate to it.name }
            val appliedBy = domain.services.flatMap { s ->
                s.methods.filter { m -> m.rules.any { resolveRuleRef(it, ruleList) == ruleKey(rule.aggregate, rule.name) } }.map { "${s.name}.${it.name}" }
            }
            if (appliedBy.isNotEmpty()) append("Applied by: ").append(appliedBy.joinToString(", ") { code(it) }).append("\n\n")
        }
    }

    /**
     * `## Services`: each service with its description, its EventStorming diagram and its commands: a table, where input, return
     * type and events link to the glossary and `Triggered by` lists the REST endpoints, listeners and AsyncAPI channels, and one
     * folded diagram per command (spec:dsl-kotlin/zdl-diagrams#zd-r1).
     */
    private fun services(): String {
        if (domain.services.isEmpty()) return ""
        val diagrams = ZdlServiceToEventStormingTransformer().transform(domain)
        return buildString {
            append(anchors.heading(2, "Services"))
            append("Each service with its commands (blue), queries (pale yellow) and the events commands emit (orange), inside the aggregate it works on.\n\n")
            for ((service, diagram) in domain.services.zip(diagrams)) append(anchors.folded(3, service.name, inline(service.name)) {
                buildString {
                    service.javadoc?.let { append(javadoc(it)).append("\n\n") }
                    diagram.mermaid?.let { append(Markdown.mermaid(it)).append('\n') }
                    if (page.safe) {
                        // The generator's line puts names between backticks, which a name with a backtick would close.
                        diagram.queries.takeIf { it.isNotEmpty() }?.let { append("Queries: ").append(it.joinToString(", ") { q -> code(q) }).append(".\n\n") }
                    } else {
                        diagram.queriesLine?.let { append(it).append("\n\n") }
                    }
                    append(commands(service))
                }
            })
        }
    }

    private fun commands(service: ZdlService): String {
        if (service.methods.isEmpty()) return ""
        val ruleList = domain.rules.map { it.aggregate to it.name }
        val withRules = service.methods.any { it.rules.isNotEmpty() }
        val diagrams = ZdlCommandToMermaidClassDiagramTransformer(clients)
        val headers = listOf("Command", "Input", "Returns", "Events", "Triggered by") + listOfNotNull(if (withRules) "Rules" else null) + "Description"
        val rows = service.methods.map { m ->
            listOf(
                text(m.name), input(m), returns(m),
                m.events.joinToString(", ") { group -> group.joinToString(" | ") { anchors.link("event:$it", text(it)) } },
                (resolvedAdapters(service.name, m.name) ?: m.adapters).joinToString("<br>") { adapter(it) },
            ) + listOfNotNull(if (withRules) m.rules.joinToString(", ") { resolveRuleRef(it, ruleList)?.let { key -> anchors.link("rule:$key", text(it)) } ?: text(it) } else null) + javadoc(m.javadoc)
        }
        return buildString {
            append("**Commands**\n\n")
            append(Markdown.table(headers, rows)).append('\n')
            for (m in service.methods) append(folded(m.name, diagrams.transform(domain, service, m).mermaid))
        }
    }

    /** A block with only a diagram. It is not in the contents of the page. */
    private fun folded(name: String, mermaid: String): String = anchors.folded(4, name, inline(name)) { Markdown.mermaid(mermaid) }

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
                for (e in enums) append(anchors.folded(4, e.name, inline(e.name), "type:${e.name}") { buildString {
                    e.javadoc?.let { append(javadoc(it)).append("\n\n") }
                    val rows = domain.enumValues(e.name).map { v -> listOf(v.value?.let { "${text(v.name)} (${text(it)})" } ?: text(v.name), javadoc(v.javadoc)) }
                    append(Markdown.table(listOf("Value", "Description"), rows)).append('\n')
                } })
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
                    append(anchors.folded(4, event.name, inline(event.name), "event:${event.name}") { buildString {
                        event.javadoc?.let { append(javadoc(it)).append("\n\n") }
                        val where = listOfNotNull(event.channel?.let { "Channel: ${code(it)}." }, event.topic?.let { "Topic: ${code(it)}." })
                        if (where.isNotEmpty()) append(where.joinToString(" ")).append("\n\n")
                        append(fieldTable(event.name)).append('\n')
                    } })
                    for (nested in domain.nestedTypesOf(event.name)) append(term(nested, null))
                }
            }
        }
    }

    private fun embedded(type: String) = if (domain.types[type]?.embedded == true) "embedded " else ""

    /** A folded block with an optional kind line, the javadoc of the type and its field table. */
    private fun term(type: String, kind: String?): String = anchors.folded(4, type, inline(type), "type:$type") { buildString {
        kind?.let { append(it).append("\n\n") }
        domain.types[type]?.javadoc?.let { append(javadoc(it)).append("\n\n") }
        append(fieldTable(type)).append('\n')
    } }

    private fun fieldTable(type: String): String =
        Markdown.table(listOf("Field", "Type", "Description"), domain.fieldsOf(type).map { f -> listOf(text(f.name), fieldType(f), javadoc(f.javadoc)) })

    private fun fieldType(f: ZdlField): String = (if (f.json) "@json " else "") + typeLink(f.type, f.isArray)
}
