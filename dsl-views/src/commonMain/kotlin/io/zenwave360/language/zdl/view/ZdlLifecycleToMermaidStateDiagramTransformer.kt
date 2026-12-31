package io.zenwave360.language.zdl.view

import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.zdl.statemachine.ZdlCommandOutcomes
import io.zenwave360.language.zdl.statemachine.ZdlStateMachine
import io.zenwave360.language.zdl.statemachine.ZdlStateMachineCheck
import io.zenwave360.language.zdl.statemachine.ZdlStateMachineSeverity
import io.zenwave360.language.zdl.statemachine.ZdlStateMachines

/**
 * The lifecycle of an aggregate as a Mermaid `stateDiagram-v2`.
 *
 * The aggregate must declare `@lifecycle(field, initial)` on its root entity (or aggregate) and at
 * least one method with `@transition(from?, to)` in the services `for` it, or in its aggregate
 * block. Rules:
 * - `from` and `to` may each be one value or a list: one edge per (from, to) pair, but for the ones that the outcomes leave out.
 * - No `from` is a creation: `[*] --> to`. If no creation targets the `initial` state, `[*] --> initial` is added.
 * - The same (from, to) pair from several methods is one edge, labels joined with `, `. Self-loops are kept.
 * - A state with no outgoing edge is terminal: `state --> [*]`.
 * - The edge label is the method name.
 *
 * Given the parsed model, each result also carries [AggregateLifecycle.styledMermaid] and [AggregateLifecycle.problems]
 * (spec:dsl-kotlin/state-machines#fv-r7): the same diagram with every state of the enum, unreachable states dashed,
 * faulty transitions and states red, and the FV-R3 warnings of that aggregate. [AggregateLifecycle.mermaid] stays the plain one.
 */
class ZdlLifecycleToMermaidStateDiagramTransformer {

    /** One entry per aggregate that has a lifecycle with transitions. */
    fun transform(model: ZdlModel): List<AggregateLifecycle> {
        val machines = ZdlStateMachines.of(model).associateBy { it.entity }
        return ZdlDomain(model).let { domain ->
            domain.aggregates.mapNotNull { aggregate ->
                transform(domain, aggregate)?.let { plain ->
                    val machine = machines[aggregate.root] ?: return@let plain
                    plain.copy(styledMermaid = styled(machine), problems = problemsOf(machine, model))
                }
            }
        }
    }

    fun transform(domain: ZdlDomain): List<AggregateLifecycle> = domain.aggregates.mapNotNull { transform(domain, it) }

    /** Null when the aggregate has no lifecycle or no transition. */
    fun transform(domain: ZdlDomain, aggregate: ZdlAggregate): AggregateLifecycle? {
        val lifecycle = aggregate.lifecycle ?: return null
        val methods = domain.services
            .filter { s -> s.aggregates.any { it == aggregate.name || it == aggregate.root } }
            .flatMap { it.methods } + aggregate.commands
        val transitions = methods.mapNotNull { m -> m.transition?.let { m.name to it } }
        if (transitions.isEmpty()) return null

        // (from or null for creation) -> to, with the labels of every method that makes that move
        val edges = linkedMapOf<Pair<String?, String>, MutableList<String>>()
        for ((method, t) in transitions) {
            for (from in t.from.ifEmpty { listOf(null) }) {
                for (to in t.to) {
                    if (from != null && (from to to) in t.leftOut) continue
                    val labels = edges.getOrPut(from to to) { mutableListOf() }
                    if (method !in labels) labels += method
                }
            }
        }
        val initial = lifecycle.initial
        val states = linkedSetOf<String>()
        for ((pair, _) in edges) { pair.first?.let { states += it }; states += pair.second }
        if (initial != null) states += initial
        val outgoing = edges.keys.mapNotNull { it.first }.toSet()

        val mermaid = buildString {
            append(MermaidLight.FRONT_MATTER)
            append("stateDiagram-v2\n")
            for (s in states) {
                if (stateId(s) != s) append("    state \"").append(s.replace("\"", "")).append("\" as ").append(stateId(s)).append('\n')
            }
            if (initial != null && edges.keys.none { it.first == null && it.second == initial }) {
                append("    [*] --> ").append(stateId(initial)).append('\n')
            }
            for ((pair, labels) in edges) {
                append("    ").append(pair.first?.let { stateId(it) } ?: "[*]").append(" --> ").append(stateId(pair.second))
                    .append(" : ").append(labels.joinToString(", ")).append('\n')
            }
            for (s in states) if (s !in outgoing) append("    ").append(stateId(s)).append(" --> [*]\n")
        }
        return AggregateLifecycle(aggregate.name, aggregate.root, lifecycle.field, initial, mermaid)
    }

