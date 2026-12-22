package io.zenwave360.language.zdl.statemachine

import io.zenwave360.language.zdl.ZdlModel

/** What an answer of a command is, from the method of its ZDL (spec:dsl-kotlin/zfl-language#zfl-x8). */
enum class ZdlAnswerKind {
    /** The return type, a `returns` or an event of a `@success`: the command takes its row. */
    SUCCESS,

    /** Another type of the union or the type of one of its fields, the `error` or an event of a `@failure`: no state changes, unless its `@failure` has a `to`. */
    FAILURE,

    /** The type of a field of the `output` returned: the ZDL does not say whether it failed, it takes the row. */
    WRAPPED,

    /** None of them: the method cannot answer it. */
    UNKNOWN,
}

/**
 * What a method of a ZDL can answer (spec:dsl-kotlin/zfl-language#zfl-x8), one reading for the explorer, the walk and the linter: the types it
 * returns when it succeeds, [results]; the types it fails with, [failures]; the events of each way it succeeds, [successes], all
 * the [events] of a success and the [failureEvents]; and the types of the fields of the output it returns, [wrapped], and of those it fails
 * with, [failureParts], by failure. A type of a field that is an output or an entity, and no list, is an answer of its own: [parts].
 */
data class ZdlCommandAnswers(
    val results: List<String>,
    val failures: List<String>,
    val successes: List<List<String>>,
    val events: List<String>,
    val failureEvents: List<String>,
    val wrapped: List<String>,
    val failureParts: Map<String, List<String>>,
    val parts: Set<String>,
    private val failing: List<ZdlCommandOutcome>,
) {
    fun kindOf(name: String): ZdlAnswerKind = when (name) {
        in results -> ZdlAnswerKind.SUCCESS
        in failures -> ZdlAnswerKind.FAILURE
        in events -> ZdlAnswerKind.SUCCESS
        in failureEvents -> ZdlAnswerKind.FAILURE
        in wrapped -> ZdlAnswerKind.WRAPPED
        else -> if (failureParts.values.any { name in it }) ZdlAnswerKind.FAILURE else ZdlAnswerKind.UNKNOWN
    }

    /** The names that a failure answered as one of [names] goes by in its `@failure`: its error, for a field of its output, or its event. */
    fun failuresNamed(names: Collection<String>): Set<String> =
        names.filter { kindOf(it) == ZdlAnswerKind.FAILURE }.flatMap { name -> if (name in failures || name in failureEvents) listOf(name) else failureParts.filterValues { name in it }.keys }.toSet()

    private fun allParts(fields: List<String>?, names: Collection<String>): Boolean = fields.orEmpty().filter { it in parts }.let { it.isNotEmpty() && names.containsAll(it) }

    /** The events of each way to succeed that none of [names] answers: a result answers all of them, and so do all the parts of it together. */
    fun unansweredSuccesses(names: Collection<String>): List<List<String>> =
        if (results.any { it in names } || allParts(wrapped, names)) emptyList()
        else successes.filter { way -> way.none { it in names && kindOf(it) == ZdlAnswerKind.SUCCESS } }.distinct()

    /** The names of each way to fail that none of [names] answers: its error or, when it has none, its events. */
    fun unansweredFailures(names: Collection<String>): List<List<String>> {
        fun ZdlCommandOutcome.heard() = events.any { it in names && it in failureEvents }
        val errors = failures.filter { failure -> failure !in names && !allParts(failureParts[failure], names) && failing.filter { it.error == failure }.let { ways -> ways.isEmpty() || !ways.all { it.heard() } } }
        val silent = failing.filter { it.error == null && !it.heard() }.map { way -> way.events.filter { it in failureEvents } }.filter { it.isNotEmpty() }
        return (errors.map { listOf(it) } + silent).distinct()
    }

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
            fun typesOf(fields: List<Map<*, *>>) = fields.mapNotNull { it["type"] as? String }.distinct()
            val returned = returnType?.let(::fieldsOf).orEmpty()
            val failed = failures.associateWith(::fieldsOf).filterValues { it.isNotEmpty() }
            return ZdlCommandAnswers(
                results = (listOfNotNull(returnType) + outcomes.filter { it.success }.mapNotNull { it.returns } - failures.toSet()).distinct(),
                failures = failures,
                successes = successes,
                events = (succeeding + (withEvents.flatten() - refused)).distinct(),
                failureEvents = (refused - succeeding).toList(),
                wrapped = typesOf(returned),
                failureParts = failed.mapValues { typesOf(it.value) },
                parts = typesOf((returned + failed.values.flatten()).filter { it["isArray"] != true }).filter { it in model.getOutputs() || it in model.getEntities() }.toSet(),
                failing = outcomes.filter { !it.success },
            )
        }

        /** What [command] of [service] of [system] answers; of any service, or any system, when they are null. Null when the ZDL or the method cannot be read. */
        fun of(zdls: Map<String, ZdlModel>, system: String?, service: String?, command: String): ZdlCommandAnswers? =
            methodOf(zdls, system, service, command)?.let { (method, model) -> of(method, model) }

        /**
         * The method [command]. When several have the name, as neither the system nor the service says which, the first by the name of its system, one
         * with a `@transition` before the others: the one whose rows the command takes.
         */
        internal fun methodOf(zdls: Map<String, ZdlModel>, system: String?, service: String?, command: String): Pair<Map<*, *>, ZdlModel>? {
            val models = if (system == null) zdls.entries.sortedBy { it.key }.map { it.value } else listOfNotNull(zdls[system])
            val found = models.flatMap { model ->
                (model["services"] as? Map<*, *>).orEmpty().filterKeys { service == null || it == service }.values
                    .mapNotNull { ((it as? Map<*, *>)?.get("methods") as? Map<*, *>)?.get(command) as? Map<*, *> }.map { it to model }
            }
            return found.firstOrNull { (method, _) -> (method["optionsList"] as? List<*>).orEmpty().any { (it as? Map<*, *>)?.get("name") == "transition" } } ?: found.firstOrNull()
        }
    }
}
