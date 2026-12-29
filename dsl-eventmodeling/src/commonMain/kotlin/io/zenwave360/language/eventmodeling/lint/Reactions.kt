package io.zenwave360.language.eventmodeling.lint

import io.zenwave360.language.zdl.ZdlListenedEvent
import io.zenwave360.language.zfl.semantic.ZflCallStep
import io.zenwave360.language.zfl.semantic.ZflCommand
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.ZflPolicy
import io.zenwave360.language.zfl.semantic.ZflStart
import io.zenwave360.language.zfl.semantic.calls

internal data class CommandRef(val module: Module, val service: String?, val name: String)

internal data class EventRef(val module: Module, val name: String)

/**
 * What runs after what, by itself: the policies of the ZFLs, the `@listener` of the ZDLs and the calls of both
 * (spec:flows/event-modeling#em-r13). Conditions and timers are not evaluated. A policy with an `@actor` is not automatic.
 * One is for one check: it remembers all it works out.
 */
internal class Reactions(private val modules: Modules, zfls: List<ZflFile>) {

    private inner class Flow(val file: String, val flow: ZflFlow, val systems: Map<String, Module>) {
        private val commands = flow.commands.associateBy { it.name }

        /** What each command is in the ZDLs: several when the flow does not say its service and more than one has it. */
        private val refs = flow.commands.associate { command -> command.name to command.system?.let(systems::get)?.let { refs(it, command.service, command.name) }.orEmpty() }

        fun refsOf(name: String): List<CommandRef> = refs[name].orEmpty()

        fun declared(command: CommandRef): ZflCommand? = commands[command.name]?.takeIf { command in refsOf(command.name) }

        /** The commands that the flow runs by itself on the event or start called [name]. */
        fun runOn(name: String): List<CommandRef> =
            (flow.policies.filter { it.actor == null && name in it.triggers }.map { it.command } + flow.timers.filter { it.after == name }.map { it.command })
                .distinct().flatMap(::refsOf)

        fun runs(command: CommandRef): Boolean = command.name in commands && command in
            (flow.policies.filter { it.actor == null }.map { it.command } + flow.timers.map { it.command }).filter { it == command.name }.flatMap(::refsOf)

        fun knows(event: EventRef): Boolean {
            val emitter = flow.events.firstOrNull { it.name == event.name }?.system
            return if (emitter != null) systems[emitter] === event.module else event.module in systems.values
        }
    }

    private val flows: List<Flow> by lazy {
        val withoutZdl = mutableMapOf<String, Module>()
        zfls.distinctBy { Paths.key(it.path) }.flatMap { file ->
            val model = file.model ?: return@flatMap emptyList()
            val systems = model.systems.keys.associateWith { system ->
                file.zdlsOf(system).firstNotNullOfOrNull { modules.at(it, file.path) } ?: modules.named(system)
                    ?: withoutZdl.getOrPut(Modules.normalized(system)) { Module(system, null) }
            }
            model.flows.map { Flow(file.path, it, systems) }
        }
    }

    /** What a command sets off by itself. */
    private inner class Step(command: CommandRef) {
        val method = command.module.zdl?.methods(command.service, command.name)?.firstOrNull()
        private val inFlows by lazy { flows.mapNotNull { flow -> flow.declared(command)?.let { flow to it } } }

        val emitted: Set<EventRef> by lazy {
            val inFlows = inFlows.flatMap { (_, declared) ->
                declared.emits.map { it.eventName } + declared.calls().flatMap { it.handlers }.mapNotNull { it.signal }.filter { it.emits }.flatMap { it.events }
            }
            (method?.events.orEmpty() + inFlows).map { EventRef(command.module, it) }.toSet()
        }

        private val calledInZdl by lazy {
            method?.calls.orEmpty().map { call -> call to if (call.api == null) command.module else moduleOf(command.module, call.api!!) }
        }

        val called: List<CommandRef> by lazy {
            calledInZdl.flatMap { (call, module) -> module?.let { refs(it, call.service, call.command) }.orEmpty() } +
                inFlows.flatMap { (flow, declared) -> declared.calls().flatMap { called(flow, command, it) } }
        }

        val next: List<CommandRef> by lazy { called + startedBy(command) + emitted.flatMap { runInFlowsOn(it) + listenersOf(it) } }

        /** Whether it may set off more than [next]: there is a ZDL on the way that cannot be read, or that the host does not have. */
        val isPartial: Boolean by lazy {
            command.module.isUnreadable || calledInZdl.any { (_, module) -> module == null } ||
                emitted.any { event -> modules.all.any { it.isUnreadable && it.file?.mayListenTo(event.name) == true } }
        }
    }

    private val steps = mutableMapOf<CommandRef, Step>()
    private val paths = mutableMapOf<Pair<CommandRef, EventRef>, Boolean?>()
    private val runInFlows = mutableMapOf<EventRef, List<CommandRef>>()
    private val apis = mutableMapOf<Pair<Module, String>, Module?>()
    private val listeners = mutableMapOf<EventRef, List<CommandRef>>()
    private val listening = mutableMapOf<Module, List<Pair<CommandRef, List<ZdlListenedEvent>>>>()