    /** Transitions of a method that leaves the same state twice: every edge of them is faulty. */
    private fun leavingTwice(machine: ZdlStateMachine) = machine.findings
        .filter { it.check == ZdlStateMachineCheck.SAME_STATE_LEFT_TWICE }.map { it.path }.toSet()

    private fun problemsOf(machine: ZdlStateMachine, model: ZdlModel): List<LifecycleProblem> {
        val found = machine.findings.filter { it.severity == ZdlStateMachineSeverity.WARNING }
            .map { LifecycleProblem(it.check.name, it.message, it.value) }
        // states outside the enum in the last `@transition` of a method are errors of the validator, not findings, but are drawn red
        val outside = machine.transitions.flatMap { it.from + it.to }.filter { it !in machine.states }.distinct()
            .filter { state -> found.none { it.state == state } }
            .map { LifecycleProblem(ZdlStateMachineCheck.STATE_NOT_IN_ENUM.name, "$it is not a state of ${machine.entity} (${machine.enumName}).", it) }
        return found + outside + outcomeProblems(machine, model)
    }

    /**
     * The warnings of spec:dsl-kotlin/command-outcomes#co-r6 on the methods that change this machine's entity, with or without
     * `@transition`, listed with the FV-R3 ones.
     */
    private fun outcomeProblems(machine: ZdlStateMachine, model: ZdlModel): List<LifecycleProblem> {
        val methods = mutableSetOf<String>()
        (model["services"] as? Map<*, *>).orEmpty().forEach { (serviceName, service) ->
            val aggregates = ((service as? Map<*, *>)?.get("aggregates") as? List<*>).orEmpty().map { it.toString() }
            ((service as? Map<*, *>)?.get("methods") as? Map<*, *>).orEmpty().forEach { (name, method) ->
                if (method is Map<*, *> && ZdlStateMachines.targetEntity(model, aggregates, method) == machine.entity) methods += "services.$serviceName.methods.$name"
            }
        }
        model.getAggregates().filter { (_, aggregate) -> (aggregate as? Map<*, *>)?.get("aggregateRoot") == machine.entity }.forEach { (aggregateName, aggregate) ->
            ((aggregate as? Map<*, *>)?.get("commands") as? Map<*, *>).orEmpty().keys.forEach { methods += "aggregates.$aggregateName.commands.$it" }
        }
        return ZdlCommandOutcomes.warnings(model).filter { warning ->
            val path = warning["path"].toString()
            methods.any { path == it || path.startsWith("$it.") }
        }.map { LifecycleProblem("OUTCOME", it["message"].toString(), null) }
    }

