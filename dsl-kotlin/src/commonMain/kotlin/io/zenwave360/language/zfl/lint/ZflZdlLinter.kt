package io.zenwave360.language.zfl.lint

import io.zenwave360.language.source.SourceRef
import io.zenwave360.language.zdl.ZdlLookup
import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.zdl.statemachine.ZdlAnswerKind
import io.zenwave360.language.zdl.statemachine.ZdlCommandAnswers
import io.zenwave360.language.zdl.statemachine.ZdlStateMachines
import io.zenwave360.language.zfl.semantic.Severity
import io.zenwave360.language.zfl.semantic.ZflCallStep
import io.zenwave360.language.zfl.semantic.ZflCallTarget
import io.zenwave360.language.zfl.semantic.ZflCommand
import io.zenwave360.language.zfl.semantic.ZflCondition
import io.zenwave360.language.zfl.semantic.ZflEndVariant
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.ZflNoopStep
import io.zenwave360.language.zfl.semantic.ZflSemanticDiagnostic
import io.zenwave360.language.zfl.semantic.ZflSemanticModel
import io.zenwave360.language.zfl.semantic.ZflSignalStep
import io.zenwave360.language.zfl.semantic.ZflView
import io.zenwave360.language.zfl.semantic.calls
import io.zenwave360.language.zfl.walk.ZflFlowWalk
import io.zenwave360.language.zfl.walk.ZflLifecycleWalker
import io.zenwave360.language.zfl.walk.zflWalkDiagnostics

/**
 * The cross-file findings of a ZFL, those of the walks included, the walks themselves, and what the flows use that their ZDLs lack:
 * [usage] is not in [diagnostics], and repeats nothing of it.
 */
data class ZflZdlLintResult(
    val diagnostics: List<ZflSemanticDiagnostic>,
    val walks: List<ZflFlowWalk>,
    val usage: List<ZflZdlUsageFinding> = emptyList(),
)

/**
 * Cross-file ZFL linter: checks a flow's view, timers and expected end states against the ZDLs of its systems, and walks
 * each variant over the lifecycles of the view (spec:dsl-kotlin/state-machines#fv-r4). The caller parses the ZDLs and maps
 * each system name of the ZFL to its model. Every finding is a warning, except an INFO for a system without a ZDL,
 * for a declared failure that a call does not handle and for a walk stopped at its bound.
 */
class ZflZdlLinter(private val walker: ZflLifecycleWalker = ZflLifecycleWalker()) {

    fun lint(model: ZflSemanticModel, zdls: Map<String, ZdlModel>): List<ZflSemanticDiagnostic> = check(model, zdls).diagnostics

    fun check(model: ZflSemanticModel, zdls: Map<String, ZdlModel>): ZflZdlLintResult {
        val result = mutableListOf<ZflSemanticDiagnostic>()
        val usedSystems = model.systems.keys + model.flows.flatMap { flow -> flow.commands.mapNotNull { it.system } + flow.commands.flatMap { it.calls() }.mapNotNull { it.target?.system } }
        usedSystems.filterNot(zdls::containsKey).distinct().forEach {
            result += ZflSemanticDiagnostic("System '$it' has no ZDL: its aggregates, events and commands are not checked.", Severity.INFO, null)
        }
        val index = ZdlIndex(zdls)
        fun failed(what: String, at: SourceRef?) = { reason: String -> result += ZflSemanticDiagnostic("$what: $reason.", Severity.WARNING, at) }
        model.flows.forEach { flow ->
            guarded(failed("Flow '${flow.name}' could not be checked against its ZDLs", flow.sourceRef)) { FlowLint(flow, index).run() }?.let { result += it }
        }
        val at = model.flows.firstNotNullOfOrNull { it.sourceRef }
        val walks = guarded(failed("The flows could not be walked over the lifecycles of their views", at)) { walker.walk(model, zdls) }.orEmpty()
        result += zflWalkDiagnostics(walks)
        var usage = emptyList<ZflZdlUsageFinding>()
        guarded({ usage = listOf(usageFailed(it, at)) }) { usage = zflZdlUsage(model, zdls, walks) }
        return ZflZdlLintResult(result, walks, usage)
    }