    private fun step(command: CommandRef): Step = steps.getOrPut(command) { Step(command) }

    /** Whether [command] emits [event], or something that it sets off by itself does; null when it is not known (spec:flows/event-modeling#em-r8). */
    fun leadsTo(command: CommandRef, event: EventRef): Boolean? {
        val key = command to event
        if (key !in paths) paths[key] = findPath(command, event)
        return paths[key]
    }

    private fun findPath(command: CommandRef, event: EventRef): Boolean? {
        val visited = mutableSetOf<CommandRef>()
        val pending = ArrayDeque(listOf(command))
        var isPartial = false
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            if (!visited.add(next)) continue
            val step = step(next)
            if (event in step.emitted) return true
            isPartial = isPartial || step.isPartial
            pending += step.next
        }
        return if (isPartial) null else false
    }

    /** Whether a ZFL runs [command] on [event]. */
    fun runsInFlow(command: CommandRef, event: EventRef): Boolean = runInFlowsOn(event).any { it == command || command in step(it).called }

    fun listensTo(command: CommandRef, event: EventRef): Boolean = step(command).method?.let { listens(it.listensTo, command.module, event) } == true

    /** Whether something other than a person runs [command]: a `@listener`, a `@timer` or a flow. */
    fun runsByItself(command: CommandRef): Boolean =
        step(command).method?.let { it.listensTo.isNotEmpty() || "timer" in (it.definition["options"] as? Map<*, *>).orEmpty() } == true || flows.any { it.runs(command) }

    /** A command as the ZDL has it, so that it is the same one with or without its service. Without it, all that have the name. */
    private fun refs(module: Module, service: String?, name: String): List<CommandRef> =
        module.zdl?.methods(service, name).orEmpty().map { CommandRef(module, it.owner, name) }.ifEmpty { listOf(CommandRef(module, service, name)) }

    private fun called(flow: Flow, caller: CommandRef, call: ZflCallStep): List<CommandRef> {
        val target = call.target
        if (target != null) return flow.systems[target.system]?.let { refs(it, target.service, target.command) }.orEmpty()
        return flow.refsOf(call.action).ifEmpty { refs(caller.module, null, call.action) }
    }

    /** What the flows with a `start` named as [command] run: `start PlaceOrder` for `placeOrder`. */
    private fun startedBy(command: CommandRef): List<CommandRef> = flows.flatMap { flow ->
        flow.flow.starts.filter { start -> start.name.replaceFirstChar { it.lowercase() } == command.name.replaceFirstChar { it.lowercase() } }
            .filter { start -> start.system?.let { flow.systems[it] === command.module } ?: (command.module in flow.systems.values) }
            .flatMap { start -> flow.runOn(start.name) }
    }

    /** A flow that has an event, in [file]. It [starts] with it, or it waits for it in the [policies]. */
    class InFlow(val file: String, val flow: ZflFlow, val starts: List<ZflStart>, val policies: List<ZflPolicy>)

    fun flowsWith(event: EventRef): List<InFlow> = flows.filter { it.knows(event) }.map { of ->
        val starts = of.flow.starts.filter { it.name == event.name }
        InFlow(of.file, of.flow, starts, if (starts.isEmpty()) of.flow.policies.filter { event.name in it.triggers } else emptyList())
    }.filter { it.starts.isNotEmpty() || it.policies.isNotEmpty() }

    /** The commands that surely listen to [event]: an api whose file the host does not have says nothing. */
    fun listenersTo(event: EventRef): List<CommandRef> = listenersOf(event).filter { command ->
        step(command).method?.listensTo.orEmpty().any { (name, api) -> name == event.name && (if (api == null) command.module else moduleOf(command.module, api)) === event.module }
    }

    private fun runInFlowsOn(event: EventRef): List<CommandRef> = runInFlows.getOrPut(event) { flows.filter { it.knows(event) }.flatMap { it.runOn(event.name) } }

    private fun listenersOf(event: EventRef): List<CommandRef> = listeners.getOrPut(event) {
        modules.all.filter { it.file?.mayListenTo(event.name) == true }.flatMap { module ->
            listeningIn(module).filter { (_, listened) -> listens(listened, module, event) }.map { it.first }
        }
    }

    private fun listeningIn(module: Module): List<Pair<CommandRef, List<ZdlListenedEvent>>> = listening.getOrPut(module) {
        module.zdl?.methods().orEmpty().map { CommandRef(module, it.owner, it.name) to it.listensTo }.filter { it.second.isNotEmpty() }
    }

    /** A `zdl` api whose file the host does not have may be any module. */
    private fun listens(listened: List<ZdlListenedEvent>, module: Module, event: EventRef): Boolean = listened.any {
        val api = it.api
        it.event == event.name && if (api == null) module === event.module else moduleOf(module, api)?.let { of -> of === event.module } ?: true
    }

    /** The module of the ZDL that [api] of [module] points to. */
    fun moduleOf(module: Module, api: String): Module? {
        val key = module to api
        if (key !in apis) apis[key] = module.zdl?.zdlUri(api)?.let { modules.at(it, module.file!!.path) }
        return apis[key]
    }
}
