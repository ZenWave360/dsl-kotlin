package io.zenwave360.language.eventmodeling.lint

import io.zenwave360.language.eventmodeling.model.EventModel
import io.zenwave360.language.eventmodeling.model.EventModelBlock
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Command
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Event
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Trigger
import io.zenwave360.language.eventmodeling.model.EventModelBlock.View
import io.zenwave360.language.eventmodeling.model.EventModelFinding
import io.zenwave360.language.eventmodeling.model.EventModelGraph
import io.zenwave360.language.eventmodeling.model.EventModelPattern
import io.zenwave360.language.eventmodeling.model.EventModelPlace
import io.zenwave360.language.eventmodeling.model.ZdlReference
import io.zenwave360.language.zdl.ZdlMethod
import io.zenwave360.language.zdl.ZdlShownData
import io.zenwave360.language.zfl.semantic.Severity

/**
 * Checks an event model of any format against the ZDLs and the ZFLs that the host has (spec:flows/event-modeling#em-r7). It follows
 * the flows between the blocks: the order of the blocks in a slice means nothing here.
 */
internal class EventModelChecks(private val model: EventModel, private val references: Map<String, ZdlReference>, zdls: List<ZdlFile>, zfls: List<ZflFile>) {
    private val graph = EventModelGraph(model)
    private val modules = Modules(model.file, zdls)
    private val reactions = Reactions(modules, zfls)
    private val matches = mutableMapOf<String, ModuleMatch>()
    private val findings = mutableListOf<EventModelFinding>()

    private class Method(val ref: CommandRef, val zdl: ZdlMethod)

    /** What the blocks are in the ZDLs, by id. A block that is not here is not in any, or has its error already. */
    private val methods = mutableMapOf<String, Method>()
    private val events = mutableMapOf<String, EventRef>()

    /** What each view shows. */
    private val shownBy = mutableMapOf<CommandRef?, ZdlShownData>()

    fun findings(): List<EventModelFinding> {
        model.timelines.flatMap { it.entries }.filter { it.slice == null }.forEach { error("em.slice-missing", "There is no slice '${it.name}'.", it.place) }
        model.blocks.forEach(::resolve)
        val commands = model.blocks.filterIsInstance<Command>()
        commands.forEach(::checkInput)
        model.blocks.filterIsInstance<View>().forEach(::checkView)
        commands.forEach(::checkEmitted)
        checkChains(commands)
        checkShown()
        return findings.distinct()
    }

    private fun resolve(block: EventModelBlock) {
        val reference = references[block.id] ?: return
        when (block) {
            is Trigger -> Unit
            is Event -> module(reference.module, block.place)?.let { (module, zdl) ->
                if (zdl.hasEvent(reference.name)) events[block.id] = EventRef(module, reference.name)
                else error("em.event-missing", "Event '${reference.name}' is not in ${reference.module}.", block.place)
            }
            is Command -> method(reference, "command", block.place)?.let { methods[block.id] = it }
            is View -> method(reference, "view", block.place)?.let {
                methods[block.id] = it
                shownBy.getOrPut(it.ref) { it.zdl.shown }
            }
        }
    }

    /** The module called [name]; null when there is none to check, which is reported once per module, whatever its names. */
    private fun module(name: String, place: EventModelPlace): ModuleMatch.Found? {
        val match = matches.getOrPut(Modules.normalized(name)) {
            modules.find(name).also { if (it is ModuleMatch.Failed && isNew(it, name)) error(it.ruleId, it.message, place) }
        }
        return match as? ModuleMatch.Found
    }

    private val failedModules = mutableSetOf<Module>()
    private val missingModules = mutableListOf<List<String>>()

