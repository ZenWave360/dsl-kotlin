package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zfl.semantic.ZflEndVariant
import io.zenwave360.language.zfl.semantic.ZflFlow

/** The checks of spec:dsl-kotlin/flow-explorer#fx-r6, by id. */
object ZflExplorationChecks {
    const val E1 = "E1"
    const val E2 = "E2"
    const val E3 = "E3"
    const val E4 = "E4"
    const val E5 = "E5"
    const val E6 = "E6"
    const val E7 = "E7"
    const val E8 = "E8"

    /** Every check, which is what an explorer runs unless it is given a subset. */
    val ALL: Set<String> = setOf(E1, E2, E3, E4, E5, E6, E7, E8)

    fun of(ids: Collection<String>): Set<String> = ids.map { id ->
        require(id in ALL) { "Unknown check '$id', the checks are ${ALL.joinToString()}" }
        id
    }.toSet()
}

/**
 * E1 to E5, E7 and E8 over the exploration of one start (spec:dsl-kotlin/flow-explorer#fx-r6): E1 to E4 on the states at rest,
 * E5, E7 and E8 on the steps where they happen, which the explorer recorded. E6 is not here: it looks at what no start reached
 * ([ZflCoverage]). Every finding is anchored on the line the table of FX-R6 says, with the shortest trace to its state.
 */
