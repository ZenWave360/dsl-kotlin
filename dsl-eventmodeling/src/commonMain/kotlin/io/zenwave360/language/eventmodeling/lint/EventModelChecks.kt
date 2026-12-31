package io.zenwave360.language.eventmodeling.lint

import io.zenwave360.language.eventmodeling.model.EventModel
import io.zenwave360.language.eventmodeling.model.EventModelBlock
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Command
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Event
import io.zenwave360.language.eventmodeling.model.EventModelBlock.View
import io.zenwave360.language.eventmodeling.model.EventModelField
import io.zenwave360.language.eventmodeling.model.EventModelFinding
import io.zenwave360.language.eventmodeling.model.EventModelGraph
import io.zenwave360.language.eventmodeling.model.EventModelPattern
import io.zenwave360.language.eventmodeling.model.EventModelPlace
import io.zenwave360.language.eventmodeling.model.ZdlReference
import io.zenwave360.language.zfl.semantic.Severity

/**
 * Checks an event model of any format against the ZDLs and the ZFLs that the host has (spec:flows/event-modeling#em-r7). It follows
 * the flows between the blocks: the order of the blocks in a slice means nothing here.
 */
internal class EventModelChecks(private val model: EventModel, references: Map<String, ZdlReference>, private val zdls: List<ZdlFile>, zfls: List<ZflFile>) {
    private val graph = EventModelGraph(model)
    private val modules = Modules(model.file, zdls)
    private val reactions = Reactions(modules, zfls)
    private val findings = mutableListOf<EventModelFinding>()
    private val blocks = ZdlBlocks(model, references, modules, ::error)
    private val methods = blocks.methods
    private val events = blocks.events

    fun findings(): List<EventModelFinding> {
        model.timelines.flatMap { it.entries }.filter { it.slice == null }.forEach { error("em.slice-missing", "There is no slice '${it.name}'.", it.place) }
        val commands = model.blocks.filterIsInstance<Command>()
        commands.forEach(::checkInput)
        model.blocks.filterIsInstance<View>().forEach {
            checkView(it)
            checkOutput(it)
        }
        commands.forEach(::checkEmitted)
        checkChains(commands)
        checkShown()
        return findings.distinct()
    }

    private fun checkInput(command: Command) {
        val method = methods[command.id]?.zdl ?: return
        val declared = command.fields.orEmpty()
        if (declared.isEmpty() || !method.inputComplete) return
        val taken = method.input
        declared.forEach { datum ->
            val field = taken.firstOrNull { it.name == datum.name }
            when {
                field == null -> error("em.input-unknown", "Command '${method.name}' does not take '${datum.name}'.", datum.place)
                field.type != null && isOther(datum, field.type!!, field.isArray) ->
                    error("em.input-type", "'${datum.name}' of command '${method.name}' is ${field.typeName}, not ${typeOf(datum)}.", datum.place)
            }
        }
        val missing = taken.filter { field -> field.required && declared.none { it.name == field.name } }
        if (missing.isNotEmpty()) error("em.input-required", "Command '${method.name}' also requires ${missing.joinToString(", ") { it.name }}.", command.place)
    }

    private fun isOther(datum: EventModelField, type: String, isArray: Boolean) = datum.type != null && (datum.type != type || (datum.isList != null && datum.isList != isArray))

    private fun typeOf(datum: EventModelField) = "${datum.type ?: "{ … }"}${if (datum.isList == true) "[]" else ""}"

    /** spec:flows/event-modeling#em-r19. What is shown counts as in [SeenBefore]: also what is inside, and the id of an entity. */
    private fun checkOutput(view: View) {
        val response = blocks.responses[view.id]
        val method = methods[view.id]
        val zdl = response?.zdl ?: method?.ref?.module?.zdl ?: return
        val type = response?.type ?: method?.zdl?.returnType
        val isArrayReturned = response?.isList ?: (method?.zdl?.definition?.get("returnTypeIsArray") == true)
        val does = if (response != null) "'$type' does not have" else "View '${method?.zdl?.name}' does not return"
        val owner = if (response != null) "'$type'" else "view '${method?.zdl?.name}'"
        val shown = zdl.shownBy(type).takeIf { it.complete } ?: return
        fun check(data: List<EventModelField>, type: String?) {
            val fields = type?.let(zdl::fieldsOf).orEmpty()
            data.forEach { datum ->
                val field = fields.firstOrNull { it.name == datum.name }?.definition
                val itsType = field?.get("type") as? String
                val isArray = field?.get("isArray") == true
                when {
                    // the ZDL gives no name to a list that it returns
                    field == null && datum.isList == true && isArrayReturned && (datum.type == type || datum.type == null) -> check(datum.fields.orEmpty(), type)
                    field == null && !shown.shows(datum.name) -> warning("em.output-unknown", "$does '${datum.name}'.", datum.place)
                    itsType != null && (isOther(datum, itsType, isArray) || (datum.fields != null && !isArray)) ->
                        warning("em.output-type", "'${datum.name}' of $owner is $itsType${if (isArray) "[]" else ""}, not ${typeOf(datum)}.", datum.place)
                    else -> check(datum.fields.orEmpty(), itsType)
                }
            }
        }
        check(view.fields.orEmpty(), type)
    }