    /** `Checkout` and `OrdersCheckout` are one module: the same ZDL or, when there is none, one name that ends in the other. */
    private fun isNew(failed: ModuleMatch.Failed, name: String): Boolean {
        if (failed.module != null) return failedModules.add(failed.module)
        if (failed.ruleId != "em.module-missing") return true
        val words = Modules.words(name)
        val isKnown = missingModules.any { it.takeLast(words.size) == words || words.takeLast(it.size) == it }
        missingModules += words
        return !isKnown
    }

    private fun method(reference: ZdlReference, kind: String, place: EventModelPlace): Method? {
        val found = module(reference.module, place) ?: return null
        val service = reference.service
        if (service != null && !found.zdl.hasService(service)) {
            error("em.service-missing", "Service '$service' is not in ${reference.module}.", place)
            return null
        }
        val named = found.zdl.methods(service, reference.name)
        val title = kind.replaceFirstChar { it.uppercase() }
        when {
            named.isEmpty() -> error("em.$kind-missing", "$title '${reference.name}' is not in ${if (service == null) "any service" else "service $service"} of ${reference.module}.", place)
            named.size > 1 -> error("em.name-ambiguous", "$title '${reference.name}' is in several services of ${reference.module}: ${named.joinToString(", ") { it.owner }}.", place)
        }
        return named.singleOrNull()?.let { Method(CommandRef(found.module, it.owner, it.name), it) }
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
                field.type != null && datum.type != null && (datum.type != field.type || (datum.isList != null && datum.isList != field.isArray)) ->
                    error("em.input-type", "'${datum.name}' of command '${method.name}' is ${field.typeName}, not ${datum.type}${if (datum.isList == true) "[]" else ""}.", datum.place)
            }
        }
        val missing = taken.filter { field -> field.required && declared.none { it.name == field.name } }
        if (missing.isNotEmpty()) error("em.input-required", "Command '${method.name}' also requires ${missing.joinToString(", ") { it.name }}.", command.place)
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
        model.allTimelines.forEach { timeline ->
            // by what they are in the ZDLs: a long timeline shows the same few views again and again
            val seen = linkedSetOf<CommandRef?>()
            timeline.entries.mapNotNull { it.slice }.forEach { slice ->
                // the commands of one screen have the same views
                val leading = mutableMapOf<Set<String>, List<CommandRef?>>()
                slice.blocks.filterIsInstance<Command>().filter { graph.patternOf(it) == EventModelPattern.STATE_CHANGE }.forEach { command ->
                    val from = graph.flowsTo(command).map { (_, block) -> block.id }.toSet()
                    val notShown = notShown(command, seen + leading.getOrPut(from) { graph.viewsLeadingTo(command, slice).map { methods[it.id]?.ref }.distinct() })
                    if (notShown.isNotEmpty()) missing.getOrPut(command) { linkedSetOf() } += notShown
                }
                seen += slice.blocks.filterIsInstance<View>().map { methods[it.id]?.ref }
            }
        }
        missing.forEach { (command, data) ->
            val name = methods.getValue(command.id).zdl.name
            warning("em.input-not-shown", "Command '$name' needs ${data.joinToString(", ")}, which no earlier view shows. It is right if the person types it.", command.place)
        }
    }

    private fun notShown(command: Command, views: Set<CommandRef?>): List<String> {
        val method = methods[command.id]?.zdl ?: return emptyList()
        // a view with an error, or without a ZDL, may show anything
        val shown = views.map { view -> shownBy[view]?.takeIf { it.complete } ?: return emptyList() }
        return method.input.filter { field -> field.required && shown.none { it.shows(field.name, method.idOf) } }.map { it.name }
    }

    private fun error(ruleId: String, message: String, place: EventModelPlace) = add(ruleId, Severity.ERROR, message, place)

    private fun warning(ruleId: String, message: String, place: EventModelPlace) = add(ruleId, Severity.WARNING, message, place)

    private fun add(ruleId: String, severity: Severity, message: String, place: EventModelPlace) {
        findings += EventModelFinding(ruleId, severity, message, model.format, place)
    }
}
