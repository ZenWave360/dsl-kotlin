package io.zenwave360.language.docs.dossier

import io.zenwave360.language.docs.DossierInput
import io.zenwave360.language.docs.DossierItem
import io.zenwave360.language.docs.DossierNode
import io.zenwave360.language.docs.DossierNodeKind
import io.zenwave360.language.docs.DossierNodeKind.AGGREGATE
import io.zenwave360.language.docs.DossierNodeKind.BLOCK
import io.zenwave360.language.docs.DossierNodeKind.BLUEPRINT
import io.zenwave360.language.docs.DossierNodeKind.COMMAND
import io.zenwave360.language.docs.DossierNodeKind.EVENT
import io.zenwave360.language.docs.DossierNodeKind.FLOW
import io.zenwave360.language.docs.DossierNodeKind.GROUP
import io.zenwave360.language.docs.DossierNodeKind.PART
import io.zenwave360.language.docs.DossierNodeKind.RULE
import io.zenwave360.language.docs.DossierNodeKind.TERM
import io.zenwave360.language.docs.DossierNodeKind.USE_CASE
import io.zenwave360.language.docs.DossierOutline
import io.zenwave360.language.docs.DossierPreset
import io.zenwave360.language.docs.DossierSelection
import io.zenwave360.language.docs.internal.ruleKey

/** The ids of the parts, and of the blocks and groups inside a flow and a blueprint. A saved file has them. */
internal object Ids {
    const val USE_CASES = "useCases"
    const val FLOWS = "flows"
    const val BLUEPRINTS = "blueprints"
    const val ADRS = "adrs"
    const val GLOSSARY = "glossary"

    /** The blocks of a flow in the order of the document, with their title. */
    val FLOW_BLOCKS = listOf(
        "steps" to "Happy path as steps", "happyPath" to "Happy path as a sequence diagram", "flowchart" to "Flowchart", "alternativePaths" to "Alternative paths",
        "ends" to "Ends", "systems" to "Systems", "rules" to "Rules", "alternativeDiagrams" to "Alternative path diagrams",
    )
}

/** The outline of a dossier: the tree of the preset, with the saved selection on top (spec:flows/dossier#dos-r6 to dos-r8, dos-r18). */
internal class DossierOutlines(private val input: DossierInput) {
    val model = DossierModel(input.sources)
    private val selection = input.selection
    private val problems = mutableListOf<String>()
    private val usedBy: Map<String, List<String>> =
        model.reach.entries.flatMap { (useCase, ids) -> ids.map { it to useCase } }.groupBy({ it.first }, { it.second })

    /** Every id in the order of the story: what the use cases reach, then the flows no use case has. */
    private val story: List<String> = (model.reach.values.flatten() + model.flows.flatMap { model.reach(it) }).distinct()

    val outline: DossierOutline

    init {
        val preset = preset(null)
        val parts = selection.items?.let { merge(preset, it, full = false, shown = true) } ?: preset
        outline = DossierOutline(parts, model.problems + problems)
    }

    fun check(id: String, checked: Boolean): DossierSelection {
        val useCases = outline.parts.flatMap { it.children }.filter { it.kind == USE_CASE }
        val before = outline.parts
        val after = if (useCases.any { it.id == id }) {
            val now = useCases.filter { it.checked }.map { it.id }.toSet()
            val next = if (checked) now + id else now - id
            // Only what the preset changes with this use case: what was checked or unchecked by hand elsewhere stays.
            val old = checks(preset(now))
            val new = checks(preset(next))
            before.map { it.updateNotFull { node -> if (old[node.id] != new[node.id]) node.copy(checked = new[node.id] == true) else node } }
        } else {
            before.map { it.check(id, checked) }
        }
        return selection.copy(items = DossierOutline(after, emptyList()).items())
    }

    fun full(id: String, full: Boolean): DossierSelection {
        val parts = outline.parts.map { part ->
            val target = part.children.firstOrNull { it.id == id && it.kind == BLUEPRINT } ?: return@map part
            val changed = if (full) target.update { it.copy(checked = true) }.copy(full = true) else target.copy(full = false)
            part.copy(checked = part.checked || full, children = part.children.map { if (it.id == id) changed else it })
        }
        return selection.copy(items = DossierOutline(parts, emptyList()).items())
    }

    // ---- the preset --------------------------------------------------------------------------

