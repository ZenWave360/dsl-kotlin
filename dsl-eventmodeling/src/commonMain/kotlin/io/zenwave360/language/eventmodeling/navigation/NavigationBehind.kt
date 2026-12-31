package io.zenwave360.language.eventmodeling.navigation

import io.zenwave360.language.eventmodeling.lint.EventRef
import io.zenwave360.language.eventmodeling.model.EventModelBlock
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Command
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Event
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Trigger
import io.zenwave360.language.eventmodeling.model.EventModelBlock.View

/** What is behind the screens: the commands, the events, and the arrows between them and the views (spec:flows/navigation-map#nav-r20). */
internal class NavigationBehind(models: List<NavigationModel>, private val zdls: NavigationZdls) {

    private class Published(val module: String?, val name: String, val ref: EventRef?) {
        val written = mutableListOf<Event>()
        val sources = linkedSetOf<NavigationPlace>()
        val publishers = linkedSetOf<Operation>()
    }

    private val published = linkedMapOf<String, Published>()

    /** With their places, in the order of the event models. */
    val commands: Map<Operation, Set<NavigationPlace>>
    val flows: List<NavigationFlow>

    init {
        val commands = linkedMapOf<Operation, LinkedHashSet<NavigationPlace>>()
        val flows = linkedSetOf<NavigationFlow>()
        models.forEach { model ->
            val blocks = model.stretches.flatMap { it.blocks }.distinctBy { it.id }
            blocks.forEach { block ->
                if (block is Command) commands.getOrPut(zdls.operation(model, block, block.context)) { linkedSetOf() } += place(block.place)
                if (block is Event) published.getOrPut(zdls.event(model, block)) { Published(zdls.moduleOf(model, block), model.references[block.id]?.name ?: block.name, model.blocks.events[block.id]) }
                    .let { it.written += block; it.sources += place(block.place) }
            }
            blocks.forEach { block ->
                flows += flowsFrom(model, block)
                if (block is Command) model.publishedBy(block, zdls).forEach { published[zdls.event(model, it)]?.publishers?.add(zdls.operation(model, block, block.context)) }
            }
        }
        this.commands = commands
        this.flows = flows.toList()
    }

    val events: List<NavigationEvent> = published.map { (id, event) ->
        val written = event.written.mapNotNull { it.fields }
        val fields = event.ref?.let(zdls::fieldsOf) ?: WrittenFields(written).toFields()
        val fieldsFrom = if (event.ref != null) NavigationFieldsFrom.ZDL else if (written.isNotEmpty()) NavigationFieldsFrom.MODEL else null
        NavigationEvent(
            id, event.module, event.name, Names.title(event.name), event.ref?.let(zdls::descriptionOf), event.ref != null, fieldsFrom, fields,
            event.ref?.let(zdls::reactionsTo).orEmpty(), event.sources.toList(), event.ref?.let(zdls::placeOf), event.ref?.let(zdls::diagramOf),
            isFailure = event.publishers.isNotEmpty() && event.publishers.all { it.isFailure(event.name) },
        )
    }

    private fun flowsFrom(model: NavigationModel, block: EventModelBlock): List<NavigationFlow> = when (block) {
        is Command -> model.publishedBy(block, zdls).map { flow(model, block, it, NavigationFlowKind.PUBLISHES) } +
            model.after(block).filterIsInstance<View>().map { flow(model, block, it, NavigationFlowKind.SHOWS) }
        is Event -> model.after(block).filterIsInstance<View>().map { flow(model, block, it, NavigationFlowKind.UPDATES) } +
            // through a process, or without it
            model.after(block).flatMap { if (it is Trigger && !it.isPerson) model.after(it) else listOf(it) }.filterIsInstance<Command>().map { flow(model, block, it, NavigationFlowKind.TRIGGERS) }
        else -> emptyList()
    }

    private fun flow(model: NavigationModel, from: EventModelBlock, to: EventModelBlock, kind: NavigationFlowKind) = NavigationFlow(id(model, from), id(model, to), kind)

    private fun id(model: NavigationModel, block: EventModelBlock): String = when (block) {
        is Command -> zdls.operation(model, block, block.context).id
        is View -> zdls.operation(model, block, block.context).id
        is Event -> zdls.event(model, block)
        is Trigger -> error("A trigger is on no lane")
    }
}

/** The events after a command. The order may be read in another way, unless the ZDLs say that it is so. */
internal fun NavigationModel.publishedBy(command: Command, zdls: NavigationZdls): List<Event> = flowsFrom(command).filter { (flow, event) ->
    event is Event && (!flow.hasOtherReading || zdls.mayLeadTo(blocks.methods[command.id]?.ref, blocks.events[event.id]))
}.map { it.second as Event }
