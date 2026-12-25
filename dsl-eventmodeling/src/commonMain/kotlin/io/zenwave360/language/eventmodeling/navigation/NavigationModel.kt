package io.zenwave360.language.eventmodeling.navigation

import io.zenwave360.language.eventmodeling.lint.Modules
import io.zenwave360.language.eventmodeling.lint.Paths
import io.zenwave360.language.eventmodeling.lint.SeenBefore
import io.zenwave360.language.eventmodeling.lint.ZdlBlocks
import io.zenwave360.language.eventmodeling.model.EventModel
import io.zenwave360.language.eventmodeling.model.EventModelBlock
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Command
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Trigger
import io.zenwave360.language.eventmodeling.model.EventModelBlock.View
import io.zenwave360.language.eventmodeling.model.EventModelFlow
import io.zenwave360.language.eventmodeling.model.EventModelGraph
import io.zenwave360.language.eventmodeling.model.EventModelTriggerKind
import io.zenwave360.language.eventmodeling.model.ZdlReference

/** Two files may have a journey with the same name. */
internal data class Journey(val file: String, val name: String)

/** Some blocks of one journey, in the order of its timeline. [previous] are the ones before them in it, of another journey. */
internal class Stretch(val model: NavigationModel, val journey: Journey, val blocks: List<EventModelBlock>, val previous: Stretch?) {
    private val positions = blocks.withIndex().associate { (at, block) -> block.id to at }

    fun positionOf(block: EventModelBlock): Int? = positions[block.id]

    fun viewsBefore(at: Int): List<View> = blocks.subList(0, at).takeLastWhile { it is View }.filterIsInstance<View>()

    fun viewsFrom(at: Int): List<View> = blocks.subList(at, blocks.size).takeWhile { it is View }.filterIsInstance<View>()
}

/** An event model of the folder without its sketches, its blocks in the ZDLs, and its journeys. */
internal class NavigationModel(source: EventModel, val references: Map<String, ZdlReference>, modules: Modules) {
    private val model = source.copy(
        slices = source.slices.filterNot { it.isSketch },
        timelines = source.timelines.map { timeline -> timeline.copy(entries = timeline.entries.filterNot { it.slice?.isSketch == true }) },
    )
    private val graph = EventModelGraph(model)
    val blocks = ZdlBlocks(model, references, modules)
    val file: String get() = model.file

    /** What a person has seen before each command, by its id: one for each timeline where it is. */
    val seenBefore: Map<String, List<SeenBefore.Data>> = buildMap<String, MutableList<SeenBefore.Data>> {
        SeenBefore(model, graph, blocks).forEachAsked { command, seen -> getOrPut(command.id) { mutableListOf() } += seen }
    }

    /**
     * The journeys (spec:flows/navigation-map#nav-r3): the tasks of the slices, or else the timelines. One without name has that of its file.
     */
    val stretches: List<Stretch> = model.allTimelines.flatMap { timeline ->
        val parts = mutableListOf<Pair<Journey, MutableList<EventModelBlock>>>()
        timeline.entries.mapNotNull { it.slice }.forEach { slice ->
            val journey = Journey(file, slice.task ?: timeline.name ?: Paths.name(file).substringBefore('.'))
            if (parts.lastOrNull()?.first != journey) parts += journey to mutableListOf()
            parts.last().second += slice.blocks
        }
        var previous: Stretch? = null
        parts.map { (journey, blocks) -> Stretch(this, journey, blocks, previous).also { previous = it } }
    }

    fun flowsFrom(block: EventModelBlock): List<Pair<EventModelFlow, EventModelBlock>> = graph.flowsFrom(block)

    fun after(block: EventModelBlock): List<EventModelBlock> = graph.flowsFrom(block).map { it.second }

    fun before(block: EventModelBlock): List<EventModelBlock> = graph.flowsTo(block).map { it.second }

    fun isAskedByPerson(command: Command): Boolean = before(command).any { it.isPerson }

    /** Whether a view goes only to processes or to other systems. */
    fun isForNobody(view: View): Boolean = after(view).let { next -> next.isNotEmpty() && next.none { it.isPerson } }
}

internal val EventModelBlock.isPerson: Boolean get() = this is Trigger && kind == EventModelTriggerKind.PERSON