    private fun usageFailed(reason: String, at: SourceRef?) = ZflZdlUsageFinding(
        "zfl.zdl.check-failed", "What the flows use of their ZDLs could not be checked: $reason.", Severity.WARNING, at ?: SourceRef("<unknown>", 1, 1),
    )

    /** One part that fails is a finding, and does not take the others with it. */
    private fun <T : Any> guarded(failed: (String) -> Unit, part: () -> T): T? = try {
        part()
    } catch (e: Throwable) {
        failed((e.message ?: e.toString()).removeSuffix("."))
        null
    }

    private class FlowLint(val flow: ZflFlow, val zdl: ZdlIndex) {
        private val result = mutableListOf<ZflSemanticDiagnostic>()
        private val view: ZflView? = flow.view

        fun run(): List<ZflSemanticDiagnostic> {
            view?.let(::checkView)
            checkCorrelation()
            checkStartFields()
            checkTimers()
            checkEndStates()
            checkConditions()
            checkQualifiedCalls()
            checkAnswers()
            checkOmitted()
            return result
        }

        /** each member is an aggregate of a ZDL; each path exists and has the type of the key. */
        private fun checkView(view: ZflView) {
            val key = zdl.entity(view.keyAggregate)?.let { (model, entity) -> resolve(model, entity, view.keyPath) }
            when {
                key == null -> Unit
                key.missing != null -> warn("Key '${view.keyAggregate}.${view.keyPath.joinToString(".")}' of view '${view.name}' does not exist: ${key.missing}.", view.sourceRef)
                !key.unique -> warn("Key '${view.keyAggregate}.${view.keyPath.joinToString(".")}' of view '${view.name}' is not unique.", view.sourceRef)
            }
            view.members.forEach { member ->
                val found = zdl.entity(member.aggregate)
                if (found == null) {
                    warn("Aggregate '${member.aggregate}' of view '${view.name}' is in no ZDL of the flow's systems.", member.sourceRef)
                    return@forEach
                }
                if (member.path.isEmpty()) return@forEach
                val path = "${member.aggregate}.${member.path.joinToString(".")}"
                val field = resolve(found.first, found.second, member.path)
                when {
                    field.missing != null -> warn("Path '$path' of view '${view.name}' does not exist: ${field.missing}.", member.sourceRef)
                    key != null && key.missing == null && !sameType(key.type, field.type) ->
                        warn("Path '$path' of view '${view.name}' is ${field.type}, but the key is ${key.type}.", member.sourceRef)
                    !member.many && !field.unique ->
                        warn("'$path' is not unique, so there may be several ${member.aggregate} per key: write '${member.aggregate}[]'.", member.sourceRef)
                }
            }
        }

        /** an event correlates by the key, or by `<member>Id` resolved through the member's path. */
        private fun checkCorrelation() {
            val view = view ?: return
            val names = correlationFields(view)
            val starts = flow.starts.map { it.name }.toSet()
            // a call response that nothing publishes is not an event of the flow: `emits response E` is published
            val published = flow.commands.flatMap { it.publishedEvents() }.toSet()
            val responses = flow.commands.flatMap { it.responses }.toSet() - published
            val used = (flow.events.map { it.name } + flow.policies.flatMap { it.triggers } +
                flow.timers.flatMap { listOfNotNull(it.after) + it.unless } + flow.end.endOutcomes.values.flatten())
                .distinct().filterNot { it in starts || it in responses }
            used.forEach { name ->
                val fields = zdl.eventFields(name)
                when {
                    fields == null -> warn("Event '$name' cannot be correlated: no ZDL of the flow's systems declares it.", flow.sourceRef)
                    names.none { it in fields } -> warn(
                        "Event '$name' cannot be correlated with view '${view.name}': it carries none of ${names.joinToString(", ") { "'$it'" }}.",
                        flow.sourceRef,
                    )
                }
            }
        }

