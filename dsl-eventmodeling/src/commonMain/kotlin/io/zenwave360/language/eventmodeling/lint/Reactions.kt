package io.zenwave360.language.eventmodeling.lint

import io.zenwave360.language.zdl.ZdlMethod
import io.zenwave360.language.zfl.semantic.ZflCallStep
import io.zenwave360.language.zfl.semantic.ZflCommand
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.calls

internal data class CommandRef(val module: Module, val service: String?, val name: String)

internal data class EventRef(val module: Module, val name: String)

/**
 * What runs after what, by itself: the policies of the ZFLs, the `@listener` of the ZDLs and the calls of both
 * (spec:flows/event-modeling#em-r13). Conditions and timers are not evaluated. A policy with an `@actor` is not automatic.
 */
internal class Reactions(private val modules: Modules, zfls: List<ZflFile>) {

    private class Flow(val flow: ZflFlow, val systems: Map<String, Module>) {
        fun command(name: String): ZflCommand? = flow.commands.firstOrNull { it.name == name }

        /** The commands that the flow runs by itself on the event or start called [name]. */
        fun runOn(name: String): List<ZflCommand> =
            (flow.policies.filter { it.actor == null && name in it.triggers }.map { it.command } + flow.timers.filter { it.after == name }.map { it.command })
                .distinct().mapNotNull(::command)

        fun knows(event: EventRef): Boolean {
            val emitter = flow.events.firstOrNull { it.name == event.name }?.system
            return if (emitter != null) systems[emitter] === event.module else event.module in systems.values
        }
    }

    private val flows: List<Flow> by lazy {
        zfls.distinctBy { Paths.key(it.path) }.flatMap { file ->
            val model = file.model ?: return@flatMap emptyList()
            val systems = model.systems.keys.associateWith { system ->
                file.zdlsOf(system).firstNotNullOfOrNull { modules.at(it, file.path) } ?: modules.named(system) ?: Module(system, null)
            }
            model.flows.map { Flow(it, systems) }
        }
    }

    /** Whether [command] emits [event], or something that it sets off by itself does. */
    fun leadsTo(command: CommandRef, event: EventRef): Boolean {
        val visited = mutableSetOf<CommandRef>()
        val pending = ArrayDeque(listOf(command))
        while (pending.isNotEmpty()) {
            val next = pending.removeFirst()
            if (!visited.add(next)) continue
            val emitted = emittedBy(next)
            if (event in emitted) return true
            pending += calledBy(next) + startedBy(next) + emitted.flatMap { runInFlowsOn(it) + listenersOf(it) }
        }
        return false
    }

    /** Whether a ZFL runs [command] on [event]. */
    fun runsInFlow(command: CommandRef, event: EventRef): Boolean = runInFlowsOn(event).any { it == command || command in calledBy(it) }

    fun listensTo(command: CommandRef, event: EventRef): Boolean = method(command)?.let { listens(it, command.module, event) } == true

    private fun method(command: CommandRef): ZdlMethod? = command.module.zdl?.methods(command.service, command.name)?.firstOrNull()

    /** A command as the ZDL has it, so that it is the same one with or without its service. */
    private fun ref(module: Module, service: String?, name: String): CommandRef =
        CommandRef(module, module.zdl?.methods(service, name)?.firstOrNull()?.owner ?: service, name)

    private fun Flow.ref(command: ZflCommand): CommandRef? = command.system?.let(systems::get)?.let { ref(it, command.service, command.name) }

    private fun inFlows(command: CommandRef): List<Pair<Flow, ZflCommand>> =
        flows.flatMap { flow -> flow.flow.commands.filter { it.name == command.name && flow.ref(it) == command }.map { flow to it } }

    private fun emittedBy(command: CommandRef): Set<EventRef> {
        val inFlows = inFlows(command).flatMap { (_, declared) ->
            declared.emits.map { it.eventName } + declared.calls().flatMap { it.handlers }.mapNotNull { it.signal }.filter { it.emits }.flatMap { it.events }
        }
        return (method(command)?.events.orEmpty() + inFlows).map { EventRef(command.module, it) }.toSet()
    }

    private fun calledBy(command: CommandRef): List<CommandRef> {
        val inZdl = method(command)?.calls.orEmpty().mapNotNull { call ->
            val module = if (call.api == null) command.module else moduleOf(command.module, call.api!!)
            module?.let { ref(it, call.service, call.command) }
        }
        return inZdl + inFlows(command).flatMap { (flow, declared) -> declared.calls().mapNotNull { called(flow, command, it) } }
    }

    private fun called(flow: Flow, caller: CommandRef, call: ZflCallStep): CommandRef? {
        val target = call.target
        if (target != null) return flow.systems[target.system]?.let { ref(it, target.service, target.command) }
        return flow.command(call.action)?.let { flow.ref(it) } ?: ref(caller.module, null, call.action)
    }

    /** What the flows with a `start` named as [command] run: `start PlaceOrder` for `placeOrder`. */
    private fun startedBy(command: CommandRef): List<CommandRef> = flows.flatMap { flow ->
        flow.flow.starts.filter { start -> start.name.replaceFirstChar { it.lowercase() } == command.name.replaceFirstChar { it.lowercase() } }
            .filter { start -> start.system?.let { flow.systems[it] === command.module } ?: (command.module in flow.systems.values) }
            .flatMap { start -> flow.runOn(start.name) }.mapNotNull { flow.ref(it) }
    }

    private fun runInFlowsOn(event: EventRef): List<CommandRef> =
        flows.filter { it.knows(event) }.flatMap { flow -> flow.runOn(event.name).mapNotNull { flow.ref(it) } }

    private fun listenersOf(event: EventRef): List<CommandRef> = modules.all.filter { it.file?.mayListenTo(event.name) == true }.flatMap { module ->
        module.zdl?.methods().orEmpty().filter { listens(it, module, event) }.map { CommandRef(module, it.owner, it.name) }
    }

    /** A `zdl` api whose file the host does not have may be any module. */
    private fun listens(method: ZdlMethod, module: Module, event: EventRef): Boolean = method.listensTo.any { listened ->
        val api = listened.api
        listened.event == event.name && if (api == null) module === event.module else moduleOf(module, api)?.let { it === event.module } ?: true
    }

    /** The module of the ZDL that [api] of [module] points to. */
    private fun moduleOf(module: Module, api: String): Module? = module.zdl?.zdlUri(api)?.let { modules.at(it, module.file!!.path) }
}
