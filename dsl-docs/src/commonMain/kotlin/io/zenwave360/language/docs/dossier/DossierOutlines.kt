package io.zenwave360.language.docs.dossier

import io.zenwave360.language.docs.DossierInput
import io.zenwave360.language.docs.DossierItem
import io.zenwave360.language.docs.DossierNode
import io.zenwave360.language.docs.DossierNodeKind
import io.zenwave360.language.docs.DossierNodeKind.AGGREGATE
import io.zenwave360.language.docs.DossierNodeKind.BLOCK
import io.zenwave360.language.docs.DossierNodeKind.BLUEPRINT
import io.zenwave360.language.docs.DossierNodeKind.COMMAND
import io.zenwave360.language.docs.DossierNodeKind.ENTITY
import io.zenwave360.language.docs.DossierNodeKind.EVENT
import io.zenwave360.language.docs.DossierNodeKind.EVENT_MODEL
import io.zenwave360.language.docs.DossierNodeKind.FLOW
import io.zenwave360.language.docs.DossierNodeKind.GROUP
import io.zenwave360.language.docs.DossierNodeKind.GUARANTEE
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
    const val ITERATION = "iteration"
    const val USE_CASES = "useCases"
    const val GUARANTEES = "guarantees"
    const val FLOWS = "flows"
    const val BLUEPRINTS = "blueprints"
    const val ADRS = "adrs"
    const val GLOSSARY = "glossary"
    const val LIFECYCLES = "lifecycles"

    /** An aggregate in the section of lifecycles. The one of its blueprint has the id of the aggregate. */
    fun lifecycle(aggregate: String): String = "$LIFECYCLE_OF$aggregate"
    fun lifecycleAggregate(id: String): String = id.removePrefix(LIFECYCLE_OF)
    private const val LIFECYCLE_OF = "lifecycle:"

    /** What an iteration says, after its path. */
    const val GOAL = "#goal"
    const val LEFT_OUT = "#leftOut"

    /** The diagrams of an aggregate and the one of a command, after its id (spec:flows/dossier#dos-r29). */
    const val STATES = "#states"
    const val CLASSES = "#classes"

    /** A part of an event model inside a use case: the same one may be in several. */
    fun eventModel(useCase: String, part: String): String = "$useCase$EVENT_MODEL_OF$part"

    /** The part of the event model that the node [id] shows. */
    fun eventModelPart(id: String): String = id.substringAfter(EVENT_MODEL_OF)
    private const val EVENT_MODEL_OF = "#eventModel:"

    /** The blocks of a flow in the order of the document, with their title. */
    val FLOW_BLOCKS = listOf(
        "steps" to "Happy path as steps", "happyPath" to "Happy path as a sequence diagram", "flowchart" to "Flowchart", "alternativePaths" to "Alternative paths",
        "ends" to "Ends", "systems" to "Systems", "rules" to "Rules", "alternativeDiagrams" to "Alternative path diagrams",
    )
}

/** The outline of a dossier: the tree of the preset, with the saved selection on top (spec:flows/dossier#dos-r6 to dos-r8, dos-r18). */
internal class DossierOutlines(private val input: DossierInput, val model: DossierModel = modelOf(input)) {
    private val selection = input.selection
    private val problems = mutableListOf<DossierProblem>()
    private val usedBy: Map<String, List<String>> =
        model.reach.entries.flatMap { (useCase, ids) -> ids.map { it to useCase } }.groupBy({ it.first }, { it.second })

    /** Every id in the order of the story: what the use cases reach, then the flows no use case has. */
    private val story: List<String> = (model.reach.values.flatten() + model.flows.flatMap { model.reach(it) }).distinct()
    private val storyIds = story.toSet()
    val terms: Map<String, Term> = model.terms().associateBy { it.id }

    val outline: DossierOutline

    /** Whether something is back whose source was absent when the use cases or the preset changed. */
    private var back = false

