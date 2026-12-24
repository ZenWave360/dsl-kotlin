package io.zenwave360.language.zdl.statemachine

import io.zenwave360.language.zdl.ZdlModel
import kotlinx.serialization.Serializable

/**
 * The state machine of an entity with `@lifecycle(field, initial)`: the states are the values of the field's enum, and
 * the transitions are the `@transition(from?, to)` of the service methods on that entity, and of the commands of its
 * `aggregate` block
 * (spec:dsl-kotlin/state-machines#fv-r3). [findings] are the checks of the lifecycle on its own.
 */
@Serializable
data class ZdlStateMachine(
    val entity: String,
    val field: String,
    val enumName: String,
    val states: List<String>,
    val initial: String?,
    val transitions: List<ZdlTransition>,
    /** States that cannot be reached from [initial] (or from a creating transition). */
    val unreachable: List<String>,
    /** Reachable states that no transition leaves. */
    val terminal: List<String>,
    val findings: List<ZdlStateMachineFinding>,
    /** Model path of the `@lifecycle` annotation, a key of the model's locations. */
    val path: String,
)

/**
 * One `@transition` of a service method, or of a command of an `aggregate` block when [aggregate] is true, [service] then
 * naming the aggregate. An empty [from] creates the entity. An empty [to] keeps the state.
 */
@Serializable
data class ZdlTransition(
    val service: String,
    val method: String,
    val from: List<String>,
    val to: List<String>,
    /** Model path of this `@transition`, a key of the model's locations. */
    val path: String,
    val aggregate: Boolean = false,
    /** The `@success`/`@failure` of the method, the same on each of its rows (spec:dsl-kotlin/command-outcomes#co-r9). */
    val outcomes: List<ZdlCommandOutcome> = emptyList(),
) {
    val creating: Boolean get() = from.isEmpty()

    /** Whether the [outcomes] leave out the pair [start], null for a creation, and [target] of this row, as each is in another (spec:dsl-kotlin/command-outcomes#co-r6). */
    fun leavesOut(start: String?, target: String): Boolean = ZdlOutcomeCoverage(from, to, outcomes).leavesOut(start, target)
}

@Serializable
enum class ZdlStateMachineCheck { STATE_NOT_IN_ENUM, UNREACHABLE, TERMINAL, SAME_STATE_LEFT_TWICE }

@Serializable
enum class ZdlStateMachineSeverity { INFO, WARNING }

@Serializable
data class ZdlStateMachineFinding(
    val check: ZdlStateMachineCheck,
    val severity: ZdlStateMachineSeverity,
    val message: String,
    val path: String,
    /** The offending state, or null. */
    val value: String? = null,
)

/**
 * Builds and checks the state machines of a parsed ZDL. A lifecycle whose field, enum or initial state is wrong is left
 * to [io.zenwave360.language.zdl.internal.ZdlModelValidator], which reports it as an error; so is a state outside the
 * enum in the last `@transition` of a method, the only one the validator reads.
 */
object ZdlStateMachines {

    fun of(model: ZdlModel): List<ZdlStateMachine> {
        val enums = model.getEnums()
        return model.getEntities().mapNotNull { (name, value) ->
            val entity = value as? Map<*, *> ?: return@mapNotNull null
            val lifecycle = (entity["lifecycle"] ?: (entity["options"] as? Map<*, *>)?.get("lifecycle")) as? Map<*, *>
                ?: return@mapNotNull null
            val field = lifecycle["field"] as? String ?: return@mapNotNull null
            val enumName = ((entity["fields"] as? Map<*, *>)?.get(field) as? Map<*, *>)?.get("type") as? String ?: return@mapNotNull null
            val states = ((enums[enumName] as? Map<*, *>)?.get("values") as? Map<*, *>)?.keys?.map { it.toString() } ?: return@mapNotNull null
            build(model, name, field, enumName, states, lifecycle["initial"] as? String)
        }
    }

    /** The FV-R3 findings as model problems: warnings, located at the annotation. Terminal states are not problems. */
    fun warnings(model: ZdlModel): List<MutableMap<String, Any?>> =
        of(model).flatMap { it.findings }.filter { it.severity == ZdlStateMachineSeverity.WARNING }.map {
            mutableMapOf(
                "path" to it.path,
                "location" to model.locationOf(it.path),
                "value" to it.value,
                "message" to it.message,
                "severity" to "WARNING",
            )
        }

