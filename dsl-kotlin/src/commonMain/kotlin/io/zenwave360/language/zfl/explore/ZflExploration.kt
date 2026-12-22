package io.zenwave360.language.zfl.explore

import kotlinx.serialization.json.JsonObject

/**
 * What the explorer found for a flow: one entry per `start`, the explored state graph of each, and the semantics it ran with
 * (spec:dsl-kotlin/flow-explorer#fx-r1, spec:dsl-kotlin/flow-explorer#fx-r7). [toJson] is the result of FX-R7, and
 * [ZflStartExploration.graphJson] the state graph of FX-R11.
 */
data class ZflExploration(
    val flow: String,
    /** The `view` of the flow, or null when it has none and its members were inferred (spec:dsl-kotlin/flow-explorer#fx-s12). */
    val view: String?,
    /** The members the explorer tracked: the aggregates of the view with a lifecycle, in the order of the view. */
    val members: List<String>,
    /** The switches that differ from the defaults. */
    val semantics: Map<String, String>,
    val starts: List<ZflStartExploration>,
    /** What the explorer says about its own run: members inferred, view members it does not track. */
    val notes: List<String> = emptyList(),
    /** Findings about the flow as a whole, not about one trace: E6 looks at what no start reached. */
    val findings: List<ZflExplorationFinding> = emptyList(),
) {
    /** The answer for the flow: incomplete if any start is, else violations if anything was found, else ok (or explored without checks). */
    val result: ZflExplorationResult get() = when {
        starts.any { it.result == ZflExplorationResult.INCOMPLETE } -> ZflExplorationResult.INCOMPLETE
        starts.any { it.result == ZflExplorationResult.VIOLATIONS } || findings.isNotEmpty() -> ZflExplorationResult.VIOLATIONS
        starts.all { it.result == ZflExplorationResult.OK } -> ZflExplorationResult.OK
        else -> ZflExplorationResult.EXPLORED
    }

    fun toJson(pretty: Boolean = false): String = ZflExplorationJson.result(this, pretty)
}

/** The answers of spec:dsl-kotlin/flow-explorer#fx-r1. */
enum class ZflExplorationResult(val label: String) {
    /** The whole graph was explored and no check was run: the checks of FX/3 are not here yet, so nothing is claimed. */
    EXPLORED("explored"),
    /** The whole graph was explored and no check failed. */
    OK("ok"),
    VIOLATIONS("violations"),
    /** The state cap was hit, or the flow uses something this version does not explore. Never reported as `ok`. */
    INCOMPLETE("incomplete"),
}

/** Why a start is incomplete (spec:dsl-kotlin/flow-explorer#fx-r10): the construct, and its line when it has one. */
data class ZflIncompleteReason(val kind: String, val detail: String, val line: Int? = null)

enum class ZflStepKind(val label: String) {
    /** The `start` event arrives: the first state. */
    START("start"),
    /** One pending event is delivered to one consumer. */
    DELIVERY("delivery"),
    /** One armed timer fires. */
    TIMER("timer"),
    /**
     * The next `@transition` row of a command whose earlier row left the member in a state another row leaves
     * (spec:dsl-kotlin/flow-explorer#fx-g9), or the rest of a command after a stale read (spec:dsl-kotlin/flow-explorer#fx-s17).
     */
    CONTINUATION("continuation"),
    /** One pending `async call` runs its command (spec:dsl-kotlin/flow-explorer#fx-b1). */
    ASYNC_CALL("asyncCall"),
}

/** An `and` join at [line] that has seen some of its groups and [waits] for the others (spec:dsl-kotlin/flow-explorer#fx-a5). */
data class ZflHalfJoin(val command: String, val line: Int?, val seen: List<String>, val waits: List<String>)

/** An event waiting for a consumer: the `when` of [command], at [line], that names it. */
data class ZflPendingDelivery(val event: String, val command: String, val line: Int? = null)