internal class ZflBuiltInChecks(private val flow: ZflFlow, private val enabled: Set<String>, private val halfJoinAtRest: HalfJoinAtRest = HalfJoinAtRest.STUCK_IF_NO_END) :
    ZflExplorationCheck {

    private class EndLine(val outcome: String, val variant: ZflEndVariant)

    private val endLines: Map<String, EndLine> = buildMap {
        flow.end.outcomes.forEach { outcome -> outcome.variants.forEach { variant -> variant.events.forEach { if (it !in this) put(it, EndLine(outcome.name, variant)) } } }
    }

    override fun check(start: ZflStartExploration): List<ZflCheckFinding> = buildList {
        if (ZflExplorationChecks.E1 in enabled) addAll(stuck(start) + halfJoins(start))
        if (ZflExplorationChecks.E2 in enabled) addAll(severalEnds(start))
        if (ZflExplorationChecks.E3 in enabled) addAll(wrongEndStates(start))
        if (ZflExplorationChecks.E4 in enabled) addAll(cycles(start))
        start.steps.forEach { step ->
            step.found.filter { it.check in enabled }.forEach { add(ZflCheckFinding(it.check, it.message, it.line, step.to, it.subject, atRest = false, story = it.story, step = step)) }
        }
        if (ZflExplorationChecks.E4 in enabled) start.blocked.forEach {
            add(
                ZflCheckFinding(
                    ZflExplorationChecks.E4, "a loop of the policies no outcome of ${it.command} leaves: ${it.ring.joinToString(" → ")}", it.line, it.state,
                    "ring:${it.ring.joinToString("|")}", atRest = false,
                    story = ZflStoryParts("${it.ring.joinToString(" → ")} loop, and no outcome of ${it.command} leaves the loop", "an outcome of ${it.command} that leaves the loop"),
                ),
            )
        }
    }

    /** E1: at rest, no `end` reached; anchored on the last step of the trace. */
    private fun stuck(start: ZflStartExploration) = start.atRest.filter { it.ends.isEmpty() && (halfJoinAtRest != HalfJoinAtRest.VALID || it.halfJoins.isEmpty()) }.map { state ->
        val last = start.traceTo(state.id).last().step
        ZflCheckFinding(
            ZflExplorationChecks.E1, "stuck: at rest no end was reached (${members(state)})", last.line, state.id,
            story = ZflStoryParts("the flow stops with no end reached, while ${members(state)}", "one of the ends: ${endNames()}"),
        )
    }

    /** With `halfJoinAtRest=alwaysWarn`, every half-done join at rest, whatever ends were reached (spec:dsl-kotlin/flow-explorer#fx-a5); anchored on its `when`. */
    private fun halfJoins(start: ZflStartExploration): List<ZflCheckFinding> =
        if (halfJoinAtRest != HalfJoinAtRest.ALWAYS_WARN) emptyList() else start.atRest.flatMap { state ->
            state.halfJoins.map { join ->
                ZflCheckFinding(
                    ZflExplorationChecks.E1, "half-done join at rest: ${join.command} has ${join.seen.joinToString(" and ")} and waits for ${join.waits.joinToString(" and ")}",
                    join.line, state.id, "join:${join.command}|${join.line}",
                    story = ZflStoryParts(
                        "the flow stops with ${join.command} half done: it has ${join.seen.joinToString(" and ")} and never gets ${join.waits.joinToString(" and ")}",
                        "${join.waits.joinToString(" and ")} to arrive, or the join not to be needed",
                    ),
                )
            }
        }

    /** E2: more than one `end` outcome reached; anchored on the `end` line of the second one, in the order of the trace. */
    private fun severalEnds(start: ZflStartExploration): List<ZflCheckFinding> = start.atRest.mapNotNull { state ->
        val outcomes = state.ends.mapNotNull { endLines[it]?.outcome }.distinct()
        if (outcomes.size < 2) return@mapNotNull null
        val order = start.traceTo(state.id).flatMap { it.step.emits }.filter { it in state.ends }.mapNotNull { endLines[it] }.distinctBy { it.outcome }
        val second = order[1]
        ZflCheckFinding(
            ZflExplorationChecks.E2, "more than one end reached: ${order.joinToString(" and ") { it.outcome }}", second.variant.sourceRef.line, state.id,
            story = ZflStoryParts("the flow reaches ${order.joinToString(" and ") { it.outcome }}, two ends", "one end only: the ends are exclusive"),
        )
    }

    /** E3: at rest, a member is not in a state a reached `end` expects (`none` included; every instance of a `[]` member). */
    private fun wrongEndStates(start: ZflStartExploration): List<ZflCheckFinding> = start.atRest.flatMap { state ->
        state.ends.mapNotNull { endLines[it] }.distinctBy { it.variant.sourceRef.line }.flatMap { end ->
            end.variant.expectedStates.mapNotNull { (member, expected) ->
                val actual = state.memberStates[member] ?: return@mapNotNull null
                val wrong = if (actual.isEmpty()) ZflEndVariant.NONE !in expected else actual.any { it !in expected }
                if (!wrong) return@mapNotNull null
                val shown = actual.sorted().joinToString(" and ").ifEmpty { ZflEndVariant.NONE }
                ZflCheckFinding(
                    ZflExplorationChecks.E3, "${end.outcome} reached with $member $shown; expected [${expected.joinToString(", ")}]",
                    end.variant.sourceRef.line, state.id, member,
                    story = ZflStoryParts(
                        "${end.outcome} is reached while $member is $shown",
                        "$member in ${expected.joinToString(", ", "[", "]")}, as the end of line ${end.variant.sourceRef.line} says",
                    ),
                )
            }
        }
    }

    /** E4: a cycle from which no state at rest can be reached; anchored on the first command of the cycle. */
    private fun cycles(start: ZflStartExploration): List<ZflCheckFinding> {
        // a cut graph does not say what its unexpanded states lead to
        if (start.cut || start.states.any { !it.expanded }) return emptyList()
        val index = start.states.withIndex().associate { it.value.id to it.index }
        val incoming = start.states.map { mutableListOf<Int>() }
        start.steps.forEach { step -> incoming[index.getValue(step.to)] += index.getValue(step.from) }
        val reachesRest = BooleanArray(start.states.size)
        val queue = ArrayDeque<Int>()
        start.states.forEachIndexed { i, state -> if (state.atRest) { reachesRest[i] = true; queue += i } }
        while (queue.isNotEmpty()) incoming[queue.removeFirst()].forEach { if (!reachesRest[it]) { reachesRest[it] = true; queue += it } }
        val trapped = start.states.indices.filter { !reachesRest[it] }
        if (trapped.isEmpty()) return emptyList()
        val trappedSet = trapped.toSet()
        val outgoing = trapped.associateWith { mutableListOf<Int>() }
        start.steps.forEach { step ->
            val from = index.getValue(step.from)
            val to = index.getValue(step.to)
            if (from in trappedSet && to in trappedSet) outgoing.getValue(from) += to
        }
        return components(trapped, outgoing).mapNotNull { component ->
            val members = component.toSet()
            val inside = start.steps.filter { index.getValue(it.from) in members && index.getValue(it.to) in members }
            if (inside.isEmpty()) return@mapNotNull null
            val commands = inside.mapNotNull { it.command ?: it.timer }.distinct()
            val anchor = inside.filter { it.line != null }.minByOrNull { it.line!! }
            ZflCheckFinding(
                ZflExplorationChecks.E4, "a cycle from which no state at rest is reachable: ${commands.joinToString(" → ")}",
                anchor?.line, start.states[component.min()].id,
                story = ZflStoryParts("${commands.joinToString(" → ")} go round and round, and no state at rest can be reached from them", "a way out of the loop, to a state at rest"),
            )
        }
    }

    /** The strongly connected components of the graph [outgoing], iteratively (Tarjan), in the order of the lowest state. */
    private fun components(nodes: List<Int>, outgoing: Map<Int, List<Int>>): List<List<Int>> {
        val order = HashMap<Int, Int>()
        val low = HashMap<Int, Int>()
        val onStack = HashSet<Int>()
        val stack = ArrayList<Int>()
        val found = mutableListOf<List<Int>>()
        var counter = 0
        nodes.forEach { root ->
            if (root in order) return@forEach
            val work = ArrayList<Pair<Int, Int>>()
            work += root to 0
            order[root] = counter; low[root] = counter; counter++
            stack += root; onStack += root
            while (work.isNotEmpty()) {
                val (node, next) = work.removeAt(work.size - 1)
                val edges = outgoing.getValue(node)
                if (next < edges.size) {
                    work += node to next + 1
                    val to = edges[next]
                    if (to !in order) {
                        order[to] = counter; low[to] = counter; counter++
                        stack += to; onStack += to
                        work += to to 0
                    } else if (to in onStack) low[node] = minOf(low.getValue(node), order.getValue(to))
                } else {
                    if (low.getValue(node) == order.getValue(node)) {
                        val component = mutableListOf<Int>()
                        while (true) {
                            val top = stack.removeAt(stack.size - 1)
                            onStack -= top
                            component += top
                            if (top == node) break
                        }
                        found += component.sorted()
                    }
                    work.lastOrNull()?.let { (parent, _) -> low[parent] = minOf(low.getValue(parent), low.getValue(node)) }
                }
            }
        }
        return found.sortedBy { it.first() }
    }

    private fun endNames() = flow.end.outcomes.joinToString(", ") { it.name }

    private fun members(state: ZflExploredState) = state.members.entries.joinToString(", ") { "${it.key} ${it.value}" }
}
