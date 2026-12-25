package io.zenwave360.language.eventmodeling.lint

import io.zenwave360.language.eventmodeling.model.EventModel
import io.zenwave360.language.eventmodeling.model.EventModelElement
import io.zenwave360.language.eventmodeling.model.EventModelElement.Command
import io.zenwave360.language.eventmodeling.model.EventModelElement.Event
import io.zenwave360.language.eventmodeling.model.EventModelElement.Trigger
import io.zenwave360.language.eventmodeling.model.EventModelElement.View
import io.zenwave360.language.eventmodeling.model.EventModelFinding
import io.zenwave360.language.eventmodeling.model.EventModelPlace
import io.zenwave360.language.eventmodeling.model.EventModelSlice
import io.zenwave360.language.zdl.ZdlMethod
import io.zenwave360.language.zdl.ZdlShownData
import io.zenwave360.language.zfl.semantic.Severity

/** Checks an event model of any format against the ZDLs and the ZFLs that the host has (spec:flows/event-modeling#em-r7). */
class EventModelChecks(private val model: EventModel, zdls: List<ZdlFile>, zfls: List<ZflFile>) {
    private val modules = Modules(model.file, zdls)
    private val reactions = Reactions(modules, zfls)
    private val matches = mutableMapOf<String, ModuleMatch>()
    private val findings = mutableListOf<EventModelFinding>()

    private class Method(val ref: CommandRef, val zdl: ZdlMethod)

    /** What the names of the model are in the ZDLs. An element that is not here has its error already. */
    private val methods = mutableMapOf<EventModelElement, Method>()
    private val events = mutableMapOf<Event, EventRef>()

    fun findings(): List<EventModelFinding> {
        model.timelines.flatMap { it.entries }.filter { it.slice == null }.forEach { error("em.slice-missing", "There is no slice '${it.name}'.", it.place) }
        model.slices.flatMap { it.elements }.forEach(::checkNames)
        model.slices.forEach { slice ->
            checkEmitted(slice)
            checkAutomatic(slice)
        }
        checkShown()
        return findings.distinct()
    }

    private fun checkNames(element: EventModelElement) {
        when (element) {
            is Trigger -> Unit
            is Event -> module(element.module, element.place)?.let { (module, zdl) ->
                if (zdl.hasEvent(element.name)) events[element] = EventRef(module, element.name)
                else error("em.event-missing", "Event '${element.name}' is not in ${element.module}.", element.place)
            }
            is Command -> method(element, element.module, element.service, element.name, "command")?.let { checkInput(element, it.zdl) }
            is View -> method(element, element.module, element.service, element.name, "view")?.let { view ->
                if (view.zdl.events.isNotEmpty() || view.zdl.hasTransition) {
                    val why = if (view.zdl.events.isNotEmpty()) "emits ${view.zdl.events.joinToString(", ")}" else "has a @transition"
                    warning("em.view-changes-state", "'${element.name}' is a view, but it $why.", element.place)
                }
            }
        }
    }

    /** The module called [name]; null when there is none to check, which is reported once per module. */
    private fun module(name: String?, place: EventModelPlace): ModuleMatch.Found? {
        if (name == null) return null
        val match = matches.getOrPut(Modules.normalized(name)) {
            modules.find(name).also { if (it is ModuleMatch.Failed) error(it.ruleId, it.message, place) }
        }
        return match as? ModuleMatch.Found
    }

    private fun method(element: EventModelElement, module: String?, service: String?, name: String, kind: String): Method? {
        val found = module(module, element.place) ?: return null
        if (service == null || name.isEmpty()) return null
        if (!found.zdl.hasService(service)) {
            error("em.service-missing", "Service '$service' is not in $module.", element.place)
            return null
        }
        val method = found.zdl.method(service, name)
        if (method == null) {
            error("em.$kind-missing", "${kind.replaceFirstChar { it.uppercase() }} '$name' is not in service $service of $module.", element.place)
            return null
        }
        return Method(CommandRef(found.module, service, name), method).also { methods[element] = it }
    }

