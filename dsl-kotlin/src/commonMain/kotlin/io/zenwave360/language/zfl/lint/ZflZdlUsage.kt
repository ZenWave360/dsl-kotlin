package io.zenwave360.language.zfl.lint

import io.zenwave360.language.source.SourceRef
import io.zenwave360.language.zdl.ZdlLookup
import io.zenwave360.language.zdl.ZdlMethod
import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.zdl.statemachine.ZdlStateMachines
import io.zenwave360.language.zfl.semantic.Severity
import io.zenwave360.language.zfl.semantic.ZflCommand
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.ZflSemanticModel
import io.zenwave360.language.zfl.walk.ZflFlowWalk

/** Something that a flow uses and the ZDL of its system lacks, with the id of its rule. */
data class ZflZdlUsageFinding(val ruleId: String, val message: String, val severity: Severity, val sourceRef: SourceRef)

/**
 * spec:dsl-kotlin/state-machines#fv-r1: a service, a command or an event that the ZDL of its system lacks; a command whose method has
 * no `@transition` while it runs on a view member with a lifecycle; an event the flow says a command emits that its method does
 * not declare in `withEvents`. [ZflZdlLinter] checks the events of a flow with a view against every ZDL, so a missing one is a
 * finding here only without a view; and what [walks] already say of a command and a member is not repeated.
 */
internal fun zflZdlUsage(model: ZflSemanticModel, zdls: Map<String, ZdlModel>, walks: List<ZflFlowWalk>): List<ZflZdlUsageFinding> {
    val walked = walks.flatMap { it.findings }.mapNotNull { finding -> finding.member?.let { finding.sourceRef?.line to it } }.toSet()
    return model.flows.flatMap { flow ->
        flow.commands.flatMap { command -> command.system?.let(zdls::get)?.let { CommandUsage(flow, command, ZdlLookup(it), walked).findings() }.orEmpty() }
    }
}

private class CommandUsage(val flow: ZflFlow, val command: ZflCommand, val zdl: ZdlLookup, val walked: Set<Pair<Int?, String>>) {
    private val at = command.occurrences.firstOrNull()?.sourceRef ?: command.sourceRef
    private val service = command.service

    fun findings(): List<ZflZdlUsageFinding> {
        if (service != null && !zdl.hasService(service) && service !in zdl.model.getAggregates()) {
            return listOf(warning("service-missing", "Service '$service' is not in the ZDL of system ${command.system}."))
        }
        val method = zdl.methods(service, command.name).firstOrNull() ?: zdl.aggregateCommands(command.name).firstOrNull()
        if (method == null) {
            val where = if (service != null) "service $service" else "a service"
            return listOf(warning("command-missing", "Command '${command.name}' is not a method of $where in the ZDL of system ${command.system}."))
        }
        return listOfNotNull(withoutTransition(method)) + events(method)
    }

    private fun withoutTransition(method: ZdlMethod): ZflZdlUsageFinding? {
        val entity = method.entity ?: return null
        if (flow.view?.member(entity) == null || (at.line to entity) in walked) return null
        val machine = ZdlStateMachines.of(zdl.model).firstOrNull { it.entity == entity } ?: return null
        if (machine.transitions.any { it.method == command.name }) return null
        return warning("no-transition", "Command '${command.name}' runs on $entity, which has a lifecycle, but its method has no @transition.")
    }

    private fun events(method: ZdlMethod): List<ZflZdlUsageFinding> = command.emits.distinctBy { it.eventName }.mapNotNull { emission ->
        val name = emission.eventName
        val ref = emission.sourceRef ?: at
        when {
            !zdl.hasEvent(name) -> if (flow.view != null) null else warning("event-missing", "Event '$name' is not in the ZDL of system ${command.system}.", ref)
            name !in method.withEvents -> warning("event-not-declared", "Event '$name' is emitted by '${command.name}', but its method does not declare it in withEvents.", ref)
            else -> null
        }
    }

    private fun warning(rule: String, message: String, ref: SourceRef = at) = ZflZdlUsageFinding("zfl.zdl.$rule", message, Severity.WARNING, ref)
}
