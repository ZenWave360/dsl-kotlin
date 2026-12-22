package io.zenwave360.language.zdl.statemachine

import io.zenwave360.language.zdl.ZdlModel

/** What an answer of a command is, from the method of its ZDL (spec:dsl-kotlin/zfl-language#zfl-x8). */
enum class ZdlAnswerKind {
    /** The return type, a `returns` or an event of a `@success`: the command takes its row. */
    SUCCESS,

    /** Another type of the union, the `error` or an event of a `@failure`: no state changes, unless its `@failure` has a `to`. */
    FAILURE,

    /** The type of a field of the `output` returned, or of one of the union: the ZDL does not say whether it failed, it takes the row. */
    WRAPPED,

    /** None of them: the method cannot answer it. */
    UNKNOWN,
}

/**
 * What a method of a ZDL can answer (spec:dsl-kotlin/zfl-language#zfl-x8), one reading for the explorer, the walk and the linter: the types it
 * returns when it succeeds, [results]; the types it fails with, [failures]; the events of each way it succeeds, [successes], all
 * the [events] of a success and the [failureEvents]; the types of the fields of its outputs, [wrapped], and of them the outputs
 * and entities of the one it returns that are not lists, [parts], each an answer of its own.
 */
data class ZdlCommandAnswers(
    val results: List<String>,
    val failures: List<String>,
    val successes: List<List<String>>,
    val events: List<String>,
    val failureEvents: List<String>,
    val wrapped: List<String>,
    val parts: List<String>,
) {
    fun kindOf(name: String): ZdlAnswerKind = when (name) {
        in results -> ZdlAnswerKind.SUCCESS
        in failures -> ZdlAnswerKind.FAILURE
        in events -> ZdlAnswerKind.SUCCESS
        in failureEvents -> ZdlAnswerKind.FAILURE
        in wrapped -> ZdlAnswerKind.WRAPPED
        else -> ZdlAnswerKind.UNKNOWN
    }

    /** The events of each way to succeed that none of [names] answers: a result answers all of them, and so do all the [parts] together. */
    fun unanswered(names: Collection<String>): List<List<String>> =
        if (results.any { it in names } || parts.isNotEmpty() && names.containsAll(parts)) emptyList()
        else successes.filter { way -> way.none { it in names && kindOf(it) == ZdlAnswerKind.SUCCESS } }.distinct()

    /** Every name it can answer, for messages. */
    val names: List<String> get() = (results + failures + events + failureEvents + parts).distinct()

    companion object {
        fun of(method: Map<*, *>, model: ZdlModel): ZdlCommandAnswers {
            val outcomes = ZdlCommandOutcomes.outcomesOf(method, "")
            val returnType = method["returnType"] as? String
            val errors = (method["errors"] as? List<*>).orEmpty().mapNotNull { (it as? Map<*, *>)?.get("name") as? String }
            val failures = (errors + outcomes.filter { !it.success }.mapNotNull { it.error }).distinct() - setOfNotNull(returnType)
            // `withEvents A [B | C]`: A always, and B or C
            val withEvents = (method["withEvents"] as? List<*>).orEmpty().fold(listOf(emptyList<String>())) { ways, event ->
                val alternatives = if (event is List<*>) event.filterNotNull() else listOfNotNull(event)
                if (alternatives.isEmpty()) ways else ways.flatMap { way -> alternatives.map { way + it.toString() } }
            }
            val refused = outcomes.filter { !it.success }.flatMap { it.events }.toSet()
            val successes = outcomes.filter { it.success }.map { it.events }.ifEmpty { withEvents.filter { way -> way.isEmpty() || way.any { it !in refused } }.ifEmpty { listOf(emptyList()) } }
            val succeeding = successes.flatten().toSet()
            fun fieldsOf(type: String) = ((model.getOutputs()[type] as? Map<*, *>)?.get("fields") as? Map<*, *>).orEmpty().values.mapNotNull { it as? Map<*, *> }
            fun typeOf(field: Map<*, *>) = field["type"] as? String
            return ZdlCommandAnswers(
                results = (listOfNotNull(returnType) + outcomes.filter { it.success }.mapNotNull { it.returns } - failures.toSet()).distinct(),
                failures = failures,
                successes = successes,
                events = (succeeding + (withEvents.flatten() - refused)).distinct(),
                failureEvents = (refused - succeeding).toList(),
                wrapped = (listOfNotNull(returnType) + errors).flatMap(::fieldsOf).mapNotNull(::typeOf).distinct(),
                parts = returnType?.let(::fieldsOf).orEmpty().filter { it["isArray"] != true }.mapNotNull(::typeOf).filter { it in model.getOutputs() || it in model.getEntities() }.distinct(),
            )
        }

        /** What [command] of [service] of [system] answers; of any service, or any system, when they are null. Null when the ZDL or the method cannot be read. */
        fun of(zdls: Map<String, ZdlModel>, system: String?, service: String?, command: String): ZdlCommandAnswers? =
            methodOf(zdls, system, service, command)?.let { (method, model) -> of(method, model) }

        internal fun methodOf(zdls: Map<String, ZdlModel>, system: String?, service: String?, command: String): Pair<Map<*, *>, ZdlModel>? =
            (if (system == null) zdls.values else listOfNotNull(zdls[system])).firstNotNullOfOrNull { model ->
                (model["services"] as? Map<*, *>).orEmpty().filterKeys { service == null || it == service }.values
                    .firstNotNullOfOrNull { ((it as? Map<*, *>)?.get("methods") as? Map<*, *>)?.get(command) as? Map<*, *> }?.let { it to model }
            }
    }
}