        private fun correlationFields(view: ZflView): List<String> = buildList {
            if (view.keyPath.size == 1 && view.keyField != "id") add(view.keyField)
            add(lowerFirst(view.keyAggregate) + "Id")
            view.members.filter { it.aggregate != view.keyAggregate }.forEach { add(lowerFirst(it.aggregate) + "Id") }
        }.distinct()

        /**
         * a `start` field that a later command takes as input reaches it, in the triggering event or in
         * a view aggregate. Otherwise it is lost after the command that emitted that event.
         */
        private fun checkStartFields() {
            val startFields = flow.starts.flatMap { it.fields.keys }.toSet()
            if (startFields.isEmpty()) return
            val viewFields = view?.members.orEmpty().flatMap { member -> zdl.entity(member.aggregate)?.let { (model) -> fields(model, member.aggregate) }.orEmpty() }.toSet()
            val triggered = flow.policies.flatMap { policy -> policy.triggers.map { policy.command to it } } +
                flow.timers.map { it.command to it.after }
            val reported = mutableSetOf<String>()
            triggered.forEach { (commandName, trigger) ->
                val command = flow.commands.firstOrNull { it.name == commandName } ?: return@forEach
                val inputFields = zdl.inputFields(command.system, command.name) ?: return@forEach
                inputFields.filter { it in startFields && it !in viewFields }.forEach { field ->
                    // a start carries its own fields; an event the ZDLs do not declare is reported by the correlation check
                    val carried = when {
                        trigger == null -> false
                        flow.starts.any { it.name == trigger } -> true
                        else -> zdl.eventFields(trigger)?.let { field in it } ?: true
                    }
                    if (carried || !reported.add("$field/$trigger/$commandName")) return@forEach
                    val emitters = flow.commands.filter { trigger != null && trigger in it.publishedEvents() }.map { it.name }
                    val after = emitters.ifEmpty { listOfNotNull(trigger) }.joinToString("', '")
                    val source = trigger?.let { "'$it' does not carry it" } ?: "the timer carries no event"
                    val where = view?.let { "no aggregate of view '${it.name}' has it" } ?: "the flow has no view"
                    warn("Start field '$field' is lost after '$after': '${command.name}' needs it, but $source and $where.", command.sourceRef)
                }
            }
        }

        /** `at` names a date or time field of a view member. */
        private fun checkTimers() {
            flow.timers.forEach { timer ->
                val at = timer.at ?: return@forEach
                val segments = at.split('.')
                if (view?.member(segments.first()) == null) return@forEach
                val (model, entity) = zdl.entity(segments.first()) ?: return@forEach
                val field = resolve(model, entity, segments.drop(1))
                when {
                    field.missing != null -> warn("Timer of '${timer.command}' fires at '$at', which does not exist: ${field.missing}.", timer.sourceRef)
                    field.type !in DATE_TIME_TYPES -> warn("Timer of '${timer.command}' fires at '$at', which is ${field.type}, not a date or time.", timer.sourceRef)
                }
            }
        }