    private fun styled(machine: ZdlStateMachine): String {
        val twice = leavingTwice(machine)
        // (from or null for creation) -> to, with the labels of every method that makes that move
        val edges = linkedMapOf<Pair<String?, String>, MutableList<String>>()
        val faultyEdges = mutableSetOf<Pair<String?, String>>()
        for (t in machine.transitions) {
            for (from in t.from.ifEmpty { listOf(null) }) for (to in t.to) {
                if (t.leavesOut(from, to)) continue
                val key = from to to
                val labels = edges.getOrPut(key) { mutableListOf() }
                // spec:dsl-kotlin/command-outcomes#co-r11: with outcomes, one label per outcome of this pair; one with no outcome is faulty when its `to` or its `from` has none
                val covering = t.outcomes.filter { it.to == to && it.from.let { f -> f == null || (from != null && from in f) } }
                val named = if (t.outcomes.isEmpty()) listOf(t.method)
                else covering.map { o -> if (o.success) "${t.method} ✓" else "${t.method} ✗" + (o.error?.let { " $it" } ?: "") }.distinct().ifEmpty { listOf(t.method) }
                named.filter { it !in labels }.forEach { labels += it }
                if (t.path in twice || from?.let { it !in machine.states } == true || to !in machine.states) faultyEdges += key
                if (t.outcomes.isNotEmpty() && covering.isEmpty()) faultyEdges += key
            }
        }
        val initial = machine.initial?.takeIf { it in machine.states }
        val states = linkedSetOf<String>()
        states += machine.states
        for (pair in edges.keys) { pair.first?.let { states += it }; states += pair.second }
        val outgoing = edges.keys.mapNotNull { it.first }.toSet()
        val incoming = edges.keys.map { it.second }.toSet()
        val faultyStates = states.filter { it !in machine.states }
        return buildString {
            append(MermaidLight.FRONT_MATTER)
            append("stateDiagram-v2\n")
            append("    classDef unreachable fill:#ffffff,color:#111111,stroke:#888888,stroke-dasharray:5 5\n")
            append("    classDef faulty fill:#ffe5e5,color:#b00020,stroke:#d32f2f,stroke-width:2px\n")
            for (s in states) {
                // a state with no edge is declared, or it would not be drawn
                if (stateId(s) != s || (s !in outgoing && s !in incoming && s != initial)) {
                    append("    state \"").append(s.replace("\"", "")).append("\" as ").append(stateId(s)).append('\n')
                }
            }
            if (initial != null && edges.keys.none { it.first == null && it.second == initial }) {
                append("    [*] --> ").append(stateId(initial)).append('\n')
            }
            for ((pair, labels) in edges) {
                append("    ").append(pair.first?.let { stateId(it) } ?: "[*]").append(" --> ").append(stateId(pair.second))
                    .append(" : ").append(labels.joinToString(", ")).append(if (pair in faultyEdges) " \u26A0" else "").append('\n')
            }
            for (s in states) if (s !in outgoing && (s in incoming || s == initial)) append("    ").append(stateId(s)).append(" --> [*]\n")
            for (s in machine.unreachable.filter { it !in faultyStates }) append("    class ").append(stateId(s)).append(" unreachable\n")
            if (faultyStates.isNotEmpty()) append("    class ").append(faultyStates.joinToString(",") { stateId(it) }).append(" faulty\n")
        }
    }

    private fun stateId(state: String): String {
        val id = state.replace(Regex("[^A-Za-z0-9_]"), "_").ifEmpty { "_" }
        return if (id.lowercase() in RESERVED) id + "_" else id
    }

    private companion object {
        val RESERVED = setOf("state", "end", "note", "direction", "class", "classdef", "style", "click", "default", "as")
    }
}

/** The state diagram of one aggregate with the field that holds the state. */
data class AggregateLifecycle(
    val aggregate: String,
    val root: String,
    val field: String,
    val initial: String?,
    val mermaid: String,
    /** [mermaid] with every state of the enum, unreachable states dashed and faulty ones red (equals [mermaid] when no state machine could be built). */
    val styledMermaid: String = mermaid,
    /** The FV-R3 warnings of this aggregate, for the list under the diagram. */
    val problems: List<LifecycleProblem> = emptyList(),
) {
    /** "Field `status`, initial `CREATED`." (the initial part is left out when not declared). */
    val caption: String
        get() = "Field `${this.field}`" + (initial?.let { ", initial `$it`" } ?: "") + "."
}

/** One finding of the lifecycle's structural checks: [check] is the name of the check, [state] the state it is about. */
data class LifecycleProblem(val check: String, val message: String, val state: String?)
