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
import io.zenwave360.language.docs.DossierNodeKind.MISSING
import io.zenwave360.language.docs.DossierNodeKind.PART
import io.zenwave360.language.docs.DossierNodeKind.RULE
import io.zenwave360.language.docs.DossierNodeKind.TERM
import io.zenwave360.language.docs.DossierNodeKind.USE_CASE
import io.zenwave360.language.docs.DossierOutline
import io.zenwave360.language.docs.DossierPreset
import io.zenwave360.language.docs.DossierProblem
import io.zenwave360.language.docs.DossierProblemKind
import io.zenwave360.language.docs.DossierSelection
import io.zenwave360.language.docs.DossierSeverity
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
    private val problems = mutableListOf<DossierProblem>()
    private val usedBy: Map<String, List<String>> =
        model.reach.entries.flatMap { (useCase, ids) -> ids.map { it to useCase } }.groupBy({ it.first }, { it.second })

    /** Every id in the order of the story: what the use cases reach, then the flows no use case has. */
    private val story: List<String> = (model.reach.values.flatten() + model.flows.flatMap { model.reach(it) }).distinct()
    private val storyIds = story.toSet()
    val terms: Map<String, Term> = model.terms().associateBy { it.id }

    val outline: DossierOutline

    init {
        val preset = preset(null)
        val parts = selection.items?.let { items ->
            val merged = merge(preset, items, full = false, shown = true)
            merged.follow(merged.elements { !it.new })
        } ?: preset
        outline = DossierOutline(parts, model.problems + problems)
    }

    fun check(id: String, checked: Boolean): DossierSelection {
        val before = outline.parts
        val now = chosen()
        val after = if (before.any { part -> part.children.any { it.kind == USE_CASE && it.id == id } }) {
            // Only what the preset changes with this use case: what was checked or unchecked by hand elsewhere stays.
            val old = checks(preset(now))
            val new = checks(preset(if (checked) now + id else now - id))
            before.map { it.updateNotFull { node -> if (node.kind != TERM && old[node.id] != new[node.id]) node.copy(checked = new[node.id] == true) else node } }
        } else {
            before.map { it.check(id, checked) }
        }
        return selected(after.follow(before.elements()))
    }

    fun full(id: String, full: Boolean): DossierSelection {
        val parts = outline.parts.map { part ->
            val target = part.children.firstOrNull { it.id == id && it.kind == BLUEPRINT } ?: return@map part
            val changed = if (full) target.updateFound { it.copy(checked = true) }.copy(full = true) else target.copy(full = false)
            part.copy(checked = part.checked || full, children = part.children.map { if (it.id == id) changed else it })
        }
        return selected(parts.follow(outline.parts.elements()))
    }

    /** The order and the checks of [preset], with what is not as the present preset has it: that was set by hand. */
    fun withPreset(preset: DossierPreset): DossierSelection {
        if (selection.items == null) return selection.copy(preset = preset)
        val old = checks(preset(chosen()))
        fun change(nodes: List<DossierNode>, current: List<DossierNode>, full: Boolean): List<DossierNode> {
            val byId = current.associateBy { it.id }
            return nodes.map { node ->
                val now = byId[node.id] ?: return@map node
                val byHand = full || now.full || node.kind == TERM || now.checked != old[node.id]
                node.copy(checked = if (byHand) now.checked else node.checked, full = now.full, children = change(node.children, now.children, full || now.full))
            } + current.filter { it.kind == MISSING }
        }
        val parts = change(preset(chosen(), preset), outline.parts, full = false)
        return selected(parts.follow(outline.parts.elements(), preset)).copy(preset = preset)
    }

    private fun selected(parts: List<DossierNode>): DossierSelection = selection.copy(items = DossierOutline(parts, emptyList()).items())

    /** The use cases that are checked. */
    private fun chosen(): Set<String> = outline.parts.flatMap { it.children }.filter { it.kind == USE_CASE && it.checked }.map { it.id }.toSet()

    // ---- the preset --------------------------------------------------------------------------

    /** The tree of the preset when only [chosen] use cases are checked; null is all of them. */
    private fun preset(chosen: Set<String>?, preset: DossierPreset = selection.preset): List<DossierNode> {
        val architects = preset == DossierPreset.ARCHITECTS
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
        val elements = listOf(blueprints).elements(preset)
        val glossary = part(Ids.GLOSSARY, "Glossary", true, terms.values.map { t -> DossierNode(t.id, TERM, t.title, t.isIn(elements), usedBy = t.elements.flatMap { usedBy[it].orEmpty() }.distinct()) })
        return if (architects) listOf(useCases, flows, blueprints, adrs, glossary) else listOf(useCases, glossary, flows, blueprints, adrs)
    }

    // ---- the glossary ------------------------------------------------------------------------

    private fun Term.isIn(chosen: Set<String>): Boolean = elements.isEmpty() || elements.any { it in chosen }

    /**
     * The elements that are checked, with their group and their blueprint. The stakeholders' preset leaves out the blueprints and still
     * defines what the flows use, so there an unchecked blueprint does not count.
     */
    private fun List<DossierNode>.elements(preset: DossierPreset = selection.preset, include: (DossierNode) -> Boolean = { true }): Set<String> =
        flatMap { it.children }.filter { it.kind == BLUEPRINT && (it.checked || preset == DossierPreset.STAKEHOLDERS) }
            .flatMap { it.children }.filter { it.checked }.flatMap { it.children }.filter { it.checked && include(it) }.map { it.id }.toSet()

    /** The glossary for these parts: a term that was as its elements [before] is as they are now, and one that was not was set by hand. */
    private fun List<DossierNode>.follow(before: Set<String>, preset: DossierPreset = selection.preset): List<DossierNode> {
        val now = elements(preset)
        fun change(node: DossierNode): DossierNode {
            val term = terms[node.id].takeIf { node.kind == TERM } ?: return node.copy(children = node.children.map(::change))
            return if (node.new || node.checked == term.isIn(before)) node.copy(checked = term.isIn(now)) else node
        }
        return map { if (it.id == Ids.GLOSSARY) change(it) else it }
    }

    private fun inStory(ids: Collection<String>): List<String> = story.filter { it in ids } + ids.filter { it !in storyIds }

    // ---- the saved selection -----------------------------------------------------------------

    /**
     * [nodes] with the checks and the order of [saved]. The ones it does not have go last, unchecked unless the blueprint is [full].
     * One that the sources do not have now keeps its place: the source may be broken, or on another branch, and what someone chose
     * comes back with it. It is a problem when the dossier showed it: it and what is above it, [shown], were checked.
     */
    private fun merge(nodes: List<DossierNode>, saved: List<DossierItem>, full: Boolean, shown: Boolean): List<DossierNode> {
        val byId = nodes.associateBy { it.id }
        val known = saved.distinctBy { it.id }
        val kept = known.map { item ->
            val node = byId[item.id]
            if (node == null) {
                if (item.checked && shown) problems += DossierProblem(DossierSeverity.WARNING, DossierProblemKind.VANISHED, "it was in the dossier and no longer exists", item = item.id)
                return@map missing(item)
            }
            node.copy(checked = item.checked, full = item.full && node.kind == BLUEPRINT, children = merge(node.children, item.items, full || item.full, shown && item.checked))
        }
        val ids = known.map { it.id }.toSet()
        // Inside a new flow or blueprint the checks of the preset stay: they wait for someone to check it.
        return kept + nodes.filter { it.id !in ids }.map { node -> if (full) node.update { it.copy(checked = true, new = true) } else node.copy(checked = false, new = true) }
    }

    private fun missing(item: DossierItem): DossierNode =
        DossierNode(item.id, MISSING, item.id.substringAfterLast('/'), item.checked, full = item.full, children = item.items.map(::missing))

    private fun DossierNode.update(change: (DossierNode) -> DossierNode): DossierNode = change(this).let { it.copy(children = it.children.map { c -> c.update(change) }) }

    private fun DossierNode.updateFound(change: (DossierNode) -> DossierNode): DossierNode = update { if (it.kind == MISSING) it else change(it) }

    /** As [update], but a full blueprint keeps everything it has. */
    private fun DossierNode.updateNotFull(change: (DossierNode) -> DossierNode): DossierNode =
        if (full) this else change(this).let { it.copy(children = it.children.map { c -> c.updateNotFull(change) }) }

    /** Sets the node [id]; checking it also checks what is above it, and everything inside when nothing there is checked. */
    private fun DossierNode.check(id: String, value: Boolean): DossierNode {
        if (this.id == id) {
            val fill = value && children.isNotEmpty() && children.none { it.anyLeafChecked() }
            return (if (fill) updateFound { it.copy(checked = true) } else this).copy(checked = value)
        }
        val changed = children.map { it.check(id, value) }
        return if (changed == children && children.none { it.contains(id) }) this else copy(checked = checked || value, children = changed)
    }

    private fun DossierNode.contains(id: String): Boolean = this.id == id || children.any { it.contains(id) }

    private fun DossierNode.anyLeafChecked(): Boolean = if (children.isEmpty()) checked && kind != MISSING && !id.endsWith("#apis") else children.any { it.anyLeafChecked() }

    private fun checks(nodes: List<DossierNode>): Map<String, Boolean> {
        val result = mutableMapOf<String, Boolean>()
        fun visit(node: DossierNode) { result[node.id] = node.checked; node.children.forEach(::visit) }
        nodes.forEach(::visit)
        return result
    }

    companion object {
        private val STAKEHOLDER_BLOCKS = setOf("steps", "ends", "rules")
        private val ARCHITECT_BLOCKS = setOf("happyPath", "alternativePaths", "ends", "systems", "rules")

        /** The first `# ` heading of a Markdown file. */
        fun heading(text: String): String? = markdownText(text).firstOrNull { it.startsWith("# ") }?.drop(2)?.trim()?.ifEmpty { null }
    }
}
