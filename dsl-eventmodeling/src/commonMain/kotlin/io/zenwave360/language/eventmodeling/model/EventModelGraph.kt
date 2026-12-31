package io.zenwave360.language.eventmodeling.model

import io.zenwave360.language.eventmodeling.model.EventModelBlock.Command
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Event
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Trigger
import io.zenwave360.language.eventmodeling.model.EventModelBlock.View

/** The patterns of Event Modeling (spec:flows/event-modeling#em-r14). */
enum class EventModelPattern { STATE_CHANGE, STATE_VIEW, AUTOMATION, TRANSLATION }

/** The blocks of a model followed by their flows, whatever their slices and their order in them. */
class EventModelGraph(model: EventModel) {
    private val blocks = model.blocks.associateBy { it.id }
    private val incoming = model.flows.groupBy { it.to }
    private val outgoing = model.flows.groupBy { it.from }

    fun flowsTo(block: EventModelBlock): List<Pair<EventModelFlow, EventModelBlock>> =
        incoming[block.id].orEmpty().mapNotNull { flow -> blocks[flow.from]?.let { flow to it } }

    fun flowsFrom(block: EventModelBlock): List<Pair<EventModelFlow, EventModelBlock>> =
        outgoing[block.id].orEmpty().mapNotNull { flow -> blocks[flow.to]?.let { flow to it } }

    private fun before(block: EventModelBlock): List<EventModelBlock> = flowsTo(block).map { it.second }

    /** The events that go to a command, by themselves or through an automation, each with the flow that leaves it. */
    fun eventsTo(command: Command): List<Pair<EventModelFlow, Event>> =
        flowsTo(command).flatMap { (flow, block) -> if (block is Trigger && block.kind == EventModelTriggerKind.AUTOMATION) flowsTo(block) else listOf(flow to block) }
            .mapNotNull { (flow, block) -> (block as? Event)?.let { flow to it } }

    /** The commands that [view] comes back from, by themselves or through their events (spec:flows/event-modeling#em-r21). */
    fun commandsBefore(view: View): List<Command> =
        before(view).flatMap { if (it is Event) before(it) else listOf(it) }.filterIsInstance<Command>().distinctBy { it.id }

    /** The views of [slice] that lead to [block], one of its blocks, through any number of flows in the slice. */
    fun viewsLeadingTo(block: EventModelBlock, slice: EventModelSlice): List<View> {
        val own = slice.blocks.map { it.id }.toSet()
        val visited = linkedMapOf<String, EventModelBlock>()
        val pending = ArrayDeque(before(block).filter { it.id in own })
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            if (visited.put(next.id, next) == null) pending += before(next).filter { it.id in own }
        }
        return visited.values.filterIsInstance<View>()
    }

    /** The pattern that a command or a view is the centre of; null when no flow says it. A person who asks for a command wins. */
    fun patternOf(block: EventModelBlock): EventModelPattern? = when (block) {
        is Command -> {
            val triggers = before(block).filterIsInstance<Trigger>().map { it.kind }
            val events = eventsTo(block)
            when {
                EventModelTriggerKind.PERSON in triggers -> EventModelPattern.STATE_CHANGE
                EventModelTriggerKind.EXTERNAL in triggers || events.any { it.second.external == true } -> EventModelPattern.TRANSLATION
                triggers.isNotEmpty() || events.isNotEmpty() -> EventModelPattern.AUTOMATION
                else -> null
            }
        }
        is View -> if (before(block).any { it is Event }) EventModelPattern.STATE_VIEW else null
        else -> null
    }
}
