package io.zenwave360.language.zfl.explore

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The JSON of an exploration: the result of spec:dsl-kotlin/flow-explorer#fx-r7 and the state graph of
 * spec:dsl-kotlin/flow-explorer#fx-r11. Keys come in a fixed order and lists in the order of the exploration, so the same input
 * gives the same text on the JVM and on JS.
 */
internal object ZflExplorationJson {

    fun result(exploration: ZflExploration, pretty: Boolean): String = encode(
        buildJsonObject {
            put("flow", exploration.flow)
            exploration.view?.let { put("view", it) }
            putJsonArray("members") { exploration.members.forEach { add(it) } }
            put("semantics", strings(exploration.semantics))
            put("result", exploration.result.label)
            if (exploration.notes.isNotEmpty()) putJsonArray("notes") { exploration.notes.forEach { add(it) } }
            putJsonArray("starts") { exploration.starts.forEach { add(start(it)) } }
            // findings about the flow as a whole (E6), which no trace shows
            if (exploration.findings.isNotEmpty()) putJsonArray("findings") { exploration.findings.forEach { add(finding(it)) } }
        },
        pretty,
    )

    fun graph(flow: String, start: ZflStartExploration, semantics: Map<String, String>, pretty: Boolean): String = encode(
        buildJsonObject {
            put("flow", flow)
            put("start", start.start)
            put("semantics", strings(semantics))
            put("complete", start.incomplete.isEmpty())
            put("cut", start.cut)
            put("checks", if (start.checksRun) "run" else "not run")
            putJsonArray("members") {
                start.memberInfo.forEach { member ->
                    add(buildJsonObject { put("name", member.name); put("many", member.many); putJsonArray("states") { member.states.forEach { add(it) } } })
                }
            }
            putJsonArray("nodes") { start.states.forEach { add(node(it)) } }
            putJsonArray("edges") { start.steps.forEach { add(edge(it)) } }
        },
        pretty,
    )

    private fun encode(element: JsonElement, pretty: Boolean) = (if (pretty) PRETTY else COMPACT).encodeToString(JsonElement.serializer(), element)

    private fun start(start: ZflStartExploration): JsonObject = buildJsonObject {
        put("start", start.start)
        start.line?.let { put("line", it) }
        put("result", start.result.label)
        put("checks", if (start.checksRun) "run" else "not run")
        if (start.incomplete.isNotEmpty()) putJsonArray("incomplete") {
            start.incomplete.forEach { reason ->
                add(buildJsonObject {
                    put("kind", reason.kind)
                    put("detail", reason.detail)
                    reason.line?.let { put("line", it) }
                })
            }
        }
        putJsonObject("summary") {
            put("states", start.states.size)
            put("transitions", start.steps.size)
            put("atRest", start.atRest.size)
            put("cut", start.cut)
            // good and bad states at rest are the checks' verdict: unknown until they run
            if (!start.checksRun) put("good", JsonNull) else put("good", start.atRest.count { it.verdict == "good" })
            if (!start.checksRun) put("bad", JsonNull) else put("bad", start.atRest.count { it.verdict == "bad" })
        }
        putJsonArray("findings") { start.findings.forEach { add(finding(it)) } }
        putJsonArray("atRest") {
            start.atRest.forEach { state ->
                add(buildJsonObject {
                    put("state", state.id)
                    put("members", strings(state.members))
                    putJsonArray("ends") { state.ends.forEach { add(it) } }
                    putJsonArray("trace") { start.traceTo(state.id).forEach { add(trace(it)) } }
                })
            }
        }
    }

    private fun finding(finding: ZflExplorationFinding): JsonObject = buildJsonObject {
        put("check", finding.check)
        put("message", finding.message)
        finding.story?.let { story -> putJsonObject("story") { put("what", story.what); put("how", story.how); put("expected", story.expected) } }
        finding.subject?.let { put("subject", it) }
        finding.system?.let { put("system", it) }
        finding.line?.let { putJsonObject("range") { put("line", it) } }
        if (finding.trace.isNotEmpty()) putJsonArray("trace") { finding.trace.forEach { add(trace(it)) } }
    }

    fun trace(trace: ZflTraceStep): JsonObject = buildJsonObject {
        val step = trace.step
        put("state", trace.state)
        put("kind", step.kind.label)
        if (step.kind == ZflStepKind.TIMER) (step.timer ?: step.command)?.let { put("timer", it) } else step.command?.let { put("command", it) }
        step.trigger?.let { put("trigger", it) }
        step.line?.let { put("line", it) }
        putJsonArray("emits") { step.emits.forEach { add(it) } }
        put("diff", strings(step.diff))
        if (step.assumed.isNotEmpty()) putJsonArray("assumed") { step.assumed.forEach { add(it) } }
        if (step.outcomes.isNotEmpty()) putJsonArray("outcomes") { step.outcomes.forEach { add(it) } }
        step.chosen?.let { putJsonObject("chosen") { put("command", it.command); put("option", it.option); put("outcome", it.outcome) } }
        step.noop?.let { put("noop", noop(it)) }
        if (step.reads.isNotEmpty()) put("reads", strings(step.reads))
        step.join?.let { put("join", it) }
        putJsonArray("flowNodes") { step.flowNodes.forEach { add(it) } }
        putJsonArray("flowEdges") { step.flowEdges.forEach { add(it) } }
    }

