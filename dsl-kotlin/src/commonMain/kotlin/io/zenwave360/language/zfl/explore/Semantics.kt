package io.zenwave360.language.zfl.explore

/** A value of a switch of [Semantics], written as the spec writes it (`atLeastOnce`). */
interface SemanticsValue {
    val label: String
}

enum class ChainedCall(override val label: String) : SemanticsValue { SAME_STEP_THEN_CONTINUE("sameStepThenContinue"), SAME_STEP_EXIT("sameStepExit") }
enum class ChainedUnhandled(override val label: String) : SemanticsValue { CONTINUE("continue"), PROPAGATE("propagate") }
enum class Delivery(override val label: String) : SemanticsValue { EXACTLY_ONCE("exactlyOnce"), AT_LEAST_ONCE("atLeastOnce") }
enum class AsyncCall(override val label: String) : SemanticsValue { OWN_STEP("ownStep") }
enum class AfterAsyncCall(override val label: String) : SemanticsValue { UNREACHABLE("unreachable"), SAME_STEP("sameStep") }
enum class EmitsWithoutOutcome(override val label: String) : SemanticsValue { ALTERNATIVES("alternatives"), TOGETHER("together") }
enum class TargetState(override val label: String) : SemanticsValue { ROW_THEN_NAME("rowThenName"), ROW_ONLY("rowOnly") }
enum class RowChaining(override val label: String) : SemanticsValue { STEPS("steps"), ALTERNATIVES("alternatives"), CHAINED("chained") }
enum class OutsideFrom(override val label: String) : SemanticsValue { SILENT("silent") }
enum class OutsideFromSyntax(override val label: String) : SemanticsValue { NONE("none"), TRANSITION_ROW_WITHOUT_TO("transitionRowWithoutTo"), OUTCOMES("outcomes") }
enum class CreateWhenExists(override val label: String) : SemanticsValue { SILENT("silent"), OVERWRITE("overwrite") }
enum class Timers(override val label: String) : SemanticsValue { ZFL_X2("zflX2") }
enum class AtTimerArming(override val label: String) : SemanticsValue { ON_CREATE("onCreate") }
enum class LegacyTime(override val label: String) : SemanticsValue { AFTER_PATTERN("afterPattern"), OFF("off") }
enum class JoinFires(override val label: String) : SemanticsValue { ONCE_PER_INSTANCE("oncePerInstance"), PER_PAIR("perPair") }
enum class HalfJoinAtRest(override val label: String) : SemanticsValue { STUCK_IF_NO_END("stuckIfNoEnd"), ALWAYS_WARN("alwaysWarn"), VALID("valid") }
enum class InitialMembers(override val label: String) : SemanticsValue { NONE_IF_CREATED_ELSE_INITIAL("noneIfCreatedElseInitial"), ALL_NONE("allNone"), EVERY_STATE("everyState") }
enum class ImplicitView(override val label: String) : SemanticsValue { SERVICE_AGGREGATES("serviceAggregates"), OFF("off") }
enum class ArrayMembers(override val label: String) : SemanticsValue { MULTISET("multiset") }
enum class CrossContextRead(override val label: String) : SemanticsValue { ATOMIC("atomic"), STALE("stale") }
enum class RuleChoice(override val label: String) : SemanticsValue { PER_TRACE("perTrace"), PER_STEP("perStep") }
enum class OutsideFlowCommands(override val label: String) : SemanticsValue { IGNORED("ignored") }

/**
 * Every point where the languages do not say what happens, as a named switch with a default
 * (spec:dsl-kotlin/flow-explorer#fx-r3). The defaults are the table of that rule; the ones that rest on an estimate are still
 * estimates, and changing one is changing it here. [differences] are the switches that are not at their default, which the
 * result prints; [unsupported] are the values of this version that the explorer cannot run, which make a start *incomplete*.
 */