    /** The tree of the preset when only [chosen] use cases are checked; null is all of them. */
    private fun preset(chosen: Set<String>?): List<DossierNode> {
        val architects = selection.preset == DossierPreset.ARCHITECTS
        val reached: Set<String> = when {
            model.useCases.isNotEmpty() -> model.reach.filterKeys { chosen == null || it in chosen }.values.flatten().toSet()
            model.flows.isNotEmpty() -> story.toSet()
            else -> model.contexts.flatMap { it.allIds }.toSet()
        }
        fun node(id: String, kind: DossierNodeKind, title: String, checked: Boolean = id in reached, children: List<DossierNode> = emptyList()) =
            DossierNode(id, kind, title, checked, usedBy = usedBy[id].orEmpty(), children = children)

        fun part(id: String, title: String, checked: Boolean, children: List<DossierNode>) = DossierNode(id, PART, title, checked, children = children)

        val useCases = part(Ids.USE_CASES, "Use cases", true, model.useCases.map { it.source.path to it.title }.map { (id, title) -> DossierNode(id, USE_CASE, title, chosen == null || id in chosen) })
        val flows = part(Ids.FLOWS, "Business flows", true, inStory(model.flows.map { it.id }).map { id ->
            val flow = model.flows.first { it.id == id }
            node(id, FLOW, flow.name, children = Ids.FLOW_BLOCKS.map { (block, title) ->
                DossierNode("$id#$block", BLOCK, title, block in if (architects) ARCHITECT_BLOCKS else STAKEHOLDER_BLOCKS)
            })
        })

        fun blueprint(context: Context): DossierNode {
            fun group(name: String, title: String, children: List<DossierNode>) = DossierNode("${context.id}#$name", GROUP, title, children.any { it.checked }, children = children)
            val commands = context.commands.associateBy(context::commandId)
            val aggregates = context.aggregates.associateBy(context::aggregateId)
            val events = context.events.associateBy { context.eventId(it.name) }
            val rules = context.rules.associateBy(context::ruleId)
            val children = listOf(
                DossierNode("${context.id}#apis", BLOCK, "APIs", true),
                group("aggregates", "Aggregates", inStory(aggregates.keys).map { node(it, AGGREGATE, aggregates.getValue(it).name) }),
                group("commands", "Commands", inStory(commands.keys).map { id -> commands.getValue(id).let { node(id, COMMAND, "${it.owner}.${it.name}") } }),
                group("events", "Events", inStory(events.keys).map { node(it, EVENT, events.getValue(it).name) }),
                // The order of the rules is the one their author gave.
                group("rules", "Rules", rules.keys.map { id -> rules.getValue(id).let { node(id, RULE, ruleKey(it.aggregate, it.name)) } }),
            )
            val users = context.allIds.flatMap { usedBy[it].orEmpty() }.distinct().let { all -> model.useCases.map { it.source.path }.filter { it in all } }
            return DossierNode(context.id, BLUEPRINT, context.title, architects && context.allIds.any { it in reached }, usedBy = users, children = children)
        }
        val contexts = story.mapNotNull { model.contextOf(it) }.distinct().let { it + (model.contexts - it.toSet()) }
        val blueprints = part(Ids.BLUEPRINTS, "Blueprints", true, contexts.map(::blueprint))
        val adrs = part(Ids.ADRS, "Architecture decisions", architects, model.adrs.map { DossierNode(it.path, DossierNodeKind.ADR, heading(it.content) ?: it.path, true) })
        val glossary = part(Ids.GLOSSARY, "Glossary", true, terms(reached))
        val order = if (architects) listOf(useCases, flows, blueprints, adrs, glossary) else listOf(useCases, glossary, flows, blueprints, adrs)
        return order
    }

    /** The definitions of `GLOSSARY.md` first, then the aggregates it does not define, both sorted (spec:flows/dossier#dos-r12). */
    private fun terms(reached: Set<String>): List<DossierNode> {
        val names = reached.map { it.substringAfterLast('.') }.toSet()
        val known = model.contexts.flatMap { c -> c.commands.map { it.name } + c.domain.types.keys }.toSet()
        val written = model.glossary.map { (source, term) ->
            // An identifier no model has is a word of the business: it is not tied to a selection.
            DossierNode(termId(source.path, term), TERM, term.name, term.identifier in names || term.identifier !in known)
        }.distinctBy { it.id }.sortedBy { it.title.lowercase() }
        val aggregates = model.contexts.flatMap { c -> c.aggregates.map { c to it } }.filterNot { (c, a) -> defined(c, a.name) }
            .sortedWith(compareBy({ it.second.name.lowercase() }, { it.first.title }))
            .map { (c, a) -> c.aggregateId(a).let { DossierNode(TERM_PREFIX + it, TERM, a.name, it in reached, usedBy = usedBy[it].orEmpty()) } }
        return written + aggregates
    }