/**
 * A state of the exploration (spec:dsl-kotlin/flow-explorer#fx-r4). [id] is `s<n>`, n being the order of discovery in the
 * breadth-first search, which is stable for a given input.
 */
data class ZflExploredState(
    val id: String,
    /** The state of each member: its lifecycle state, `none`, or `[A, B]` for a `[]` member (`none` with no instance). */
    val members: Map<String, String>,
    val pending: List<ZflPendingDelivery>,
    /** The timers armed, as `command after Event` or `command at Aggregate.field`. */
    val timers: List<String>,
    /** The events of `end` reached so far. */
    val ends: List<String>,
    /** No action is enabled: no delivery or async call pending, no row to continue and no timer armed. */
    val atRest: Boolean,
    /** False for a state whose successors were not all generated before the state cap. */
    val expanded: Boolean,
    /** The raw states of each member: one for a single member, one per instance for a `[]` member. */
    val memberStates: Map<String, List<String>> = emptyMap(),
    /** For a state at rest once checks ran: `good` or `bad`; null otherwise, which is unknown. */
    val verdict: String? = null,
    /** Rows of a command still to run in a later step, as `command on Member (state)`: pending work, so the state is not at rest (spec:dsl-kotlin/flow-explorer#fx-g9). */
    val continuations: List<String> = emptyList(),
    /** The timers an `unless` event cancelled that may still fire (spec:dsl-kotlin/flow-explorer#fx-r16): they are not armed, so the state may be at rest. */
    val cancelledTimers: List<String> = emptyList(),
    /** The commands of the `async call`s sent and not run yet: pending work. */
    val asyncCalls: List<String> = emptyList(),
    /** The same `async call`s with who sent them and where, so that states differing only by caller look different (spec:dsl-kotlin/flow-explorer#fx-r17). */
    val pendingAsyncCalls: List<ZflPendingAsyncCall> = emptyList(),
    val halfJoins: List<ZflHalfJoin> = emptyList(),
    /** The timers spent: fired, or disarmed by an `unless` event (spec:dsl-kotlin/flow-explorer#fx-r17). */
    val spentTimers: List<String> = emptyList(),
    /** The retry counters: runs so far of each command that is in a cycle, by command. */
    val retries: Map<String, Int> = emptyMap(),
    /** For each continuation, in the order of [continuations], the outcome of its command already chosen. */
    val chosen: List<ZflChosenOutcome> = emptyList(),
    /** The branch each `on rules(x)` keeps for the rest of the trace, as `holds` or `does not hold`. */
    val rules: Map<String, String> = emptyMap(),
    /** Per `and` join that has seen an event, how many events each of its groups has, or that it fired for good. */
    val joinCounts: List<ZflJoinCount> = emptyList(),
)

/** An `async call` sent and not run yet: the [command] it runs, the [caller] that sent it and its [line]. */
data class ZflPendingAsyncCall(val command: String, val caller: String?, val line: Int?)

/** A member of the view: its [name], whether it is a `[]` member, and the lifecycle [states] in the declared order of its enum (without `none`). */
data class ZflMemberInfo(val name: String, val many: Boolean, val states: List<String>)

/**
 * The outcome of [command] a continuation goes on with: its [option] among the outcomes of the command, and what it is, as text; and what
 * else tells the continuation apart (spec:dsl-kotlin/flow-explorer#fx-r17): the event that started it ([trigger]), the [line] of its `when`,
 * timer or `async call`, the [caller] that sent that call, the operation of the outcome it stopped [at], the [rows] of the
 * method taken already, by position, the commands that did nothing ([silent]), and the members that a `noop` would set back ([undo]), as
 * they would be if nothing changes them before.
 */