        /** an expected state is a state of the aggregate's `@lifecycle` that some command reaches, or `none`. */
        private fun checkEndStates() {
            val view = view ?: return
            flow.end.outcomes.forEach { outcome ->
                outcome.variants.forEach { variant ->
                    variant.expectedStates.forEach { (aggregate, states) ->
                        if (view.member(aggregate) == null) return@forEach
                        val (model, entity) = zdl.entity(aggregate) ?: return@forEach
                        val lifecycle = zdl.lifecycle(model, entity)
                        states.filter { it != ZflEndVariant.NONE }.forEach { state ->
                            when {
                                lifecycle == null -> warn("Outcome '${outcome.name}' expects '$aggregate' to be $state, but '$aggregate' has no @lifecycle.", variant.sourceRef)
                                state !in lifecycle.states -> warn(
                                    "Outcome '${outcome.name}' expects '$aggregate' to be $state, which is not a state of its lifecycle (${lifecycle.states.joinToString(", ")}).",
                                    variant.sourceRef,
                                )
                                state !in lifecycle.reached -> warn(
                                    "Outcome '${outcome.name}' expects '$aggregate' to be $state, but no command of its ZDL transitions to $state.",
                                    variant.sourceRef,
                                )
                            }
                        }
                    }
                }
            }
        }

        /**
         * spec:dsl-kotlin/zfl-language#zfl-x5, zfl-x6: a state condition names a state of the member's `@lifecycle`, on a member
         * of the bounded context of the block's service or one a `call … returns` before it made available; and a
         * `returns` is what the called ZDL method returns.
         */
        private fun checkConditions() {
            flow.commands.forEach { command ->
                command.occurrences.forEach { occurrence ->
                    val system = occurrence.system ?: command.system
                    val available = mutableSetOf<String>()
                    occurrence.steps.forEach { step ->
                        val condition: ZflCondition? = when (step) {
                            is ZflCallStep -> step.condition
                            is ZflNoopStep -> step.condition
                            is ZflSignalStep -> step.condition
                            else -> null
                        }
                        condition?.states?.forEach { checkState(command.name, it.member, it.states, system, available, it.sourceRef) }
                        if (step is ZflCallStep && step.returns != null) {
                            checkReturns(step)
                            checkFailures(command.name, step)
                            available += step.returns
                        }
                    }
                }
            }
        }

        private fun checkState(
            commandName: String,
            member: String,
            states: List<String>,
            system: String?,
            available: Set<String>,
            ref: SourceRef?,
        ) {
            if (view?.member(member) == null) return
            val (model, entity) = zdl.entity(member) ?: return
            if (member !in available && system != null && zdl.has(system) && !zdl.entityIn(system, member)) {
                warn(
                    "'$commandName' conditions on '$member', which is not in the bounded context of '$system': add 'call … returns $member' before it.",
                    ref,
                )
            }
            val lifecycle = zdl.lifecycle(model, entity)
            if (lifecycle == null) {
                warn("'$commandName' conditions on '$member' being ${states.joinToString(", ")}, but '$member' has no @lifecycle.", ref)
                return
            }
            states.filter { it != ZflEndVariant.NONE && it !in lifecycle.states }.forEach { state ->
                warn("'$commandName' conditions on '$member' being $state, which is not a state of its lifecycle (${lifecycle.states.joinToString(", ")}).", ref)
            }
        }

        /** spec:dsl-kotlin/zfl-language#zfl-x8: `call System.Service.command` names a method of the ZDL of the system. */
        private fun checkQualifiedCalls() {
            flow.commands.forEach { command ->
                command.calls().forEach { call ->
                    val target = call.target ?: return@forEach
                    if (!zdl.has(target.system) || zdl.method(target) != null) return@forEach
                    warn("'${command.name}' calls '${call.action}', but the ZDL of '${target.system}' has no service '${target.service}' with a method '${target.command}'.", command.sourceRef)
                }
            }
        }

