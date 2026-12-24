package io.zenwave360.language.zdl.statemachine

import io.zenwave360.language.zdl.ZdlModel
import kotlinx.serialization.Serializable

/**
 * One `@success` or `@failure` of a service method or aggregate command (spec:dsl-kotlin/command-outcomes#co-r4).
 * [from] null holds where a `@transition` row of the method leads to its [to], everywhere without one; [to] null leaves the state unchanged.
 */
@Serializable
data class ZdlCommandOutcome(
    val success: Boolean,
    val from: List<String>?,
    val to: String?,
    val returns: String?,
    val error: String?,
    val events: List<String>,
    /** Model path of the annotation, a key of the model's locations. */
    val path: String,
)

/** The warnings of spec:dsl-kotlin/command-outcomes#co-r6, and the outcomes of a method as typed values. */
object ZdlCommandOutcomes {

    private class Row(val from: List<String>, val to: List<String>)

    private class Command(val owner: String, val name: String, val path: String, val method: Map<*, *>, val service: Boolean)

    fun outcomesOf(method: Map<*, *>, methodPath: String): List<ZdlCommandOutcome> =
        (method["outcomes"] as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }.map { o ->
            ZdlCommandOutcome(
                success = o["kind"] == "success",
                from = (o["from"] as? List<*>)?.map { it.toString() },
                to = o["to"] as? String,
                returns = o["returns"] as? String,
                error = o["error"] as? String,
                events = (o["events"] as? List<*>).orEmpty().map { it.toString() },
                path = "$methodPath.optionsList.${o["optionIndex"]}",
            )
        }

    fun warnings(model: ZdlModel): List<MutableMap<String, Any?>> = commands(model).flatMap { findings(it) }.map { (path, message) ->
        mutableMapOf("path" to path, "location" to model.locationOf(path), "value" to null, "message" to message, "severity" to "WARNING")
    }

    private fun commands(model: ZdlModel): List<Command> {
        val services = (model["services"] as? Map<*, *>).orEmpty().flatMap { (serviceName, service) ->
            ((service as? Map<*, *>)?.get("methods") as? Map<*, *>).orEmpty().mapNotNull { (name, method) ->
                Command(serviceName.toString(), name.toString(), "services.$serviceName.methods.$name", method as? Map<*, *> ?: return@mapNotNull null, true)
            }
        }
        val aggregates = model.getAggregates().flatMap { (aggregateName, aggregate) ->
            ((aggregate as? Map<*, *>)?.get("commands") as? Map<*, *>).orEmpty().mapNotNull { (name, command) ->
                Command(aggregateName, name.toString(), "aggregates.$aggregateName.commands.$name", command as? Map<*, *> ?: return@mapNotNull null, false)
            }
        }
        return services + aggregates
    }

    private fun rows(method: Map<*, *>): List<Row> = (method["optionsList"] as? List<*>).orEmpty().mapNotNull { option ->
        val option = option as? Map<*, *> ?: return@mapNotNull null
        if (option["name"] != "transition") return@mapNotNull null
        val value = option["value"] as? Map<*, *> ?: return@mapNotNull null
        Row(states(value["from"]), states(value["to"]))
    }

    private fun states(value: Any?): List<String> = when (value) {
        is List<*> -> value.filterNotNull().map { it.toString() }
        null -> emptyList()
        else -> listOf(value.toString())
    }

    private fun events(method: Map<*, *>): List<String> = (method["withEvents"] as? List<*>).orEmpty()
        .flatMap { if (it is List<*>) it.filterNotNull() else listOfNotNull(it) }.map { it.toString() }.distinct()

    private fun findings(command: Command): List<Pair<String, String>> {
        val outcomes = outcomesOf(command.method, command.path)
        if (outcomes.isEmpty()) return emptyList()
        val name = command.name
        val rows = rows(command.method)
        val events = events(command.method)
        val errors = (command.method["errors"] as? List<*>).orEmpty().mapNotNull { (it as? Map<*, *>)?.get("name") as? String }
        val commitOn = (command.method["commitOn"] as? List<*>).orEmpty().map { it.toString() }
        val returnType = command.method["returnType"] as? String
        val found = mutableListOf<Pair<String, String>>()

        outcomes.forEach { o ->
            val at = o.path
            val kind = if (o.success) "@success" else "@failure"
            if (o.success && o.error != null) found += at to "$name: @success has no error; ${o.error} goes in a @failure."
            if (!o.success && o.error != null && o.returns != null) found += at to "$name: a @failure has returns or error, not both."
            if (!command.service && (o.returns != null || o.error != null)) found += at to "$name: an aggregate command has no return type or errors."
            if (o.to != null) {
                // each `from` may come from a different row (spec:dsl-kotlin/command-outcomes#co-r5)
                val fits = if (o.from == null) rows.any { o.to in it.to } else o.from.all { f -> rows.any { row -> o.to in row.to && f in row.from } }
                if (!fits) found += at to "$name: $kind ${o.from?.joinToString(prefix = "from ", postfix = " ").orEmpty()}to ${o.to} is not a pair of its @transition."
            }
            // without `to`, any `from` is valid: outside every row it declares a rejection (spec:dsl-kotlin/command-outcomes#co-r10)
            o.events.filter { it !in events }.forEach { found += at to "$name: $it is not in withEvents." }
            if (command.service && o.returns != null && o.returns != returnType) found += at to "$name: returns ${o.returns}, but the method returns ${returnType ?: "void"}."
            if (o.error != null && o.error !in errors) found += at to "$name: ${o.error} is not an error of the method."
            if (!o.success && o.error != null && o.error !in commitOn) {
                if (o.to != null) found += at to "$name: ${o.to} is not saved: ${o.error} rolls back (add it to @commitOn)."
                else if (o.events.isNotEmpty()) found += at to "$name: ${o.events.joinToString()} are not published: ${o.error} rolls back (add it to @commitOn)."
            }
        }

        // coverage, once a method has outcomes
        val methodPath = command.path
        rows.forEach { row ->
            row.to.forEach { to ->
                val starts = row.from.ifEmpty { listOf(null) }
                starts.forEach { from ->
                    val covered = outcomes.any { o -> o.to == to && (o.from == null || (from != null && from in o.from)) }
                    if (!covered) found += methodPath to "$name: $to${from?.let { " from $it" }.orEmpty()} has no outcome."
                }
            }
        }
        events.filter { e -> outcomes.none { e in it.events } }.forEach { found += methodPath to "$name: event $it has no outcome." }
        errors.filter { e -> outcomes.none { !it.success && it.error == e } }.forEach { found += methodPath to "$name: error $it has no outcome." }

        outcomes.forEachIndexed { i, o ->
            // overlapping `from` (an omitted one is of the states whose row leads to the `to`, or of every state without it), same `to` and events: two branches no run can tell apart;
            // rejections (no `to`) are told apart by their error
            fun overlaps(a: List<String>?, b: List<String>?) = a == null || b == null || a.any { it in b }
            fun statesOf(o: ZdlCommandOutcome) = o.from ?: o.to?.let { to -> rows.filter { to in it.to }.flatMap { it.from.ifEmpty { listOf("") } } }
            val same = outcomes.subList(0, i).any { overlaps(statesOf(it), statesOf(o)) && it.to == o.to && it.events.toSet() == o.events.toSet() && (o.to != null || it.error == o.error) }
            if (same) found += o.path to "$name: two outcomes with the same from, to and events."
        }
        return found.distinct()
    }
}