data class ZflChosenOutcome(
    val command: String, val option: Int, val outcome: String, val trigger: String? = null, val line: Int? = null, val caller: String? = null, val at: Int = 0,
    val rows: List<Int> = emptyList(), val silent: List<String> = emptyList(), val undo: Map<String, String> = emptyMap(),
    /** What the runs of the command read in an earlier step, which their conditions still see (`crossContextRead=stale`). */
    val reads: List<ZflStaleRead> = emptyList(),
    /** The commands it called that finished and whose events wait, as a `noop` may still undo what they did. */
    val held: List<String> = emptyList(),
    /** What those commands changed so far that a `noop` may still undo, in order, as `command: Member from→to`, with `#n` for the nth of several instances. */
    val changes: List<String> = emptyList(),
)

/** The [state] that [command] read of [member] in a step of its own; null when the call failed. */
data class ZflStaleRead(val command: String, val member: String, val state: String?)

/** The state of an `and` join at [line]: [counts] per group, or [fired] for good. */
data class ZflJoinCount(val command: String, val line: Int?, val counts: List<Int>, val fired: Boolean)

/** A step between two states (spec:dsl-kotlin/flow-explorer#fx-r5). */
data class ZflExploredStep(
    val from: String,
    val to: String,
    val kind: ZflStepKind,
    /** The command the delivery or the timer runs. */
    val command: String?,
    /** The event the delivery consumes, or the one a timer is armed by. */
    val trigger: String?,
    /** The source line of the policy, the timer or the start. */
    val line: Int?,
    val emits: List<String>,
    /** What the step took for granted: a state matched by name, a command outside its `from`, a bound. */
    val assumed: List<String>,
    /** The members that changed, as `from→to`. */
    val diff: Map<String, String>,
    /** Ids of the EventFlow graph nodes the step crosses, as [io.zenwave360.language.eventflow.view.FlowGraph] has them. */
    val flowNodes: List<String>,
    /** Ids of the EventFlow graph edges the step crosses. */
    val flowEdges: List<String>,
    /** The timer a [ZflStepKind.TIMER] step fires: the command of a `timer` block, or the `start` that is read as a timer. */
    val timer: String? = null,
    /** What the step itself found: E5, E7 and E8 are evaluated on the step where they happen (spec:dsl-kotlin/flow-explorer#fx-r6). */
    val found: List<ZflStepFinding> = emptyList(),
    /** The declared outcomes the step took, as `voidPayment failure (VoidFailed)` (spec:dsl-kotlin/command-outcomes#co-r9). */
    val outcomes: List<String> = emptyList(),
    /** The `noop` exit the step took: it changes no member and emits nothing (spec:dsl-kotlin/flow-explorer#fx-r15). */
    val noop: ZflStepNoop? = null,
    /**
     * The members a `call … returns` read with `crossContextRead=stale`, as they were then: on the step that reads and on the one
     * that decides on them (spec:dsl-kotlin/flow-explorer#fx-s17).
     */
    val reads: Map<String, String> = emptyMap(),
    /** For an event that an `and` join took without running its command: what the join still waits for, or that it had fired already. */
    val join: String? = null,
    /** The outcome the step took, when the same event, timer or continuation has steps with other outcomes from that state (spec:dsl-kotlin/flow-explorer#fx-r17). */
    val chosen: ZflStepChoice? = null,
)

/** The outcome of [command] a step took: its [option] and what it is, in the words of [ZflChosenOutcome]. */
data class ZflStepChoice(val command: String, val option: Int, val outcome: String)

/** A `noop` exit: its [reason] and the [condition] that held, as written, when it has them, and its line. */
data class ZflStepNoop(val reason: String?, val condition: String?, val line: Int?)

/** A finding of one step: the check, its message, the line it is anchored on and the member or event it is about. */
data class ZflStepFinding(val check: String, val message: String, val line: Int?, val subject: String? = null, val story: ZflStoryParts? = null)

/** What a check knows of the story of a finding (spec:dsl-kotlin/flow-explorer#fx-r19): what happens and what was expected; how it gets there is the trace's. */
data class ZflStoryParts(val what: String, val expected: String)