    init {
        val preset = preset(null)
        val parts = selection.items?.let { items ->
            val merged = merge(preset, items.filter { it.id != Ids.LIFECYCLES || selection.preset == DossierPreset.STAKEHOLDERS }.map { if (it.id == Ids.GLOSSARY) it.copy(items = nowInTheModels(it.items)) else it }, full = false, shown = true)
            val settled = if (back) merged.asPreset() else merged
            settled.follow(settled.elements { !it.new })
        } ?: preset
        outline = DossierOutline(model.changes?.let { changes -> parts.map { part -> part.updateFound { it.copy(change = changes[if (it.kind == EVENT_MODEL) Ids.eventModelPart(it.id) else it.id]?.change) } } } ?: parts, model.problems + problems)
    }

    fun check(id: String, checked: Boolean): DossierSelection {
        val before = outline.parts
        // A diagram of a use case that is not in the dossier brings the use case, with what it reaches.
        val unchecked = if (checked) before.first { it.id == Ids.USE_CASES }.children.firstOrNull { !it.checked && it.children.any { child -> child.id == id } } else null
        if (unchecked != null) return DossierOutlines(input.copy(selection = check(unchecked.id, true)), model).check(id, true)
        val after = if (before.any { part -> part.id == Ids.USE_CASES && part.children.any { it.id == id } }) {
            // Only what the preset changes with this use case: what was checked or unchecked by hand elsewhere stays.
            val now = before.chosen()
            val old = checks(preset(now))
            val new = checks(preset(if (checked) now + id else now - id))
            before.map {
                it.updateNotFull { node ->
                    when {
                        node.id == id -> node.copy(checked = checked, new = false, stale = node.kind == MISSING)
                        node.kind == MISSING -> node.copy(stale = true)
                        node.kind == TERM || old[node.id] == new[node.id] -> node
                        // One that someone had checked before stays set by hand.
                        node.checked == (new[node.id] == true) -> node
                        else -> node.copy(checked = new[node.id] == true, byHand = false)
                    }
                }
            }
        } else {
            before.map { it.check(id, checked) }
        }
        return selected(after.follow(before.elements()))
    }

    fun full(id: String, full: Boolean): DossierSelection {
        val preset = checks(preset(outline.parts.chosen()))
        val parts = outline.parts.map { part ->
            val target = part.children.firstOrNull { it.id == id && part.id == Ids.BLUEPRINTS } ?: return@map part
            val changed = target.update { node ->
                when {
                    // What stays checked only because the blueprint was full is a choice from now on. Of an absent one the preset is not known.
                    !full -> if (if (node.kind == MISSING) target.full && node.checked else node.checked != preset[node.id]) node.copy(byHand = true) else node
                    // The whole blueprint may be absent, or only an element of one that is there.
                    node.kind == MISSING && target.kind != MISSING -> node.copy(stale = true, byHand = false)
                    else -> node.setByHand(true).copy(stale = node.kind == MISSING)
                }.copy(new = false)
            }.copy(full = full)
            part.copy(checked = part.checked || full, children = part.children.map { if (it.id == id) changed else it })
        }
        return selected(parts.follow(outline.parts.elements()))
    }