    private fun build(model: ZdlModel, entity: String, field: String, enumName: String, states: List<String>, initial: String?): ZdlStateMachine {
        val path = lifecyclePath(model, entity)
        val transitions = transitionsOf(model, entity)
        val findings = mutableListOf<ZdlStateMachineFinding>()

        // the validator reads only the last `@transition` of each method
        val lastOfMethod = transitions.groupBy { Triple(it.aggregate, it.service, it.method) }.values.map { it.last() }.toSet()
        transitions.filterNot { it in lastOfMethod }.forEach { transition ->
            (transition.from + transition.to).filter { it !in states }.distinct().forEach { state ->
                findings += ZdlStateMachineFinding(
                    ZdlStateMachineCheck.STATE_NOT_IN_ENUM, ZdlStateMachineSeverity.WARNING,
                    "${transition.method}: $state is not a state of $entity ($enumName).", transition.path, state,
                )
            }
        }

        val roots = listOfNotNull(initial?.takeIf { it in states }) + transitions.filter { it.creating }.flatMap { it.to }
        val reachable = mutableSetOf<String>()
        val queue = ArrayDeque(roots.filter { it in states })
        while (queue.isNotEmpty()) {
            val state = queue.removeFirst()
            if (!reachable.add(state)) continue
            transitions.filter { state in it.from }.forEach { transition -> queue += transition.to.filter { it in states && !transition.leavesOut(state, it) } }
        }
        val unreachable = if (initial == null || initial !in states) emptyList() else states.filter { it !in reachable }
        unreachable.forEach { state ->
            findings += ZdlStateMachineFinding(
                ZdlStateMachineCheck.UNREACHABLE, ZdlStateMachineSeverity.WARNING,
                "State $state of $entity cannot be reached from $initial.", path, state,
            )
        }

        val terminal = states.filter { it in reachable && transitions.none { transition -> it in transition.from } }
        terminal.forEach { state ->
            findings += ZdlStateMachineFinding(
                ZdlStateMachineCheck.TERMINAL, ZdlStateMachineSeverity.INFO,
                "State $state of $entity is terminal: no transition leaves it.", path, state,
            )
        }

        transitions.groupBy { Triple(it.aggregate, it.service, it.method) }.forEach { (_, ofMethod) ->
            ofMethod.forEachIndexed { index, transition ->
                val earlier = ofMethod.subList(0, index)
                val left = if (transition.creating) listOf(NONE).takeIf { earlier.any { it.creating } }.orEmpty()
                else transition.from.filter { state -> earlier.any { state in it.from } }.distinct()
                left.forEach { state ->
                    findings += ZdlStateMachineFinding(
                        ZdlStateMachineCheck.SAME_STATE_LEFT_TWICE, ZdlStateMachineSeverity.WARNING,
                        "${transition.method} has two transitions that leave ${if (state == NONE) "no state (create)" else state}.",
                        transition.path, state,
                    )
                }
            }
        }

        return ZdlStateMachine(entity, field, enumName, states, initial, transitions, unreachable, terminal, findings, path)
    }

    /**
     * Every `@transition` on [entity], in the order they are written: of the service methods that change it, then of the
     * commands of the `aggregate` blocks whose root it is.
     */
    fun transitionsOf(model: ZdlModel, entity: String): List<ZdlTransition> {
        val services = (model["services"] as? Map<*, *>).orEmpty().flatMap { (serviceName, service) ->
            val aggregates = ((service as? Map<*, *>)?.get("aggregates") as? List<*>).orEmpty().map { it.toString() }
            ((service as? Map<*, *>)?.get("methods") as? Map<*, *>).orEmpty().values.mapNotNull { it as? Map<*, *> }
                .filter { method -> targetEntity(model, aggregates, method) == entity }
                .flatMap { transitions(it, serviceName.toString(), "services.$serviceName.methods", aggregate = false) }
        }
        val aggregates = model.getAggregates().filter { (_, aggregate) -> (aggregate as? Map<*, *>)?.get("aggregateRoot") == entity }
            .flatMap { (aggregateName, aggregate) ->
                ((aggregate as? Map<*, *>)?.get("commands") as? Map<*, *>).orEmpty().values.mapNotNull { it as? Map<*, *> }
                    .flatMap { transitions(it, aggregateName, "aggregates.$aggregateName.commands", aggregate = true) }
            }
        return services + aggregates
    }

    private fun transitions(method: Map<*, *>, owner: String, ownerPath: String, aggregate: Boolean): List<ZdlTransition> {
        val methodName = method["name"].toString()
        val outcomes = ZdlCommandOutcomes.outcomesOf(method, "$ownerPath.$methodName")
        return (method["optionsList"] as? List<*>).orEmpty().mapIndexedNotNull { index, option ->
            val option = option as? Map<*, *> ?: return@mapIndexedNotNull null
            if (option["name"] != "transition") return@mapIndexedNotNull null
            val value = option["value"] as? Map<*, *> ?: return@mapIndexedNotNull null
            ZdlTransition(owner, methodName, states(value["from"]), states(value["to"]), "$ownerPath.$methodName.optionsList.$index", aggregate, outcomes)
        }
    }

    /**
     * The entity a service method changes, as the validator resolves it: the service's only aggregate, else the
     * aggregate that the method returns or takes. An aggregate block stands for its root entity.
     */
    fun targetEntity(model: ZdlModel, serviceAggregates: List<String>, method: Map<*, *>): String? {
        val aggregate = when {
            serviceAggregates.size == 1 -> serviceAggregates.single()
            method["returnType"] in serviceAggregates -> method["returnType"] as String
            method["parameter"] in serviceAggregates -> method["parameter"] as String
            else -> return null
        }
        if (model.getEntities().containsKey(aggregate)) return aggregate
        return (model.getAggregates()[aggregate] as? Map<*, *>)?.get("aggregateRoot") as? String
    }

    private fun lifecyclePath(model: ZdlModel, entity: String): String {
        val onEntity = ((model.getEntities()[entity] as? Map<*, *>)?.get("options") as? Map<*, *>)?.containsKey("lifecycle") == true
        if (onEntity) return "entities.$entity.options.lifecycle"
        val aggregate = model.getAggregates().entries.firstOrNull { (it.value as? Map<*, *>)?.get("aggregateRoot") == entity }?.key
        return aggregate?.let { "aggregates.$it.options.lifecycle" } ?: "entities.$entity"
    }


    private fun states(value: Any?): List<String> = when (value) {
        is List<*> -> value.map { it.toString() }
        null -> emptyList()
        else -> listOf(value.toString())
    }

    /** The state of an entity that does not exist yet, before a creating transition. */
    const val NONE = "none"
}

/** The location of [path], or of its nearest parent that has one. */
internal fun ZdlModel.locationOf(path: String): IntArray? {
    var candidate = path
    while (candidate.isNotEmpty()) {
        (getLocations()[candidate] as? IntArray)?.let { return it }
        candidate = candidate.substringBeforeLast('.', "")
    }
    return null
}