    /** Whether `GLOSSARY.md` defines the aggregate: under the heading of its context, or anywhere when no other context has one. */
    private fun defined(context: Context, aggregate: String): Boolean {
        val groups = model.glossary.map { it.second }.filter { it.identifier == aggregate }.map { it.group }
        val only = model.contexts.count { c -> c.aggregates.any { it.name == aggregate } } == 1
        return groups.isNotEmpty() && (only || context.title in groups || model.title(context) in groups)
    }

    private fun inStory(ids: Collection<String>): List<String> = story.filter { it in ids } + ids.filter { it !in story }

    // ---- the saved selection -----------------------------------------------------------------

    /**
     * [nodes] with the checks and the order of [saved]. The ones it does not have go last, unchecked unless the blueprint is [full].
     * One that no longer exists is a problem when the dossier showed it: it and what is above it, [shown], were checked.
     */
    private fun merge(nodes: List<DossierNode>, saved: List<DossierItem>, full: Boolean, shown: Boolean): List<DossierNode> {
        val byId = nodes.associateBy { it.id }
        val known = saved.distinctBy { it.id }
        for (item in known) if (item.id !in byId && item.checked && shown) problems += "${item.id}: it was in the dossier and no longer exists"
        val kept = known.mapNotNull { item ->
            val node = byId[item.id] ?: return@mapNotNull null
            node.copy(checked = item.checked, full = item.full && node.kind == BLUEPRINT, children = merge(node.children, item.items, full || item.full, shown && item.checked))
        }
        val ids = known.map { it.id }.toSet()
        // Inside a new flow or blueprint the checks of the preset stay: they wait for someone to check it.
        return kept + nodes.filter { it.id !in ids }.map { node -> if (full) node.update { it.copy(checked = true, new = true) } else node.copy(checked = false, new = true) }
    }

    private fun DossierNode.update(change: (DossierNode) -> DossierNode): DossierNode = change(this).let { it.copy(children = it.children.map { c -> c.update(change) }) }

    /** As [update], but a full blueprint keeps everything it has. */
    private fun DossierNode.updateNotFull(change: (DossierNode) -> DossierNode): DossierNode =
        if (full) this else change(this).let { it.copy(children = it.children.map { c -> c.updateNotFull(change) }) }

    /** Sets the node [id]; checking it also checks what is above it, and everything inside when nothing there is checked. */
    private fun DossierNode.check(id: String, value: Boolean): DossierNode {
        if (this.id == id) {
            val fill = value && children.isNotEmpty() && children.none { it.anyLeafChecked() }
            return (if (fill) update { it.copy(checked = true) } else this).copy(checked = value)
        }
        val changed = children.map { it.check(id, value) }
        return if (changed == children && children.none { it.contains(id) }) this else copy(checked = checked || value, children = changed)
    }

    private fun DossierNode.contains(id: String): Boolean = this.id == id || children.any { it.contains(id) }

    private fun DossierNode.anyLeafChecked(): Boolean = if (children.isEmpty()) checked && !id.endsWith("#apis") else children.any { it.anyLeafChecked() }

    private fun checks(nodes: List<DossierNode>): Map<String, Boolean> {
        val result = mutableMapOf<String, Boolean>()
        fun visit(node: DossierNode) { result[node.id] = node.checked; node.children.forEach(::visit) }
        nodes.forEach(::visit)
        return result
    }

    companion object {
        const val TERM_PREFIX = "term:"
        private val STAKEHOLDER_BLOCKS = setOf("steps", "ends", "rules")
        private val ARCHITECT_BLOCKS = setOf("happyPath", "alternativePaths", "ends", "systems", "rules")

        fun termId(path: String, term: GlossaryTerm): String = "$TERM_PREFIX$path#${term.group}.${term.identifier}.${term.term}"

        /** The first `# ` heading of a Markdown file. */
        fun heading(text: String): String? = text.lines().firstOrNull { it.startsWith("# ") }?.drop(2)?.trim()?.ifEmpty { null }
    }
}
