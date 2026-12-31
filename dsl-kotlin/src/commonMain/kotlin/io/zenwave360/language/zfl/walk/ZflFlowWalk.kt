package io.zenwave360.language.zfl.walk

import io.zenwave360.language.source.SourceRef
import io.zenwave360.language.zfl.semantic.Severity
import io.zenwave360.language.zfl.semantic.ZflSemanticDiagnostic
import kotlinx.serialization.Serializable

/**
 * The walks of one flow over the lifecycles of its view (spec:dsl-kotlin/state-machines#fv-r4,
 * spec:dsl-kotlin/state-machines#fv-r5): one entry per variant, in the order of the variant tree, and per `end` line what
 * the variants that end there reach. A state is a value of the member's lifecycle enum, or `none` when no instance exists.
 */
@Serializable
data class ZflFlowWalk(
    val flow: String,
    val view: String,
    /** The bound on walks per variant this was computed with, for each number of turns of its cycles. */
    val maxWalksPerVariant: Int,
    val variants: List<ZflVariantWalk>,
    val endLines: List<ZflEndLineWalk>,
) {
    val findings: List<ZflWalkFinding> get() = variants.flatMap { it.findings }
}

/**
 * Every walk of one variant: the variant itself, then each extra walk a timer firing earlier adds; and the same for each other number of
 * turns of its cycles (spec:flows/eventflow#ef-r27).
 */
@Serializable
data class ZflVariantWalk(
    /** The variant's id, as the variant tree names it (spec:flows/eventflow#ef-r25). */
    val variantId: String,
    /** The variant's title (spec:flows/eventflow#ef-r20). */
    val title: String,
    val outcome: String,
    val endEvent: String?,
    val walks: List<ZflWalk>,
    /** Per tracked view member, what all the walks of this variant do to it. */
    val members: List<ZflMemberWalk>,
    /** The findings of all the walks, without repeats. */
    val findings: List<ZflWalkFinding>,
    /** True when the walks stopped at [ZflFlowWalk.maxWalksPerVariant] and some interleavings were not walked. */
    val boundReached: Boolean,
) {
    val failing: Boolean get() = findings.any { it.severity == Severity.WARNING }
}

/** One walk: the steps in the order they run, and the state of each member at rest. */
@Serializable
data class ZflWalk(
    /** The timer that fires earlier than the variant says, in an extra walk; null for the variant's own walk. */
    val timer: ZflTimerFiring? = null,
    val steps: List<ZflWalkStep>,
    /** Per tracked member, its possible states at rest; `none` when no instance exists. */
    val atRest: Map<String, List<String>>,
    val findings: List<ZflWalkFinding>,
)

/** A timer firing before step [beforeStep] (an index of the variant's own steps), the command of that step being [before]. */
@Serializable
data class ZflTimerFiring(val command: String, val before: String, val beforeStep: Int)

/**
 * A command run in a walk. [member] is the view member it changes, if any, with its possible states before and after
 * (several when a transition has several `to` and the run's outcome does not tell which).
 */
@Serializable
data class ZflWalkStep(
    val command: String,
    /** The event that ran it; null for a call. */
    val trigger: String?,
    val member: String? = null,
    val before: List<String> = emptyList(),
    val after: List<String> = emptyList(),
    val transitions: List<ZflTakenTransition> = emptyList(),
    val kind: ZflWalkStepKind = ZflWalkStepKind.VARIANT,
)

@Serializable
enum class ZflWalkStepKind {
    /** A step of the variant. */
    VARIANT,
    /** A step of a timer firing earlier, or of what it triggers. */
    TIMER,
    /** A consumer the variant did not follow (an event triggers every policy that lists it), run before the instance is at rest. */
    PENDING,
}

@Serializable
data class ZflTakenTransition(val command: String, val from: String, val to: String, val assumption: ZflAssumption? = null)

/** Why the target of a transition is not certain (spec:dsl-kotlin/flow-explorer#fx-s5, `targetState=rowThenName`). */
@Serializable
enum class ZflAssumption {
    /** No row's `to` names what the run says: the state its events name was taken (`PaymentCaptureFailed` is `CAPTURE_FAILED`). */
    NAMED_BY_EVENT,
    /** The run names no state: every `to` stays possible. */
    OPEN,
}

/** What the walks of a variant do to one view member. */
@Serializable
data class ZflMemberWalk(
    val member: String,
    val many: Boolean,
    val visited: List<String>,
    val transitions: List<ZflTakenTransition>,
    val atRest: List<String>,
    /** The states the variant's `end` line expects, or null when it does not say. */
    val expected: List<String>?,
    /** Whether every walk ends in an expected state; null when nothing is expected. */
    val reachesExpected: Boolean?,
)

@Serializable
enum class ZflWalkCheck {
    /** A command runs on a member in a state none of its transitions leaves. */
    COMMAND_IN_WRONG_STATE,
    /** At rest, a member is not in a state the `end` line expects. */
    END_STATE_NOT_EXPECTED,
    /** The walks of a variant stopped at the bound. */
    BOUND_REACHED,
}

/** A finding of a walk. [message] is [detail] followed by the variant's title and, in an extra walk, the timer firing. */
@Serializable
data class ZflWalkFinding(
    val check: ZflWalkCheck,
    val severity: Severity,
    val detail: String,
    val variantId: String,
    val variantTitle: String,
    val timer: ZflTimerFiring? = null,
    val member: String? = null,
    val command: String? = null,
    /** The states that fail. */
    val states: List<String> = emptyList(),
    val sourceRef: SourceRef? = null,
) {
    val message: String get() = "$detail (in '$variantTitle'${timer?.let { ", ${it.command} firing before ${it.before}" }.orEmpty()})."
}

/**
 * The findings of [walks] as diagnostics. The same finding at the same place in several variants is one diagnostic: it
 * names one variant, one without a timer firing earlier when there is one, and how many other variants have it.
 */
fun zflWalkDiagnostics(walks: List<ZflFlowWalk>): List<ZflSemanticDiagnostic> =
    walks.flatMap { it.findings }.groupBy { Triple(it.check, it.sourceRef, it.detail) }.values.map { same ->
        val shown = same.firstOrNull { it.timer == null } ?: same.first()
        val others = same.map { it.variantId }.distinct().size - 1
        val message = if (others == 0) shown.message
        else shown.message.removeSuffix(").") + "; and in $others other variant${if (others > 1) "s" else ""})."
        ZflSemanticDiagnostic(message, shown.severity, shown.sourceRef)
    }

/** One line of `end` with expected states, and what the variants ending there reach at rest (spec:dsl-kotlin/state-machines#fv-r9). */
@Serializable
data class ZflEndLineWalk(
    val outcome: String,
    val events: List<String>,
    val sourceRef: SourceRef,
    val members: List<ZflEndMemberWalk>,
)

@Serializable
data class ZflEndMemberWalk(
    val member: String,
    val expected: List<String>,
    /** Every state some walk ends in. */
    val reached: List<String>,
    /** The ids of the variants with a walk that ends in a state not expected. */
    val failingVariants: List<String>,
)