    /**
     * The checks of [preset] for what nobody set by hand, and its order unless someone made another. Of a client that does not say what
     * was set by hand, it is what differs from the present preset; that is not known while a source is absent.
     */
    fun withPreset(preset: DossierPreset): DossierSelection {
        if (selection.items == null) return selection.copy(preset = preset)
        val before = outline.parts
        val now = preset(before.chosen())
        val old = checks(now)
        val next = preset(before.chosen(), preset)
        val new = checks(next)
        val complete = before.none { it.hasMissing() }
        val parts = before.map {
            it.updateNotFull { node ->
                when {
                    node.kind == MISSING -> node.copy(stale = true)
                    node.new || node.kind == TERM || node.kind == USE_CASE -> node
                    node.byHand || complete && node.checked != old[node.id] -> node.copy(byHand = true)
                    else -> node.copy(checked = new[node.id] == true)
                }
            }
        }
        val known = before.filter { !it.new && it.kind != MISSING }.map { it.id }
        val ordered = selection.ordered || known != now.map { it.id }.filter { it in known }
        val order = next.map { it.id }
        // The lifecycles are in one of the presets only: they go after the part that is before them there.
        val own = parts.filter { it.id != Ids.LIFECYCLES || it.id in order }.toMutableList()
        next.firstOrNull { part -> part.id == Ids.LIFECYCLES && own.none { it.id == part.id } }?.let { part ->
            val above = order.take(order.indexOf(part.id))
            own.add(own.indexOfLast { it.id == above.last() } + 1, part)
        }
        val sorted = if (ordered) own else own.sortedBy { part -> order.indexOf(part.id).let { if (it < 0) order.size else it } }
        return selected(sorted.follow(before.elements(), preset)).copy(preset = preset, ordered = ordered)
    }

    private fun selected(parts: List<DossierNode>): DossierSelection = selection.copy(items = DossierOutline(parts, emptyList()).marked())

    /** With the checks of the preset wherever nobody set one by hand. */
    private fun List<DossierNode>.asPreset(): List<DossierNode> {
        val checks = checks(preset(chosen()))
        val parts = map {
            it.updateNotFull { node -> if (node.byHand || node.new || node.kind == TERM || node.kind == USE_CASE || node.kind == MISSING) node else node.copy(checked = checks[node.id] == true) }
        }
        val elements = parts.elements()
        return parts.map { part -> part.update { node -> if (node.kind != TERM || node.byHand || node.new) node else node.copy(checked = terms.getValue(node.id).isIn(elements)) } }
    }

    /** The use cases that are checked. */
    private fun List<DossierNode>.chosen(): Set<String> = flatMap { it.children }.filter { it.kind == USE_CASE && it.checked }.map { it.id }.toSet()

    // ---- the preset --------------------------------------------------------------------------