        /**
         * spec:dsl-kotlin/zfl-language#zfl-r3: an `on` of a call, or a `response` of the command called, that its ZDL method cannot answer
         * (spec:dsl-kotlin/zfl-language#zfl-x8). An `on` that is no response of a command of the flow is an error of the flow already, and
         * what a command emits is an event of the flow, not checked here.
         */
        private fun checkAnswers() {
            val called = mutableSetOf<String>()
            flow.commands.forEach { command ->
                command.calls().filter { !it.async }.forEach call@{ call ->
                    val known = answersOf(call) ?: return@call
                    val callee = if (call.target == null) flow.commands.firstOrNull { it.name == call.action } else null
                    fun cannot(name: String) = known.kindOf(name) == ZdlAnswerKind.UNKNOWN && callee?.emits?.any { it.eventName == name } != true
                    val names = known.names.joinToString(", ").ifEmpty { "nothing" }
                    call.handlers.filter { cannot(it.endOutcome) && (callee == null || it.endOutcome in callee.responses) }.distinctBy { it.endOutcome to it.line }.forEach {
                        warn("'${command.name}' handles '${it.endOutcome}', which '${call.action}' cannot answer: its ZDL method answers $names.", at(command, it.line))
                    }
                    if (callee == null || !called.add(callee.name)) return@call
                    answered(callee).filter { (name, _) -> cannot(name) }.distinct().forEach { (name, line) ->
                        warn("'${callee.name}' responds '$name', which its ZDL method cannot answer: it answers $names.", at(callee, line))
                    }
                }
            }
        }

        /** spec:dsl-kotlin/zfl-language#zfl-x8: what the method of a command that the flow declares and calls can answer and the command does not list. */
        private fun checkOmitted() {
            flow.commands.forEach { command ->
                val names = omitted(command).ifEmpty { return@forEach }
                warn("'${command.name}' can also answer ${names.joinToString(", ")}, which the flow does not list.", blockCalled(command)?.sourceRef ?: command.sourceRef)
            }
        }

        /**
         * The return type and the failures that the method of [command] has and none of its blocks lists, by name or by an event of theirs. The
         * return type only when the command lists something, no `call … returns` reads it (spec:dsl-kotlin/zfl-language#zfl-x6), and it is no
         * wrapper, as its parts may be what the command lists. A failure only when some call does not tell it already ([checkFailures]). None for a
         * command with no `call` that waits for it.
         */
        private fun omitted(command: ZflCommand): List<String> {
            val calls = flow.commands.flatMap { it.calls() }.filter { !it.async && it.target == null && it.action == command.name }
            val known = calls.firstOrNull()?.let(::answersOf) ?: return emptyList()
            val listed = listed(command)
            val failures = known.unansweredFailures(listed).flatten().filter { name -> name in known.failures && calls.any { !informs(it, name) } }
            val type = methodOf(calls.first())?.get("returnType") as? String
            val wrapper = known.wrapped.any { it in known.parts }
            val success = type.takeIf { !wrapper && known.failures.isNotEmpty() && listed.isNotEmpty() && calls.none { it.returns == type } && listed.none { known.kindOf(it) == ZdlAnswerKind.SUCCESS } }
            return listOfNotNull(success) + failures
        }

        /** Whether [checkFailures] says that [call] may fail with [failure]: it reads a member and does not handle it. */
        private fun informs(call: ZflCallStep, failure: String) =
            call.returns != null && call.handlers.none { it.endOutcome == failure } && flow.commands.any { command -> command.occurrences.any { call in it.steps } }

        /** Every name that a block of [command] emits or responds, also in an `on` of a call it makes. */
        private fun listed(command: ZflCommand): Set<String> {
            val steps = command.steps + command.occurrences.flatMap { it.steps }
            return (command.emits.map { it.eventName } + command.responses + steps.filterIsInstance<ZflSignalStep>().map { it.endOutcome } +
                command.calls().flatMap { call -> call.handlers.flatMap { it.signal?.events.orEmpty() } }).toSet()
        }

        /** The block of [command] that a call runs: its `do`, or else its first one. */
        private fun blockCalled(command: ZflCommand) = command.occurrences.firstOrNull { it.triggers.isEmpty() } ?: command.occurrences.firstOrNull()

