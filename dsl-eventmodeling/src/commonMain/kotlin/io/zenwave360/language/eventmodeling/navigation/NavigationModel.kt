package io.zenwave360.language.eventmodeling.navigation

import io.zenwave360.language.eventmodeling.lint.Modules
import io.zenwave360.language.eventmodeling.lint.Paths
import io.zenwave360.language.eventmodeling.lint.SeenBefore
import io.zenwave360.language.eventmodeling.lint.ZdlBlocks
import io.zenwave360.language.eventmodeling.model.EventModel
import io.zenwave360.language.eventmodeling.model.EventModelBlock
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Command
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Event
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Trigger
import io.zenwave360.language.eventmodeling.model.EventModelBlock.View
import io.zenwave360.language.eventmodeling.model.EventModelFlow
import io.zenwave360.language.eventmodeling.model.EventModelGraph
import io.zenwave360.language.eventmodeling.model.EventModelSlice
import io.zenwave360.language.eventmodeling.model.EventModelTriggerKind
import io.zenwave360.language.eventmodeling.model.ZdlReference

/** Two files may have a journey with the same name. */
internal data class Journey(val file: String, val name: String)

/**
 * A slice in a timeline. Only the flows join one with another (spec:flows/navigation-map#nav-r4). [previous] is the one before in the
 * timeline, maybe of another journey. The timeline [isWritten] when the author says what goes after what.
 * It [startsAgain] when it does not go on from the one before.
 */
internal class Stretch(val model: NavigationModel, val journey: Journey, val blocks: List<EventModelBlock>, val previous: Stretch?, val isWritten: Boolean, val startsAgain: Boolean) {
    var next: Stretch? = null
        private set

    init {
        previous?.next = this
    }

    val lastPerson: Trigger? get() = blocks.lastOrNull { it.isPerson } as Trigger?

    /** The views written in a row at its start, or at its end. */
    val firstViews: List<View> get() = blocks.takeWhile { it is View }.filterIsInstance<View>()
    val lastViews: List<View> get() = blocks.takeLastWhile { it is View }.filterIsInstance<View>()

    /** Whether there are only events after [event]. */
    fun endsIn(event: Event): Boolean = event in blocks.takeLastWhile { it is Event }
}

/**
 * An event model of the folder without what has no name yet, its blocks in the ZDLs, and its journeys. Its sketches are there only
 * [withSketches].
 */
internal class NavigationModel(source: EventModel, val references: Map<String, ZdlReference>, modules: Modules, withSketches: Boolean = false) {
    private val model = source.copy(
        slices = source.slices.filter { withSketches || !it.isSketch }.map(::named),
        timelines = source.timelines.map { timeline ->
            timeline.copy(entries = timeline.entries.filter { withSketches || it.slice?.isSketch != true }.map { it.copy(slice = it.slice?.let(::named)) })
        },
    )
    private val graph = EventModelGraph(model)
    val blocks = ZdlBlocks(model, references, modules)
    val file: String get() = model.file

    /** What a person has seen before each command, by its id: one for each timeline where it is. [written] is as in [SeenBefore]. */
    fun seenBefore(written: (View) -> SeenBefore.Shown?): Map<String, List<SeenBefore.Data>> = buildMap<String, MutableList<SeenBefore.Data>> {
        SeenBefore(model, graph, blocks, written).forEachAsked { command, seen -> getOrPut(command.id) { mutableListOf() } += seen }
    }

    /**
     * The journeys (spec:flows/navigation-map#nav-r3): the tasks of the slices, or else the timelines. One without name has that of its file.
     */
    val stretches: List<Stretch> = model.allTimelines.flatMap { timeline ->
        var previous: Stretch? = null
        timeline.entries.mapNotNull { it.slice }.map { slice ->
            val journey = Journey(file, slice.task ?: timeline.name ?: Paths.name(file).substringBefore('.'))
            Stretch(this, journey, slice.blocks, previous, isWritten = timeline.name != null, startsAgain = slice.startsAgain).also { previous = it }
        }
    }

    /** The views written in a row with each one, by its id. */
    private val rows: Map<String, List<View>> = buildMap {
        model.slices.forEach { slice ->
            var row = mutableListOf<View>()
            slice.blocks.forEach { block ->
                if (block is View) put(block.id, row.also { it += block }) else if (row.isNotEmpty()) row = mutableListOf()
            }
        }
    }

    fun rowOf(view: View): List<View> = rows.getValue(view.id)

    fun flowsFrom(block: EventModelBlock): List<Pair<EventModelFlow, EventModelBlock>> = graph.flowsFrom(block)

    fun after(block: EventModelBlock): List<EventModelBlock> = graph.flowsFrom(block).map { it.second }

    fun before(block: EventModelBlock): List<EventModelBlock> = graph.flowsTo(block).map { it.second }

    private fun named(slice: EventModelSlice) = slice.copy(blocks = slice.blocks.filter { Names.id(it.name).isNotEmpty() })

    fun isAskedByPerson(command: Command): Boolean = before(command).any { it.isPerson }

    /** The commands that a view comes back from without an event. */
    fun answeredBy(view: View): List<Command> = before(view).filterIsInstance<Command>()

    /** Whether a view is what a command returns, null when nothing says it (spec:flows/navigation-map#nav-r18). */
    fun isResponse(view: View): Boolean? = when {
        view.id in blocks.responses -> true
        view.id in blocks.methods -> false
        // without a ZDL only its name says it, and other formats write any view like that
        answeredBy(view).isNotEmpty() -> (references[view.id]?.name ?: view.name).first().isUpperCase()
        else -> null
    }

    /** Whether a view goes only to processes or to other systems. */
    fun isForNobody(view: View): Boolean = after(view).let { next -> next.isNotEmpty() && next.none { it.isPerson } }
}

internal val EventModelBlock.isPerson: Boolean get() = this is Trigger && kind == EventModelTriggerKind.PERSON