    /** The tree of the preset when only [chosen] use cases are checked; null is all of them. */
    private fun preset(chosen: Set<String>?, preset: DossierPreset = selection.preset): List<DossierNode> {
        val architects = preset == DossierPreset.ARCHITECTS
        val reached: Set<String> = when {
            // The dossier of a project is the whole spec: only what belongs to an unchecked use case, and to no other, is left out.
            model.ofProject -> {
                val (shown, hidden) = model.reach.entries.partition { chosen == null || it.key in chosen }
                story.toSet() + model.contexts.flatMap { it.allIds } - (hidden.flatMap { it.value }.toSet() - shown.flatMap { it.value }.toSet())
            }
            model.useCases.isNotEmpty() -> model.reach.filterKeys { chosen == null || it in chosen }.values.flatten().toSet()
            model.flows.isNotEmpty() -> story.toSet()
            else -> model.contexts.flatMap { it.allIds }.toSet()
        }
        fun node(id: String, kind: DossierNodeKind, title: String, checked: Boolean = id in reached, children: List<DossierNode> = emptyList()) =
            DossierNode(id, kind, title, checked, usedBy = usedBy[id].orEmpty(), children = children)

        fun part(id: String, title: String, checked: Boolean, children: List<DossierNode>) = DossierNode(id, PART, title, checked, children = children)

        val useCases = part(Ids.USE_CASES, "Use cases", true, model.useCases.map { useCase ->
            val id = useCase.source.path
            val diagrams = useCase.links.flatMap(model::eventModelParts).distinctBy { it.id }.map { DossierNode(Ids.eventModel(id, it.id), EVENT_MODEL, it.title ?: model.fileName(it.id.substringBefore('#')), true) }
            DossierNode(id, USE_CASE, useCase.title, chosen == null || id in chosen, children = diagrams)
        })
        val iteration = model.iteration?.let { iteration ->
            part(Ids.ITERATION, "Iteration ${iteration.title}", true, listOfNotNull(
                iteration.goal?.let { DossierNode(iteration.source.path + Ids.GOAL, BLOCK, "Goal", true) },
                if (iteration.leftOut.isEmpty()) null else DossierNode(iteration.source.path + Ids.LEFT_OUT, BLOCK, "Left out", true),
            ))
        }
        val guarantees = model.contract?.let { contract -> part(Ids.GUARANTEES, "Guarantees", true, contract.guarantees.map { DossierNode(it.id, GUARANTEE, it.title, true) }) }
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
            val entities = context.entities.associateBy { context.entityId(it.name) }
            val children = listOfNotNull(
                DossierNode("${context.id}#apis", BLOCK, "APIs", true),
                group("aggregates", "Aggregates", inStory(aggregates.keys).map { id ->
                    val name = aggregates.getValue(id).name
                    node(id, AGGREGATE, name, children = listOfNotNull(
                        DossierNode(id + Ids.CLASSES, BLOCK, "Class diagram", architects && context.isReadable(aggregates.getValue(id).root)).takeIf { name in context.classDiagrams },
                        DossierNode(id + Ids.STATES, BLOCK, "Lifecycle diagram", true).takeIf { name in context.lifecycles },
                    ))
                }),
                if (entities.isEmpty()) null else group("entities", "Entities", inStory(entities.keys).map { node(it, ENTITY, entities.getValue(it).name) }),
                group("commands", "Commands", inStory(commands.keys).map { id -> commands.getValue(id).let { node(id, COMMAND, "${it.owner}.${it.name}", children = listOfNotNull(
                    DossierNode(id + Ids.CLASSES, BLOCK, "Class diagram", architects && context.isReadable(it.parameter, it.returnType)).takeIf { _ -> context.domain.services.any { s -> s.name == it.owner } },
                )) } }),
                group("events", "Events", inStory(events.keys).map { node(it, EVENT, events.getValue(it).name) }),
                // The order of the rules is the one their author gave.
                group("rules", "Rules", rules.keys.map { id -> rules.getValue(id).let { node(id, RULE, ruleKey(it.aggregate, it.name)) } }),
            )
            val users = context.allIds.flatMap { usedBy[it].orEmpty() }.distinct().let { all -> model.useCases.map { it.source.path }.filter { it in all } }
            return DossierNode(context.id, BLUEPRINT, context.title, architects && context.allIds.any { it in reached }, usedBy = users, children = children)
        }
        val contexts = story.mapNotNull { model.contextOf(it) }.distinct().let { it + (model.contexts - it.toSet()) }
        val blueprints = part(Ids.BLUEPRINTS, "Blueprints", true, contexts.map(::blueprint))
        val lifecycles = part(Ids.LIFECYCLES, "Lifecycles", true, contexts.flatMap { context ->
            val aggregates = context.aggregates.filter { it.name in context.lifecycles }.associateBy(context::aggregateId)
            inStory(aggregates.keys).map { id -> DossierNode(Ids.lifecycle(id), AGGREGATE, aggregates.getValue(id).name, id in reached, usedBy = usedBy[id].orEmpty()) }
        })
        val adrs = part(Ids.ADRS, "Architecture decisions", architects, model.adrs.map { DossierNode(it.path, DossierNodeKind.ADR, heading(it.content) ?: it.path, true) })
        val elements = listOf(blueprints).elements(preset)
        val glossary = part(Ids.GLOSSARY, "Glossary", true, terms.values.map { t -> DossierNode(t.id, TERM, t.title, t.isIn(elements), usedBy = t.elements.flatMap { usedBy[it].orEmpty() }.distinct()) })
        // For architects each lifecycle is with its aggregate (spec:flows/dossier#dos-r33).
        return listOfNotNull(iteration, useCases, guarantees) + if (architects) listOf(flows, blueprints, adrs, glossary) else listOf(glossary, flows, lifecycles, blueprints, adrs)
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