        /** What the block of [command] that a call runs, its `do` or else its first one, responds without emitting it, with the line of each. */
        private fun answered(command: ZflCommand): List<Pair<String, Int?>> {
            fun of(call: ZflCallStep): List<Pair<String, Int?>> = call.handlers.flatMap { handler ->
                handler.signal?.takeIf { it.response && !it.emits }?.events.orEmpty().map { it to handler.line } + handler.chainedCall?.let(::of).orEmpty()
            }
            val steps = blockCalled(command)?.steps?.ifEmpty { null } ?: command.steps
            return steps.flatMap { step ->
                when (step) {
                    is ZflSignalStep -> if (step.response && !step.emits) listOf(step.endOutcome to step.line) else emptyList()
                    is ZflCallStep -> of(step)
                    else -> emptyList()
                }
            }
        }

        private fun at(command: ZflCommand, line: Int?): SourceRef = if (line == null) command.sourceRef else SourceRef(command.sourceRef.file, line, 1)

        /** The system, service and name of the ZDL method that [call] runs: its qualified name, or those of the command of the flow. */
        private fun methodName(call: ZflCallStep): Triple<String?, String?, String>? =
            call.target?.let { Triple(it.system, it.service, it.command) } ?: flow.commands.firstOrNull { it.name == call.action }?.let { Triple(it.system, it.service, it.name) }

        private fun methodOf(call: ZflCallStep): Map<*, *>? = methodName(call)?.let { (system, service, name) -> zdl.method(system, service, name) }

        private fun answersOf(call: ZflCallStep): ZdlCommandAnswers? = methodName(call)?.let { (system, service, name) -> ZdlCommandAnswers.of(zdl.zdls, system, service, name) }

        private fun checkReturns(call: ZflCallStep) {
            val returns = call.returns ?: return
            if (call.async) return
            val method = methodOf(call) ?: return
            val type = method["returnType"] as? String
            when {
                type == null -> warn("Call '${call.action}' returns '$returns', but its ZDL method returns nothing.", call.returnsRef)
                type != returns -> warn("Call '${call.action}' returns '$returns', but its ZDL method returns '$type'.", call.returnsRef)
                method["returnTypeIsArray"] == true -> warn("Call '${call.action}' returns '$returns', but its ZDL method returns a list of them.", call.returnsRef)
            }
        }

        /** spec:dsl-kotlin/zfl-language#zfl-x6: a failure that the ZDL method of a `call … returns` declares and no `on` of it handles. */
        private fun checkFailures(commandName: String, call: ZflCallStep) {
            if (call.async) return
            val missing = (answersOf(call) ?: return).failures - call.handlers.map { it.endOutcome }.toSet()
            if (missing.isEmpty()) return
            result += ZflSemanticDiagnostic("'$commandName' calls '${call.action}', which may fail: ${missing.joinToString(", ")}, and no 'on' of the call handles it.", Severity.INFO, call.returnsRef)
        }

        private fun warn(message: String, sourceRef: SourceRef?) {
            result += ZflSemanticDiagnostic(message, Severity.WARNING, sourceRef)
        }
    }

    /** The type found at the end of a field path, or why the path does not exist. */
    private data class ResolvedField(val type: String? = null, val unique: Boolean = false, val missing: String? = null)

    private class Lifecycle(val states: Set<String>, val reached: Set<String>)

    /** Lookups over the ZDLs of every system, by aggregate, event and command name. */
    private class ZdlIndex(val zdls: Map<String, ZdlModel>) {

        fun entity(name: String): Pair<ZdlModel, Map<String, Any?>>? =
            zdls.values.firstNotNullOfOrNull { model -> model.getEntities().map(name)?.let { model to it } }

        /** The fields of the event [name], null when no ZDL declares it. */
        fun eventFields(name: String): List<String>? =
            zdls.values.firstOrNull { it.getEvents().map(name) != null }?.let { fields(it, name) }

        fun has(system: String): Boolean = system in zdls

        fun entityIn(system: String, name: String): Boolean = zdls[system]?.getEntities()?.map(name) != null