data class Semantics(
    /** FX-S1: a command and every `call` inside it are one atomic step. Fixed. */
    val atomicCommand: Boolean = true,
    /** FX-S1: an `on` that answers with `response`, `emits` or `emits response` ends the command. Fixed. */
    val onExit: Boolean = true,
    val chainedCall: ChainedCall = ChainedCall.SAME_STEP_THEN_CONTINUE,
    val chainedUnhandled: ChainedUnhandled = ChainedUnhandled.CONTINUE,
    /** FX-S1: how many times a command may run in one chain of calls. */
    val callDepth: Int = 8,
    val delivery: Delivery = Delivery.EXACTLY_ONCE,
    val asyncCall: AsyncCall = AsyncCall.OWN_STEP,
    val afterAsyncCall: AfterAsyncCall = AfterAsyncCall.UNREACHABLE,
    val emitsWithoutOutcome: EmitsWithoutOutcome = EmitsWithoutOutcome.ALTERNATIVES,
    val targetState: TargetState = TargetState.ROW_THEN_NAME,
    /** FX-G9: the rows of a method are alternatives, one per call; `steps` and `chained` run one after another, to compare. */
    val rowChaining: RowChaining = RowChaining.ALTERNATIVES,
    val outsideFrom: OutsideFrom = OutsideFrom.SILENT,
    /** `outcomes`: a `@failure` with no `to` declares a rejection (spec:dsl-kotlin/command-outcomes#co-r10). */
    val outsideFromSyntax: OutsideFromSyntax = OutsideFromSyntax.OUTCOMES,
    val createWhenExists: CreateWhenExists = CreateWhenExists.SILENT,
    val timers: Timers = Timers.ZFL_X2,
    /** FX-S8: `true` lets an armed timer still fire after one of its `unless` events, a check to ask for (spec:dsl-kotlin/flow-explorer#fx-r16). */
    val unlessRace: Boolean = false,
    val atTimerArming: AtTimerArming = AtTimerArming.ON_CREATE,
    val legacyTime: LegacyTime = LegacyTime.AFTER_PATTERN,
    /** FX-S9: executions of a command inside one cycle of the policy graph; past it the delivery is dropped. */
    val retryBound: Int = 2,
    val joinOrdered: Boolean = false,
    val joinFires: JoinFires = JoinFires.ONCE_PER_INSTANCE,
    val joinEventAlsoSingle: Boolean = true,
    val halfJoinAtRest: HalfJoinAtRest = HalfJoinAtRest.STUCK_IF_NO_END,
    val initialMembers: InitialMembers = InitialMembers.NONE_IF_CREATED_ELSE_INITIAL,
    val implicitView: ImplicitView = ImplicitView.SERVICE_AGGREGATES,
    val arrayMembers: ArrayMembers = ArrayMembers.MULTISET,
    val outsideFlowCommands: OutsideFlowCommands = OutsideFlowCommands.IGNORED,
    val stateCap: Int = 100_000,
    /** FX-S17: whether a `call … returns` of another bounded context is read in the step of its command or in one of its own. */
    val crossContextRead: CrossContextRead = CrossContextRead.ATOMIC,
    /** FX-S16: whether an `on rules(x)` keeps its branch for the rest of the trace. */
    val ruleChoice: RuleChoice = RuleChoice.PER_TRACE,
) {
    /** Name and value of every switch, in the order of the spec's table. */
    fun values(): Map<String, String> = linkedMapOf(
        "atomicCommand" to atomicCommand.toString(),
        "onExit" to onExit.toString(),
        "chainedCall" to chainedCall.label,
        "chainedUnhandled" to chainedUnhandled.label,
        "callDepth" to callDepth.toString(),
        "delivery" to delivery.label,
        "asyncCall" to asyncCall.label,
        "afterAsyncCall" to afterAsyncCall.label,
        "emitsWithoutOutcome" to emitsWithoutOutcome.label,
        "targetState" to targetState.label,
        "rowChaining" to rowChaining.label,
        "outsideFrom" to outsideFrom.label,
        "outsideFromSyntax" to outsideFromSyntax.label,
        "createWhenExists" to createWhenExists.label,
        "timers" to timers.label,
        "unlessRace" to unlessRace.toString(),
        "atTimerArming" to atTimerArming.label,
        "legacyTime" to legacyTime.label,
        "retryBound" to retryBound.toString(),
        "joinOrdered" to joinOrdered.toString(),
        "joinFires" to joinFires.label,
        "joinEventAlsoSingle" to joinEventAlsoSingle.toString(),
        "halfJoinAtRest" to halfJoinAtRest.label,
        "initialMembers" to initialMembers.label,
        "implicitView" to implicitView.label,
        "arrayMembers" to arrayMembers.label,
        "outsideFlowCommands" to outsideFlowCommands.label,
        "stateCap" to stateCap.toString(),
        "crossContextRead" to crossContextRead.label,
        "ruleChoice" to ruleChoice.label,
    )

    /** The switches that differ from the defaults, which the result and the first line of a trace carry. */
    fun differences(): Map<String, String> {
        val defaults = DEFAULT.values()
        return values().filter { (name, value) -> defaults[name] != value }
    }

    /** The switches whose value this version does not run, as `name=value` (spec:dsl-kotlin/flow-explorer#fx-r10). */
    fun unsupported(): List<String> = buildList {
        if (chainedCall != ChainedCall.SAME_STEP_THEN_CONTINUE) add("chainedCall=${chainedCall.label}")
        if (chainedUnhandled != ChainedUnhandled.CONTINUE) add("chainedUnhandled=${chainedUnhandled.label}")
        if (emitsWithoutOutcome != EmitsWithoutOutcome.ALTERNATIVES) add("emitsWithoutOutcome=${emitsWithoutOutcome.label}")
        if (outsideFromSyntax != OutsideFromSyntax.OUTCOMES) add("outsideFromSyntax=${outsideFromSyntax.label}")
        if (initialMembers == InitialMembers.EVERY_STATE) add("initialMembers=${initialMembers.label}")
    }

    companion object {
        val DEFAULT = Semantics()

        /**
         * The defaults with [overrides] applied, by switch name and spec value (`delivery` to `atLeastOnce`), as the server's
         * requests carry them (spec:dsl-kotlin/flow-explorer#fx-r14).
         * @throws IllegalArgumentException for a switch or a value that does not exist, or one the spec fixes.
         */
        fun of(overrides: Map<String, String>): Semantics {
            var semantics = DEFAULT
            overrides.forEach { (name, value) ->
                semantics = when (name) {
                    "chainedCall" -> semantics.copy(chainedCall = enumOf(name, value))
                    "chainedUnhandled" -> semantics.copy(chainedUnhandled = enumOf(name, value))
                    "callDepth" -> semantics.copy(callDepth = number(name, value))
                    "delivery" -> semantics.copy(delivery = enumOf(name, value))
                    "afterAsyncCall" -> semantics.copy(afterAsyncCall = enumOf(name, value))
                    "emitsWithoutOutcome" -> semantics.copy(emitsWithoutOutcome = enumOf(name, value))
                    "targetState" -> semantics.copy(targetState = enumOf(name, value))
                    "rowChaining" -> semantics.copy(rowChaining = enumOf(name, value))
                    "outsideFromSyntax" -> semantics.copy(outsideFromSyntax = enumOf(name, value))
                    "createWhenExists" -> semantics.copy(createWhenExists = enumOf(name, value))
                    "unlessRace" -> semantics.copy(unlessRace = boolean(name, value))
                    "legacyTime" -> semantics.copy(legacyTime = enumOf(name, value))
                    "retryBound" -> semantics.copy(retryBound = number(name, value))
                    "joinOrdered" -> semantics.copy(joinOrdered = boolean(name, value))
                    "joinFires" -> semantics.copy(joinFires = enumOf(name, value))
                    "joinEventAlsoSingle" -> semantics.copy(joinEventAlsoSingle = boolean(name, value))
                    "halfJoinAtRest" -> semantics.copy(halfJoinAtRest = enumOf(name, value))
                    "initialMembers" -> semantics.copy(initialMembers = enumOf(name, value))
                    "implicitView" -> semantics.copy(implicitView = enumOf(name, value))
                    "stateCap" -> semantics.copy(stateCap = number(name, value))
                    "crossContextRead" -> semantics.copy(crossContextRead = enumOf(name, value))
                    "ruleChoice" -> semantics.copy(ruleChoice = enumOf(name, value))
                    else -> throw IllegalArgumentException("Unknown or fixed switch '$name'")
                }
            }
            return semantics
        }

        private fun boolean(name: String, value: String): Boolean =
            value.toBooleanStrictOrNull() ?: throw IllegalArgumentException("$name=$value")

        private fun number(name: String, value: String): Int =
            value.toIntOrNull()?.takeIf { it > 0 } ?: throw IllegalArgumentException("$name=$value is not a positive number")

        private inline fun <reified E> enumOf(name: String, value: String): E where E : Enum<E>, E : SemanticsValue =
            enumValues<E>().firstOrNull { it.label == value }
                ?: throw IllegalArgumentException("$name=$value is not one of ${enumValues<E>().joinToString { it.label }}")
    }
}