    /**
     * The saved [items] of the glossary by the ids of now: a word that the models have since then is the term of its element. It stays
     * as it was, whatever that element is.
     */
    private fun nowInTheModels(items: List<DossierItem>): List<DossierItem> {
        val ids = items.map { it.id }.toSet()
        return items.mapNotNull { item ->
            val term = if (item.id in terms) null else terms.values.firstOrNull { it.word == item.id }
            if (term == null) item else item.copy(id = term.id, byHand = true).takeIf { term.id !in ids }
        }
    }

    /** The glossary for these parts: a term that was as its elements [before] is as they are now, and one that was not was set by hand. */
    private fun List<DossierNode>.follow(before: Set<String>, preset: DossierPreset = selection.preset): List<DossierNode> {
        val now = elements(preset)
        fun change(node: DossierNode): DossierNode {
            val term = terms[node.id].takeIf { node.kind == TERM } ?: return node.copy(children = node.children.map(::change))
            return if (!node.byHand && (node.new || node.checked == term.isIn(before))) node.copy(checked = term.isIn(now)) else node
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
        val kept = known.mapNotNull { item ->
            val node = byId[item.id]
            if (node == null) {
                if (item.new) return@mapNotNull null
                if (item.checked && shown) problems += DossierProblem(DossierSeverity.WARNING, DossierProblemKind.VANISHED, "it was in the dossier and no longer exists", item = item.id)
                return@mapNotNull missing(item)
            }
            if (item.stale) back = true
            // Saved before its diagrams could be chosen: they are the ones of the preset.
            val children = if (node.kind in WITH_DIAGRAMS && item.items.isEmpty()) node.children.map { if (full || item.full) it.copy(checked = true, byHand = true) else it }
                else merge(node.children, item.items, full || item.full, shown && item.checked)
            node.copy(checked = item.checked || full && item.stale && !item.byHand, full = item.full && node.kind == BLUEPRINT, new = item.new, byHand = item.byHand, children = children)
        }
        val ids = known.map { it.id }.toSet()
        // Inside a new flow or blueprint the checks of the preset stay: they wait for someone to check it.
        return kept + nodes.filter { it.id !in ids }.map { node -> if (full) node.update { it.copy(checked = true, new = true, byHand = true) } else node.copy(checked = false, new = true) }
    }

    private fun missing(item: DossierItem): DossierNode =
        DossierNode(item.id, MISSING, item.id.substringAfterLast('/'), item.checked, full = item.full, children = item.items.map(::missing), byHand = item.byHand, stale = item.stale)

    private fun DossierNode.update(change: (DossierNode) -> DossierNode): DossierNode = change(this).let { it.copy(children = it.children.map { c -> c.update(change) }) }

    private fun DossierNode.updateFound(change: (DossierNode) -> DossierNode): DossierNode = update { if (it.kind == MISSING) it else change(it) }

    /** As [update], but a full blueprint keeps everything it has. */
    private fun DossierNode.updateNotFull(change: (DossierNode) -> DossierNode): DossierNode =
        if (full) this else change(this).let { it.copy(children = it.children.map { c -> c.updateNotFull(change) }) }

    private fun DossierNode.setByHand(value: Boolean): DossierNode = copy(checked = value, byHand = byHand || checked != value)

    /** Sets the node [id]; checking it also checks what is above it, and everything inside when nothing there is checked. */
    private fun DossierNode.check(id: String, value: Boolean): DossierNode {
        if (this.id == id) {
            val fill = value && kind !in WITH_DIAGRAMS && children.isNotEmpty() && children.none { it.anyLeafChecked() }
            return (if (fill) updateFound { it.setByHand(true) } else this).update { it.copy(new = false) }.copy(checked = value, byHand = true, stale = stale || kind == MISSING)
        }
        val changed = children.map { it.check(id, value) }
        if (children.none { it.contains(id) }) return this
        return (if (value) setByHand(true).copy(new = false) else this).copy(children = changed)
    }

    private fun DossierNode.contains(id: String): Boolean = this.id == id || children.any { it.contains(id) }

    private fun DossierNode.hasMissing(): Boolean = kind == MISSING || children.any { it.hasMissing() }

    private fun DossierNode.anyLeafChecked(): Boolean = if (children.isEmpty() || kind in WITH_DIAGRAMS) checked && kind != MISSING && !id.endsWith("#apis") else children.any { it.anyLeafChecked() }

    private fun checks(nodes: List<DossierNode>): Map<String, Boolean> {
        val result = mutableMapOf<String, Boolean>()
        fun visit(node: DossierNode) { result[node.id] = node.checked; node.children.forEach(::visit) }
        nodes.forEach(::visit)
        return result
    }

    /**
     * With the use cases that the project has since the selection was saved, and the flows of one without use cases
     * (spec:flows/dossier#dos-r30).
     */
    private fun withTheProject(): DossierOutlines {
        if (!model.ofProject || selection.items == null) return this
        fun DossierOutlines.withNew(ids: Collection<String>) = ids.fold(this) { outlines, id -> DossierOutlines(input.copy(selection = outlines.check(id, true)), model) }
        fun DossierOutlines.new(kind: DossierNodeKind) = outline.parts.flatMap { it.children }.filter { it.new && !it.checked && it.kind == kind }.map { it.id }
        val withUseCases = withNew(new(USE_CASE))
        return if (model.useCases.isEmpty()) withUseCases.withNew(withUseCases.new(FLOW)) else withUseCases
    }

    /**
     * With what the iteration has since the selection was saved: the choice is made in its file, so that is not left to be checked
     * (spec:flows/dossier#dos-r30). Its parts go where the preset has them.
     */
    private fun withTheIteration(): DossierOutlines {
        if (model.iteration == null || selection.items == null) return this
        val order = preset(null).map { it.id }
        val new = outline.parts.filter { it.new && (it.id == Ids.ITERATION || it.id == Ids.GUARANTEES) }
        val items = outline.parts.flatMap { it.children }.filter { it.new && (it.kind == USE_CASE || it.kind == GUARANTEE || it.kind == BLOCK) } + new
        if (items.isEmpty()) return this
        val checked = items.fold(this) { outlines, item -> DossierOutlines(input.copy(selection = outlines.check(item.id, true)), model) }
        if (new.isEmpty()) return checked
        val moved = checked.outline.parts.toMutableList()
        for (id in order) if (new.any { it.id == id }) {
            val part = moved.removeAt(moved.indexOfFirst { it.id == id })
            val before = order.take(order.indexOf(id)).lastOrNull { one -> moved.any { it.id == one } }
            moved.add(moved.indexOfFirst { it.id == before } + 1, part)
        }
        return DossierOutlines(input.copy(selection = selected(moved)), model)
    }

    companion object {
        fun of(input: DossierInput, model: DossierModel = modelOf(input)): DossierOutlines = DossierOutlines(input, model).withTheIteration().withTheProject()

        private fun modelOf(input: DossierInput) = DossierModel(input.sources, input.base, input.since, input.selection.from, input.selection.files, input.root)

        /** What is in the document also without the diagrams inside it. */
        private val WITH_DIAGRAMS = setOf(USE_CASE, AGGREGATE, COMMAND)
        private val STAKEHOLDER_BLOCKS = setOf("steps", "ends", "rules")
        private val ARCHITECT_BLOCKS = setOf("happyPath", "alternativePaths", "ends", "systems", "rules")

        /** The first `# ` heading of a Markdown file. */
        fun heading(text: String): String? = markdownText(text).firstOrNull { it.startsWith("# ") }?.drop(2)?.trim()?.ifEmpty { null }
    }
}