/**
 * The story of a finding, the same for every client (spec:dsl-kotlin/flow-explorer#fx-r19): [what] happens in plain words, [how]
 * it gets there (the commands and timers of the trace in one line, without the start step), and what was [expected].
 */
data class ZflStory(val what: String, val how: String, val expected: String)

/** One step of a trace, with the state it reaches (spec:dsl-kotlin/flow-explorer#fx-r7). */
data class ZflTraceStep(val state: String, val step: ZflExploredStep) {
    /** The step as the traces of [ZflExploration.toJson] carry it, to put in another document. */
    fun toJsonObject(): JsonObject = ZflExplorationJson.trace(this)
}

/** What a check reports on a state: [state] is where the trace ends (spec:dsl-kotlin/flow-explorer#fx-r6). */
data class ZflCheckFinding(
    val check: String,
    val message: String,
    val line: Int?,
    val state: String,
    /** The member or event the finding is about: one finding is kept per check, line and subject. */
    val subject: String? = null,
    /** Whether the finding is about the state at rest [state]: only those make it a bad state at rest. */
    val atRest: Boolean = true,
    val story: ZflStoryParts? = null,
    /** The step a step finding is about: its trace shows the way to where the step starts, then the step itself. */
    val step: ZflExploredStep? = null,
)

data class ZflExplorationFinding(
    val check: String,
    val message: String,
    val line: Int?,
    val trace: List<ZflTraceStep>,
    val subject: String? = null,
    /** For a finding about a ZDL element (E6): the system whose ZDL `line` is a line of. */
    val system: String? = null,
    /** What happens, how and what was expected; null only for a finding of a custom check that gave none. */
    val story: ZflStory? = null,
)

/** A delivery the retry bound blocked because no outcome of its command leaves the cycle it is in: an endless loop of the policies. */
data class ZflBlockedDelivery(val state: String, val command: String, val ring: List<String>, val line: Int?)

/** A check over a finished exploration of one start: the extension point of FX/3. */
fun interface ZflExplorationCheck {
    fun check(start: ZflStartExploration): List<ZflCheckFinding>
}

data class ZflStartExploration(
    val start: String,
    val line: Int?,
    val result: ZflExplorationResult,
    val incomplete: List<ZflIncompleteReason>,
    val states: List<ZflExploredState>,
    val steps: List<ZflExploredStep>,
    /** The search stopped at `stateCap`: some states have no successors in the graph. */
    val cut: Boolean,
    val findings: List<ZflExplorationFinding>,
    /** Whether checks ran; without them `good` and `bad` states at rest are unknown. */
    val checksRun: Boolean,
    private val startStep: ZflExploredStep,
    private val reachedBy: Map<String, Int>,
    val blocked: List<ZflBlockedDelivery> = emptyList(),
    /** The members of the view, in the order of the nodes' `members`. */
    val memberInfo: List<ZflMemberInfo> = emptyList(),
) {
    val atRest: List<ZflExploredState> get() = states.filter { it.atRest }

    fun state(id: String): ZflExploredState? = states.firstOrNull { it.id == id }

    /** The shortest trace to [id]: the start, then a step per transition, each with the state it reaches. */
    fun traceTo(id: String): List<ZflTraceStep> {
        val reversed = mutableListOf<ZflTraceStep>()
        var current = id
        while (true) {
            val index = reachedBy[current] ?: break
            val step = steps[index]
            reversed += ZflTraceStep(current, step)
            current = step.from
        }
        reversed += ZflTraceStep(current, startStep)
        return reversed.reversed()
    }

    /** The state graph of this start as JSON (spec:dsl-kotlin/flow-explorer#fx-r11). */
    fun graphJson(flow: String, semantics: Map<String, String> = emptyMap(), pretty: Boolean = false): String =
        ZflExplorationJson.graph(flow, this, semantics, pretty)
}