        /** The method [command] of [service] in the ZDL of [system]; of any service, or of any system, when the flow does not say which. */
        fun method(system: String?, service: String?, command: String): Map<*, *>? = ZdlCommandAnswers.methodOf(zdls, system, service, command)?.first

        fun method(target: ZflCallTarget): Map<*, *>? = method(target.system, target.service, target.command)

        fun inputFields(system: String?, command: String): List<String>? {
            val models = listOfNotNull(system?.let(zdls::get)) + zdls.values
            models.forEach { model ->
                val method = ZdlLookup(model).methods(null, command).firstOrNull() ?: return@forEach
                val parameter = method.definition["parameter"] as? String ?: return emptyList()
                return fields(model, parameter)
            }
            return null
        }

        fun lifecycle(model: ZdlModel, entity: Map<String, Any?>): Lifecycle? {
            val machine = ZdlStateMachines.of(model).firstOrNull { it.entity == entity["name"] } ?: return null
            return Lifecycle(machine.states.toSet(), (listOfNotNull(machine.initial) + machine.transitions.flatMap { it.to }).toSet())
        }
    }

    private companion object {
        val DATE_TIME_TYPES = setOf("Instant", "LocalDate", "LocalDateTime", "ZonedDateTime", "OffsetDateTime", "Date")

        @Suppress("UNCHECKED_CAST")
        fun MutableMap<String, Any?>.map(name: String): Map<String, Any?>? = this[name] as? Map<String, Any?>

        /** With the ones of `@copy`, as every reader of a ZDL has them. */
        fun fields(model: ZdlModel, type: String): List<String> = ZdlLookup(model).fieldsOf(type).map { it.name }

        /**
         * Follows [path] from [entity] through its fields and nested types. `id` is the implicit identifier of an
         * entity or aggregate, not of an input, output or event: present, unique, and of a type that the ZDL leaves to the generator.
         */
        fun resolve(model: ZdlModel, entity: Map<String, Any?>, path: List<String>): ResolvedField {
            val lookup = ZdlLookup(model)
            var current: Map<String, Any?> = entity
            var isEntity = true
            path.forEachIndexed { index, segment ->
                val field = lookup.fieldsOf(current["name"].toString()).firstOrNull { it.name == segment }?.definition
                if (field == null) {
                    if (segment == "id" && index == path.lastIndex && isEntity) return ResolvedField(type = IMPLICIT_ID, unique = true)
                    return ResolvedField(missing = "'${current["name"]}' has no field '$segment'")
                }
                val type = field["type"] as? String
                if (index == path.lastIndex) {
                    val unique = (field["validations"] as? Map<*, *>)?.containsKey("unique") == true
                    return ResolvedField(type = type + if (field["isArray"] == true) "[]" else "", unique = unique)
                }
                val entityType = type?.let { model.getEntities().map(it) }
                isEntity = entityType != null
                current = type?.let { entityType ?: model.getInputs().map(it) ?: model.getOutputs().map(it) ?: model.getEvents().map(it) }
                    ?: return ResolvedField(missing = "'$segment' of '${current["name"]}' is $type, which has no fields")
            }
            return ResolvedField(missing = "the path is empty")
        }

        const val IMPLICIT_ID = "the implicit id"

        fun sameType(a: String?, b: String?) = a == IMPLICIT_ID || b == IMPLICIT_ID || a == b

        fun lowerFirst(name: String) = name.replaceFirstChar { it.lowercase() }

        fun ZflCommand.publishedEvents(): Set<String> =
            (emits.map { it.eventName } + steps.filterIsInstance<ZflCallStep>().flatMap { it.emittedEvents() }).toSet()

        fun ZflCallStep.emittedEvents(): List<String> =
            handlers.flatMap { handler -> handler.signal?.takeIf { it.emits }?.events.orEmpty() + handler.chainedCall?.emittedEvents().orEmpty() }
    }
}