    private fun checkInput(command: Command, method: ZdlMethod) {
        val declared = command.input.orEmpty()
        if (declared.isEmpty() || !method.inputComplete) return
        val taken = method.input
        declared.forEach { datum ->
            val field = taken.firstOrNull { it.name == datum.name }
            val type = field?.typeName
            when {
                field == null -> error("em.input-unknown", "Command '${command.name}' does not take '${datum.name}'.", datum.place)
                type != null && datum.type != null && datum.type != type ->
                    error("em.input-type", "'${datum.name}' of command '${command.name}' is $type, not ${datum.type}.", datum.place)
            }
        }
        val missing = taken.filter { field -> field.required && declared.none { it.name == field.name } }
        if (missing.isNotEmpty()) error("em.input-required", "Command '${command.name}' also requires ${missing.joinToString(", ") { it.name }}.", command.place)
    }

    /** spec:flows/event-modeling#em-r8 */
    private fun checkEmitted(slice: EventModelSlice) {
        slice.elements.forEachIndexed { index, event ->
            if (event !is Event) return@forEachIndexed
            val before = slice.elements.take(index).lastOrNull { it is Command } ?: return@forEachIndexed
            val after = slice.elements.drop(index).firstOrNull { it is Command }?.let(methods::get)?.ref
            val command = methods[before]?.ref ?: return@forEachIndexed
            val emitted = events[event] ?: return@forEachIndexed
            if (after != null && (reactions.listensTo(after, emitted) || reactions.runsInFlow(after, emitted))) return@forEachIndexed
            if (!reactions.leadsTo(command, emitted)) {
                error("em.event-not-emitted", "Neither command '${command.name}' nor any flow after it emits '${event.name}'.", event.place)
            }
        }
    }

    /** The commands of a slice that an event runs, not a person, each with that event. */
    private fun automatic(slice: EventModelSlice): Map<Command, Event> {
        val steps = slice.elements.filter { it !is View }
        return steps.zipWithNext().mapNotNull { (before, command) -> if (before is Event && command is Command) command to before else null }.toMap()
    }

    /** spec:flows/event-modeling#em-r10 */
    private fun checkAutomatic(slice: EventModelSlice) {
        val automatic = automatic(slice)
        automatic.forEach { (element, trigger) ->
            val command = methods[element]?.ref ?: return@forEach
            val event = events[trigger] ?: return@forEach
            val crosses = command.module !== event.module
            if ((crosses || automatic.size > 1) && !reactions.runsInFlow(command, event)) {
                val why = if (crosses) "reacts to an event of another module" else "is one of ${automatic.size} automatic commands in a slice"
                warning("em.belongs-in-zfl", "Command '${element.name}' $why, and no ZFL runs it on '${trigger.name}'.", element.place)
            }
        }
    }

    /**
     * spec:flows/event-modeling#em-r9: the data that a person needs and has not seen. An automatic command takes them from its event.
     */
    private fun checkShown() {
        val missing = linkedMapOf<Command, MutableSet<String>>()
        model.allTimelines.forEach { timeline ->
            val shown = mutableListOf<ZdlShownData>()
            var known = true
            timeline.entries.mapNotNull { it.slice }.forEach { slice ->
                val automatic = automatic(slice)
                slice.elements.forEach { element ->
                    val method = methods[element]?.zdl
                    if (element is View) {
                        // a view with an error may show anything
                        if (method?.shown?.complete == true) shown += method.shown else known = false
                    } else if (element is Command && method != null && known && element !in automatic) {
                        method.input.filter { field -> field.required && shown.none { it.shows(field.name, method.idOf) } }
                            .forEach { missing.getOrPut(element) { linkedSetOf() } += it.name }
                    }
                }
            }
        }
        missing.forEach { (command, data) ->
            warning("em.input-not-shown", "Command '${command.name}' needs ${data.joinToString(", ")}, which no earlier view shows. It is right if the person types it.", command.place)
        }
    }

    private fun error(ruleId: String, message: String, place: EventModelPlace) = add(ruleId, Severity.ERROR, message, place)

    private fun warning(ruleId: String, message: String, place: EventModelPlace) = add(ruleId, Severity.WARNING, message, place)

    private fun add(ruleId: String, severity: Severity, message: String, place: EventModelPlace) {
        findings += EventModelFinding(ruleId, severity, message, model.format, place)
    }
}
