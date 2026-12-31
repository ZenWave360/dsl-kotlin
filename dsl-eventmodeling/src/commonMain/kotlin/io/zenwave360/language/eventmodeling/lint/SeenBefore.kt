package io.zenwave360.language.eventmodeling.lint

import io.zenwave360.language.eventmodeling.model.EventModel
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Command
import io.zenwave360.language.eventmodeling.model.EventModelBlock.View
import io.zenwave360.language.eventmodeling.model.EventModelGraph
import io.zenwave360.language.eventmodeling.model.EventModelPattern
import io.zenwave360.language.zdl.ZdlShownData

/**
 * What a person has seen when asking for a command: the views of the earlier slices of the timeline, and those that lead to it by
 * the flows (spec:flows/event-modeling#em-r9). [written] says what a view that is in no ZDL shows, the same object for the same one.
 */
internal class SeenBefore(
    private val model: EventModel, private val graph: EventModelGraph, private val blocks: ZdlBlocks, private val written: (View) -> Shown? = { null },
) {
    private val shownBy = mutableMapOf<CommandRef, Shown?>()
    private val shownByType = mutableMapOf<Pair<Module, String>, Shown?>()

    /** What a view shows: all of it when it [isWhole]. Without a ZDL it has [looseIds]: nobody knows what its ids are of. */
    class Shown(val data: ZdlShownData, val isWhole: Boolean = true, val looseIds: Boolean = false)

    /** The data that some views show. One that is null, with an error or without a ZDL, may show anything. */
    class Data(private val views: Collection<Shown?>) {

        /** Whether the field [name] of an input is there, an `id` of the entity [idOf]; null when it is not known. */
        fun has(name: String, idOf: String?): Boolean? = when {
            views.any { it != null && it.data.shows(name, idOf) } -> true
            views.any { it == null || !it.isWhole || (it.looseIds && isId(name) && it.data.fields.any(::isId)) } -> null
            else -> false
        }

        private fun isId(name: String) = name == "id" || name.endsWith("Id") || name.endsWith("Ids")
    }

    /** Each command that a person asks for, once for each timeline where it is. */
    fun forEachAsked(visit: (Command, Data) -> Unit) {
        model.allTimelines.forEach { timeline ->
            // by what they are in the ZDLs: a long timeline shows the same few views again and again
            val seen = linkedSetOf<Shown?>()
            timeline.entries.mapNotNull { it.slice }.forEach { slice ->
                // the commands of one screen have the same views
                val leading = mutableMapOf<Set<String>, List<Shown?>>()
                slice.blocks.filterIsInstance<Command>().filter { graph.patternOf(it) == EventModelPattern.STATE_CHANGE }.forEach { command ->
                    val from = graph.flowsTo(command).map { (_, block) -> block.id }.toSet()
                    visit(command, Data(seen + leading.getOrPut(from) { graph.viewsLeadingTo(command, slice).map(::shownBy).distinct() }))
                }
                seen += slice.blocks.filterIsInstance<View>().map(::shownBy)
            }
        }
    }

    private fun shownBy(view: View): Shown? {
        blocks.responses[view.id]?.let { return shownByType.getOrPut(it.module to it.type) { it.zdl.shownBy(it.type).takeIf { data -> data.complete }?.let(::Shown) } }
        val method = blocks.methods[view.id] ?: return written(view)
        return shownBy.getOrPut(method.ref) { method.zdl.shown.takeIf { it.complete }?.let(::Shown) }
    }
}