    private fun node(state: ZflExploredState): JsonObject = buildJsonObject {
        put("id", state.id)
        put("members", strings(state.members))
        putJsonArray("pending") { state.pending.forEach { add(buildJsonObject { put("event", it.event); put("command", it.command); it.line?.let { line -> put("line", line) } }) } }
        if (state.asyncCalls.isNotEmpty()) putJsonArray("asyncCalls") { state.asyncCalls.forEach { add(it) } }
        if (state.pendingAsyncCalls.isNotEmpty()) putJsonArray("pendingAsyncCalls") {
            state.pendingAsyncCalls.forEach { call ->
                add(buildJsonObject {
                    put("command", call.command)
                    call.caller?.let { put("caller", it) }
                    call.line?.let { put("line", it) }
                })
            }
        }
        if (state.halfJoins.isNotEmpty()) putJsonArray("halfJoins") {
            state.halfJoins.forEach { join ->
                add(buildJsonObject {
                    put("command", join.command)
                    join.line?.let { put("line", it) }
                    putJsonArray("seen") { join.seen.forEach { add(it) } }
                    putJsonArray("waits") { join.waits.forEach { add(it) } }
                })
            }
        }
        if (state.continuations.isNotEmpty()) putJsonArray("continuations") { state.continuations.forEach { add(it) } }
        putJsonArray("timers") { state.timers.forEach { add(it) } }
        // the rest of the state, so that no two nodes look the same (spec:dsl-kotlin/flow-explorer#fx-r17)
        if (state.spentTimers.isNotEmpty()) putJsonArray("spentTimers") { state.spentTimers.forEach { add(it) } }
        if (state.cancelledTimers.isNotEmpty()) putJsonArray("cancelledTimers") { state.cancelledTimers.forEach { add(it) } }
        if (state.retries.isNotEmpty()) putJsonObject("retries") { state.retries.forEach { (command, count) -> put(command, count) } }
        if (state.chosen.isNotEmpty()) putJsonArray("chosen") {
            state.chosen.forEach { chosen ->
                add(buildJsonObject {
                    put("command", chosen.command)
                    put("option", chosen.option)
                    put("outcome", chosen.outcome)
                    chosen.trigger?.let { put("trigger", it) }
                    chosen.line?.let { put("line", it) }
                    chosen.caller?.let { put("caller", it) }
                    put("at", chosen.at)
                    if (chosen.rows.isNotEmpty()) putJsonArray("rows") { chosen.rows.forEach { add(it) } }
                    if (chosen.silent.isNotEmpty()) putJsonArray("silent") { chosen.silent.forEach { add(it) } }
                    if (chosen.undo.isNotEmpty()) put("undo", strings(chosen.undo))
                    if (chosen.reads.isNotEmpty()) putJsonArray("reads") {
                        chosen.reads.forEach { read ->
                            add(buildJsonObject {
                                put("command", read.command)
                                put("member", read.member)
                                read.state?.let { put("state", it) }
                            })
                        }
                    }
                    if (chosen.held.isNotEmpty()) putJsonArray("held") { chosen.held.forEach { add(it) } }
                    if (chosen.changes.isNotEmpty()) putJsonArray("changes") { chosen.changes.forEach { add(it) } }
                })
            }
        }
        if (state.rules.isNotEmpty()) put("rules", strings(state.rules))
        if (state.joinCounts.isNotEmpty()) putJsonArray("joinCounts") {
            state.joinCounts.forEach { join ->
                add(buildJsonObject {
                    put("command", join.command)
                    join.line?.let { put("line", it) }
                    putJsonArray("counts") { join.counts.forEach { add(it) } }
                    put("fired", join.fired)
                })
            }
        }
        putJsonArray("ends") { state.ends.forEach { add(it) } }
        put("atRest", state.atRest)
        put("expanded", state.expanded)
        // the verdict of the checks: unknown (null) until they have run
        if (state.atRest) put("verdict", state.verdict?.let { JsonPrimitive(it) } ?: JsonNull)
    }

    private fun edge(step: ZflExploredStep): JsonObject = buildJsonObject {
        put("from", step.from)
        put("to", step.to)
        put("kind", step.kind.label)
        if (step.kind == ZflStepKind.TIMER) (step.timer ?: step.command)?.let { put("timer", it) } else step.command?.let { put("command", it) }
        step.trigger?.let { put("trigger", it) }
        step.line?.let { put("line", it) }
        putJsonArray("emits") { step.emits.forEach { add(it) } }
        if (step.assumed.isNotEmpty()) putJsonArray("assumed") { step.assumed.forEach { add(it) } }
        if (step.outcomes.isNotEmpty()) putJsonArray("outcomes") { step.outcomes.forEach { add(it) } }
        step.chosen?.let { putJsonObject("chosen") { put("command", it.command); put("option", it.option); put("outcome", it.outcome) } }
        step.noop?.let { put("noop", noop(it)) }
        if (step.reads.isNotEmpty()) put("reads", strings(step.reads))
        step.join?.let { put("join", it) }
        // what a trace step carries (spec:dsl-kotlin/flow-explorer#fx-r17)
        put("diff", strings(step.diff))
        putJsonArray("flowNodes") { step.flowNodes.forEach { add(it) } }
        putJsonArray("flowEdges") { step.flowEdges.forEach { add(it) } }
    }

    private fun noop(noop: ZflStepNoop): JsonObject = buildJsonObject {
        noop.reason?.let { put("reason", it) }
        noop.condition?.let { put("condition", it) }
        noop.line?.let { put("line", it) }
    }

    private fun strings(map: Map<String, String>): JsonObject = JsonObject(map.mapValues { JsonPrimitive(it.value) })

    private val COMPACT = Json
    private val PRETTY = Json { prettyPrint = true }
}