    private fun checkView(view: View) {
        val method = methods[view.id]?.zdl ?: return
        if (method.events.isEmpty() && !method.hasTransition) return
        val why = if (method.events.isNotEmpty()) "emits ${method.events.joinToString(", ")}" else "has a @transition"
        warning("em.view-changes-state", "'${method.name}' is a view, but it $why.", view.place)
    }

    /** spec:flows/event-modeling#em-r8 */
    private fun checkEmitted(command: Command) {
        val from = methods[command.id]?.ref ?: return
        graph.flowsFrom(command).forEach { (flow, event) ->
            val emitted = events[event.id] ?: return@forEach
            if (reactions.leadsTo(from, emitted) != false || (!flow.isStated && (flow.hasOtherReading || mayRunAnother(event, emitted)))) return@forEach
            error("em.event-not-emitted", "Neither command '${from.name}' nor any flow after it emits '${emitted.name}'.", event.place)
        }
    }

    /** Whether [event] has another inferred flow, to a command that reacts to it or that is in no ZDL, so it is not known. */
    private fun mayRunAnother(event: EventModelBlock, ref: EventRef): Boolean = graph.flowsFrom(event).any { (flow, next) ->
        !flow.isStated && next is Command && methods[next.id]?.ref?.let { reactsTo(it, ref) } != false
    }

    private fun reactsTo(command: CommandRef, event: EventRef): Boolean = reactions.listensTo(command, event) || reactions.runsInFlow(command, event)

    /**
     * The events that run an automatic command. When it reacts to some of them, or may do because they are in no ZDL, an inferred
     * flow from another is a wrong reading of the order.
     */
    private fun eventsThatRun(command: Command, ref: CommandRef): List<EventRef> {
        val all = graph.eventsTo(command).map { (flow, event) -> flow to events[event.id] }
        val mayReact = all.any { (_, event) -> event == null || reactsTo(ref, event) }
        return all.mapNotNull { (flow, event) -> event?.takeIf { flow.isStated || !mayReact || reactsTo(ref, it) } }.distinct()
    }

    /**
     * spec:flows/event-modeling#em-r10: an automatic command after another. The event between them may be written twice, once in
     * the slice of each, so it is the same by what it is in the ZDL.
     */
    private fun checkChains(commands: List<Command>) {
        val automatic = commands.filter { it.id in methods && graph.patternOf(it) == EventModelPattern.AUTOMATION }
        val emitted = automatic.flatMap { command ->
            val ref = methods.getValue(command.id).ref
            graph.flowsFrom(command).mapNotNull { (_, event) -> events[event.id] }.filter { reactions.leadsTo(ref, it) == true }.map { ref to it }
        }
        automatic.forEach { command ->
            val ref = methods.getValue(command.id).ref
            val before = eventsThatRun(command, ref)
                .filter { event -> emitted.any { (other, its) -> other != ref && its == event } && !reactions.runsInFlow(ref, event) }
            if (before.isNotEmpty()) {
                val on = before.joinToString(", ") { "'${it.name}'" }
                warning("em.belongs-in-zfl", "Command '${ref.name}' is automatic and follows another automatic command, and no ZFL runs it on $on.", command.place)
            }
        }
    }

    /** spec:flows/event-modeling#em-r9: the data that a person needs and has not seen, in an earlier slice of a timeline or by the flows. */
    private fun checkShown() {
        val missing = linkedMapOf<Command, MutableSet<String>>()
        SeenBefore(model, graph, blocks).forEachAsked { command, seen ->
            val method = methods[command.id]?.zdl ?: return@forEachAsked
            val notShown = method.input.filter { it.required && seen.has(it.name, method.idOf) == false }.map { it.name }
            if (notShown.isNotEmpty()) missing.getOrPut(command) { linkedSetOf() } += notShown
        }
        missing.forEach { (command, data) ->
            val name = methods.getValue(command.id).zdl.name
            warning("em.input-not-shown", "Command '$name' needs ${data.joinToString(", ")}, which no earlier view shows. It is right if the person types it.", command.place)
        }
    }

    /** A model comes before its ZDLs, so while there are none it is not wrong (spec:flows/event-modeling#em-r6). */
    private fun error(ruleId: String, message: String, place: EventModelPlace) =
        add(ruleId, if (ruleId == "em.module-missing" && zdls.isEmpty()) Severity.INFO else Severity.ERROR, message, place)

    private fun warning(ruleId: String, message: String, place: EventModelPlace) = add(ruleId, Severity.WARNING, message, place)

    private fun add(ruleId: String, severity: Severity, message: String, place: EventModelPlace) {
        findings += EventModelFinding(ruleId, severity, message, model.format, place)
    }
}
