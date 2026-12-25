package io.zenwave360.language.eventmodeling.lint

import io.zenwave360.language.eventmodeling.model.EventModel
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Command
import io.zenwave360.language.eventmodeling.model.EventModelBlock.View
import io.zenwave360.language.eventmodeling.model.EventModelGraph
import io.zenwave360.language.eventmodeling.model.EventModelPattern
import io.zenwave360.language.zdl.ZdlInputField
import io.zenwave360.language.zdl.ZdlMethod
import io.zenwave360.language.zdl.ZdlShownData

/**
 * What a person has seen when asking for a command: the views of the earlier slices of the timeline, and those that lead to it by
 * the flows (spec:flows/event-modeling#em-r9).
 */
internal class SeenBefore(private val model: EventModel, private val graph: EventModelGraph, private val blocks: ZdlBlocks) {
    private val shownBy = mutableMapOf<CommandRef, ZdlShownData>()

    /** The data that some views show. A view with an error, or without a ZDL, may show anything. */
    class Data(private val shown: List<ZdlShownData>, private val isPartial: Boolean) {

        /** Whether [field] of the input of [method] is there; null when it is not known. */
        fun has(field: ZdlInputField, method: ZdlMethod): Boolean? =
            if (shown.any { it.shows(field.name, method.idOf) }) true else if (isPartial) null else false
    }

    /** Each command that a person asks for, once for each timeline where it is. */
    fun forEachAsked(visit: (Command, Data) -> Unit) {
        model.allTimelines.forEach { timeline ->
            // by what they are in the ZDLs: a long timeline shows the same few views again and again
            val seen = linkedSetOf<CommandRef?>()
            timeline.entries.mapNotNull { it.slice }.forEach { slice ->
                // the commands of one screen have the same views
                val leading = mutableMapOf<Set<String>, List<CommandRef?>>()
                slice.blocks.filterIsInstance<Command>().filter { graph.patternOf(it) == EventModelPattern.STATE_CHANGE }.forEach { command ->
                    val from = graph.flowsTo(command).map { (_, block) -> block.id }.toSet()
                    visit(command, data(seen + leading.getOrPut(from) { graph.viewsLeadingTo(command, slice).map { blocks.methods[it.id]?.ref }.distinct() }))
                }
                seen += slice.blocks.filterIsInstance<View>().map { blocks.methods[it.id]?.ref }
            }
        }
    }

    private fun data(views: Set<CommandRef?>): Data {
        val shown = views.map { ref -> ref?.let(::shownBy)?.takeIf { it.complete } }
        return Data(shown.filterNotNull(), isPartial = null in shown)
    }

    private fun shownBy(view: CommandRef): ZdlShownData? = shownBy.getOrPut(view) { view.module.zdl?.method(view.service!!, view.name)?.shown ?: return null }
}
