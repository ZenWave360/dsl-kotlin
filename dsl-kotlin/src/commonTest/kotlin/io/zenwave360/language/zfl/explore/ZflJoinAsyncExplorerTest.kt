package io.zenwave360.language.zfl.explore

import io.zenwave360.language.readTestFile
import io.zenwave360.language.zfl.explore.ExplorerFixtures.lineOf
import io.zenwave360.language.zfl.explore.ExplorerFixtures.parse
import io.zenwave360.language.zfl.lint.ZflLinter
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * spec:dsl-kotlin/flow-explorer#fx-s10 and spec:dsl-kotlin/flow-explorer#fx-s3: `and` joins and `async call`. The numbers of states
 * and steps and the findings of each exploration are worked out by hand, in the comment beside them.
 */
class ZflJoinAsyncExplorerTest {

    private val checks = setOf("E1", "E2", "E6")

    private fun flow(body: String, end: String) = """
        systems {
            Shop { service ShopService }
        }
        flow F {
            start Go { orderId String }
            $body
            end { $end }
        }
    """

    private fun explore(zfl: String, semantics: Semantics = Semantics()): ZflExploration =
        ZflFlowExplorer(semantics, enabled = checks).explore(parse(zfl), emptyMap()).also(::isComplete)

    private fun exploreFile(file: String, flow: String): ZflExploration =
        ZflFlowExplorer(enabled = checks).explore(ZflLinter().lint(readTestFile("flow/$file"), file).model.flows.single { it.name == flow }, emptyMap()).also(::isComplete)

    /** No start is incomplete, and none stops at a state with work pending. */
    private fun isComplete(exploration: ZflExploration) = exploration.starts.forEach { start ->
        assertEquals(emptyList(), start.incomplete)
        val left = start.steps.map { it.from }.toSet()
        assertEquals(emptyList(), start.states.filter { !it.atRest && it.id !in left }.map { it.id })
    }

    private fun assertSize(states: Int, steps: Int, start: ZflStartExploration) = assertEquals(states to steps, start.states.size to start.steps.size)

    private fun ZflExploration.start(name: String) = starts.single { it.start == name }
    private fun ZflStartExploration.found(check: String) = findings.filter { it.check == check }
    /** The findings of E6, which are of the flow and not of a start, by line. */
    private fun ZflExploration.neverReached() = findings.filter { it.check == "E6" }.map { it.line }

    // ---- joins

    private fun open(events: String) = """
        when Go do open {
            service Shop.ShopService
            $events
        }
    """

    private val close = """
        when A and B do close {
            service Shop.ShopService
            emits Closed
        }
    """

    private val both = flow(open("emits A, B") + close, "closed: Closed")

    @Test
    fun aJoinRunsItsCommandOnceBothEventsWereSeenInAnyOrder() {
        // Go; open; A or B; the other one, which closes: 1 + 1 + 2 + 1 states, 1 + 2 + 2 steps
        val exploration = explore(both)
        val start = exploration.starts.single()
        assertSize(5, 5, start)
        assertEquals(emptyList(), exploration.findings)
        assertEquals(emptyList(), start.findings)
        val taken = start.steps.single { it.trigger == "A" && it.join != null }
        assertEquals("waits for B", taken.join)
        assertEquals("close", taken.command)
        assertEquals(lineOf(both, "when A and B"), taken.line)
        assertEquals(emptyList(), taken.emits)
        assertFalse("command:close" in taken.flowNodes, "${taken.flowNodes}")
        assertEquals(listOf(ZflHalfJoin("close", taken.line, listOf("A"), listOf("B"))), start.state(taken.to)!!.halfJoins)
        assertEquals(listOf("A", "B"), start.steps.filter { "Closed" in it.emits }.mapNotNull { it.trigger }.sorted())
        assertTrue(start.steps.filter { "Closed" in it.emits }.all { it.join == null })
        assertEquals(emptyList(), start.atRest.single().halfJoins)
        val json = start.graphJson("F")
        assertTrue(""""join":"waits for B"""" in json, json)
        assertTrue(""""halfJoins":[{"command":"close","line":${taken.line},"seen":["A"],"waits":["B"]}]""" in json, json)
    }

    @Test
    fun anOrderedJoinDoesNotSeeTheSecondEventBeforeTheFirst() {
        // Go; open; A, then B closes; B in vain, then A is half a join for ever: 1 + 1 + 2 + 2 states, 1 + 2 + 2 steps
        val start = explore(both, Semantics(joinOrdered = true)).starts.single()
        assertSize(6, 5, start)
        val stuck = start.findings.single()
        assertEquals("E1", stuck.check)
        assertEquals(listOf("Go", "Go", "B", "A"), stuck.trace.map { it.step.trigger })
        assertEquals(1, start.atRest.count { it.verdict == "good" })
    }

    private val twice = flow(
        open("emits A, B, Again") + close + """
        when Again do again {
            service Shop.ShopService
            emits A, B
        }
        """,
        "closed: Closed",
    )

    @Test
    fun aJoinFiresOncePerInstanceAndAbsorbsLaterEvents() {
        // Go; before `again`, A and B taken or not (4); after it, 0 to 2 of each taken (9): 14 states
        // steps: open; 4 between the first four; 4 `again`; 6 + 6 between the nine
        val start = explore(twice).starts.single()
        assertSize(14, 21, start)
        // the first pair: 2 before `again`; after it, the first B with 1 or 2 A, or the first A with 1 or 2 B
        assertEquals(6, start.steps.count { "Closed" in it.emits })
        // the other steps of the nine: 12 - 4 that fire - 4 that take one more before the pair (0 to 1 and 1 to 2 of each)
        assertEquals(4, start.steps.count { it.join == "already fired" })
        assertEquals(emptyList(), start.findings)
    }

    @Test
    fun aJoinPerPairFiresAgainWithANewPair() {
        // the same states, and the second pair closes too: from 1 A and 2 B, or 2 A and 1 B
        val start = explore(twice, Semantics(joinFires = JoinFires.PER_PAIR)).starts.single()
        assertSize(14, 21, start)
        assertEquals(8, start.steps.count { "Closed" in it.emits })
        assertEquals(0, start.steps.count { it.join == "already fired" })
        assertEquals(emptyList(), start.findings)
    }

    private val noted = flow(
        open("emits A, B") + close + """
        when A do note {
            service Shop.ShopService
        }
        """,
        "closed: Closed",
    )

    @Test
    fun anEventOfAJoinAlsoRunsTheWhenThatNamesItAlone() {
        // Go; `note` pending or done with the 4 states of the join: 1 + 2 * 4 states, 1 + 4 + 2 * 4 steps
        val exploration = explore(noted)
        assertSize(9, 13, exploration.starts.single())
        assertEquals(emptyList(), exploration.findings + exploration.starts.single().findings)
    }

    @Test
    fun withoutJoinEventAlsoSingleTheWhenThatNamesItAloneNeverRuns() {
        // `note` gets nothing: the states of the join alone, and E6 on its `when`
        val exploration = explore(noted, Semantics(joinEventAlsoSingle = false))
        assertSize(5, 5, exploration.starts.single())
        assertEquals(listOf<Int?>(lineOf(noted, "when A do note")), exploration.neverReached())
    }

    private val half = """
        systems {
            Shop { service ShopService }
        }
        flow F {
            start Go { orderId String }
            start B { orderId String }
            when Go do open {
                service Shop.ShopService
                emits A, Done
                emits A
            }
            when A and B do close {
                service Shop.ShopService
                emits Closed
            }
            end {
                done: Done
                closed: Closed
            }
        }
    """

    /** The E1 lines of the two starts: Go has 5 states (Go; open with or without Done; each with A taken), B has 2 (B; B taken). */
    private fun halfJoins(value: HalfJoinAtRest): Pair<List<Int?>, List<Int?>> {
        val exploration = explore(half, Semantics(halfJoinAtRest = value))
        assertSize(5, 4, exploration.start("Go"))
        assertSize(2, 1, exploration.start("B"))
        // no start sees both events: the join and its end are never reached, whatever the switch says
        assertEquals(setOf<Int?>(lineOf(half, "when A and B"), lineOf(half, "closed: Closed")), exploration.neverReached().toSet())
        return exploration.start("Go").found("E1").map { it.line } to exploration.start("B").found("E1").map { it.line }
    }

    @Test
    fun aHalfDoneJoinAtRestIsStuckOnlyIfNoEndWasReached() {
        val join = lineOf(half, "when A and B")
        // Go without Done, and B: the last step of the trace is the one that gives the event to the join
        assertEquals(listOf<Int?>(join) to listOf<Int?>(join), halfJoins(HalfJoinAtRest.STUCK_IF_NO_END))
        val bad = explore(half).start("Go").atRest.single { it.verdict == "bad" }
        assertEquals(emptyList(), bad.ends)
    }

    @Test
    fun alwaysWarnAddsAWarningPerHalfDoneJoin() {
        val join = lineOf(half, "when A and B")
        // the stuck state, and the join; with Done reached the join is a finding too, so both states of Go are bad
        assertEquals(listOf<Int?>(join, join) to listOf<Int?>(join, join), halfJoins(HalfJoinAtRest.ALWAYS_WARN))
        val go = explore(half, Semantics(halfJoinAtRest = HalfJoinAtRest.ALWAYS_WARN)).start("Go")
        assertEquals(2, go.atRest.count { it.verdict == "bad" })
        assertTrue(go.found("E1").any { "close has A and waits for B" in it.message }, "${go.findings}")
    }

    @Test
    fun aValidHalfDoneJoinIsNoFinding() {
        assertEquals(emptyList<Int?>() to emptyList<Int?>(), halfJoins(HalfJoinAtRest.VALID))
    }

    // ---- async calls

    private val notify = """
        do notify {
            service Shop.ShopService
            emits Notified
        }
    """

    @Test
    fun anAsyncCallRunsItsCommandInAStepOfItsOwnInterleavedWithTheDeliveries() {
        val zfl = flow(
            open("emits A\nasync call notify") + notify + """
            when A do close {
                service Shop.ShopService
                emits Closed
            }
            when Notified do log {
                service Shop.ShopService
            }
            """,
            "closed: Closed",
        )
        // Go; A pending or closed, with the call pending, Notified pending or logged: 1 + 2 * 3 states, 1 + 3 + 2 * 2 steps
        val exploration = explore(zfl)
        val start = exploration.starts.single()
        assertSize(7, 8, start)
        assertEquals(emptyList(), exploration.findings + start.findings)
        val open = start.steps.single { it.command == "open" }
        assertEquals(listOf("A"), open.emits)
        assertEquals(listOf("notify"), start.state(open.to)!!.asyncCalls)
        val calls = start.steps.filter { it.kind == ZflStepKind.ASYNC_CALL }
        assertEquals(2, calls.size)
        calls.forEach {
            assertEquals("notify", it.command)
            assertNull(it.trigger)
            assertEquals(lineOf(zfl, "async call notify"), it.line)
            assertEquals(listOf("Notified"), it.emits)
        }
        val json = start.graphJson("F")
        assertTrue(""""kind":"asyncCall"""" in json && """"asyncCalls":["notify"]""" in json, json)
    }

    @Test
    fun anAsyncCallIsDuplicatedAsTheEventsAre() {
        val zfl = flow(open("async call notify") + notify, "notified: Notified")
        // Go; the call pending; notified
        assertSize(3, 2, explore(zfl).starts.single())
        // Go comes twice and each `open` sends the call twice: with none, one or two Go taken, 1 + 3 + 5 numbers of calls pending
        // steps: Go from 1 + 3 states, the call from 2 + 4
        val twice = explore(zfl, Semantics(delivery = Delivery.AT_LEAST_ONCE)).starts.single()
        assertSize(9, 10, twice)
        assertEquals(emptyList(), twice.findings)
    }

    private val afterCall = flow(
        open("async call notify\nemits Opened") + notify + """
        when Opened do close {
            service Shop.ShopService
        }
        """,
        "notified: Notified",
    )

    @Test
    fun theLinesAfterAnAsyncCallDoNotRunAndAreReported() {
        // Go; the call pending; notified. The line after the call, and the `when` of its event, are never reached
        val exploration = explore(afterCall)
        assertSize(3, 2, exploration.starts.single())
        assertEquals(setOf<Int?>(lineOf(afterCall, "emits Opened"), lineOf(afterCall, "when Opened do close")), exploration.neverReached().toSet())
        assertEquals(2, exploration.neverReached().size)
    }

    @Test
    fun withSameStepTheLinesAfterAnAsyncCallRunInItsStep() {
        // Go; the call and Opened, each pending or done: 1 + 2 * 2 states, 1 + 4 steps
        val exploration = explore(afterCall, Semantics(afterAsyncCall = AfterAsyncCall.SAME_STEP))
        val start = exploration.starts.single()
        assertSize(5, 5, start)
        assertEquals(listOf("Opened"), start.steps.single { it.command == "open" }.emits)
        assertEquals(emptyList(), exploration.findings + start.findings)
    }

    @Test
    fun theResponseOfAnAsyncCallGoesNowhere() {
        // spec:dsl-kotlin/flow-explorer#fx-b3: Go; the call pending; notify answers no one and the flow is stuck
        val start = explore(flow(open("async call notify") + "do notify {\nservice Shop.ShopService\nresponse Notified\n}", "notified: Notified")).starts.single()
        assertSize(3, 2, start)
        assertEquals(emptyList(), start.steps.single { it.kind == ZflStepKind.ASYNC_CALL }.emits)
        assertEquals(listOf("E1"), start.findings.map { it.check })
    }

    // ---- the flows of the test resources

    @Test
    fun orderFlowJoinsThePaymentAndTheStock() {
        val exploration = exploreFile("editing-fixtures.zfl", "orderFlow")
        // createOrder: pending 1; failed 2 (cancelOrder pending, done); created 78:
        //   the payment runs at most 3 times, and each decline also sends a cancelOrder, pending or done:
        //   to run 1 + 2 + 3, authorized 1 + 2 + 3
        //   the stock is to reserve, reserved, taken by the join, or unavailable: 4 with the payment to run, so 6 * 4
        //   authorized, the event is pending or taken: 2 * 2 with the stock to reserve or unavailable, 3 with it reserved and the join not
        //   done, 2 with it done (OrderFulfilled pending, confirmed): 6 * 9
        // and all of it with the timer of OrderTimeout armed or fired: 2 * 81
        val start = exploration.start("OrderPlaced")
        assertEquals(162, start.states.size)
        // at rest: failed; and authorized at the 1st, 2nd or 3rd run, with the stock unavailable or the order confirmed
        assertEquals(7, start.atRest.size)
        // bad: unavailable with no decline (no end, half a join), confirmed after a decline cancelled the order too (2)
        assertEquals(3, start.atRest.count { it.verdict == "bad" })
        assertEquals(1, start.found("E1").size)
        assertEquals(listOf("StockReserved"), start.found("E1").single().trace.last().let { start.state(it.state)!! }.halfJoins.single().waits)
        assertEquals(2, start.atRest.count { it.ends.size == 2 })
        assertTrue(start.found("E2").isNotEmpty())
        // OrderTimeout has no consumer
        assertSize(1, 0, exploration.start("OrderTimeout"))
        assertEquals(emptyList(), exploration.neverReached())
    }

    @Test
    fun shippingFlowJoinsAGroupWithAnAlternative() {
        val exploration = exploreFile("editing-fixtures.zfl", "shippingFlow")
        // n of the two chooseCarrier done (1, 2, 1 ways); of its n CarrierChosen, 0 to n taken by notifyCustomer, by the join of
        // auditParcel and by the one of closeParcel; the other auditParcel done or not; the join has ParcelReady or not;
        // of the ParcelAudited sent so far, 0 to all taken: (n + 1) * (n + 1) * (8n + 6), so 6 + 2 * 56 + 198
        val start = exploration.start("ParcelReady")
        assertEquals(316, start.states.size)
        assertEquals(listOf("ParcelClosed"), start.atRest.single().ends)
        assertEquals(emptyList(), start.findings)
        // ParcelReturned alone: notifyCustomer and half the join of closeParcel, in any order
        val returned = exploration.start("ParcelReturned")
        assertSize(4, 4, returned)
        assertEquals(listOf("E1"), returned.findings.map { it.check })
        assertEquals(listOf("CarrierChosen or ParcelReturned"), returned.atRest.single().halfJoins.single().seen)
        assertEquals(emptyList(), exploration.neverReached())
    }

    @Test
    fun paymentsFlowLeavesItsJoinHalfDoneBecauseEachStartRunsAlone() {
        val exploration = exploreFile("subscriptions.zfl", "PaymentsFlow")
        // the request 1; to charge, with PaymentTimeout armed, pending or done 3; charged, with it cancelled, pending or done 3:
        // times 2 paid (PaymentSucceeded pending, or taken by the join), times 4 failed (retry and suspend, each done or not)
        val start = exploration.start("CustomerRequestsSubscriptionRenewal")
        assertEquals(1 + 3 + 3 * 2 + 3 * 4, start.states.size)
        // at rest: paid or failed, with the timeout cancelled or done; paid alone is stuck, failed and timed out has two ends
        assertEquals(4, start.atRest.size)
        assertEquals(2, start.atRest.count { it.verdict == "bad" })
        assertEquals(listOf("E1", "E2"), start.findings.map { it.check })
        val billing = exploration.start("BillingCycleEnded")
        assertSize(2, 1, billing)
        assertEquals(listOf("E1"), billing.findings.map { it.check })
        val timeout = exploration.start("PaymentTimeout")
        assertSize(2, 1, timeout)
        assertEquals(emptyList(), timeout.findings)
        // no start sees both events of the join: recordPayment and the end `completed`
        val text = readTestFile("flow/subscriptions.zfl")
        assertEquals(setOf<Int?>(lineOf(text, "when PaymentSucceeded and BillingCycleEnded"), lineOf(text, "completed: PaymentRecorded")), exploration.neverReached().toSet())
    }

    // ---- the state graph JSON (spec:dsl-kotlin/flow-explorer#fx-r17)

    @Test
    fun theGraphJsonCoversJoinsAndAsyncCallsAndNoTwoNodesLookTheSame() {
        val zfl = flow(
            open("emits A, B\nasync call notify") + notify + close, "closed: Closed",
        )
        val start = explore(zfl).starts.single()
        val graph = Json.parseToJsonElement(start.graphJson("F")).jsonObject
        val nodes = graph["nodes"]!!.jsonArray.map { it.jsonObject }
        val edges = graph["edges"]!!.jsonArray.map { it.jsonObject }
        assertTrue(edges.any { it["kind"]!!.jsonPrimitive.content == "asyncCall" })
        assertTrue(edges.all { "diff" in it && "flowNodes" in it && "flowEdges" in it })
        assertTrue(edges.any { "join" in it }, "an event the join took without running")
        assertTrue(nodes.any { "asyncCalls" in it })
        assertTrue(nodes.any { "halfJoins" in it })
        val counts = nodes.flatMap { it["joinCounts"]?.jsonArray.orEmpty() }.map { it.jsonObject }
        assertTrue(counts.any { it["fired"]!!.jsonPrimitive.content == "true" }, "the join fired")
        assertTrue(counts.any { it["fired"]!!.jsonPrimitive.content == "false" && it["counts"]!!.jsonArray.size == 2 })
        assertEquals(nodes.size, nodes.map { it.filterKeys { key -> key != "id" } }.toSet().size)
        assertEquals(start.graphJson("F"), explore(zfl).starts.single().graphJson("F"))
    }

    @Test
    fun aPendingAsyncCallTellsItsCallerAndLine() {
        val zfl = flow(open("emits A\nasync call notify") + notify, "notified: Notified")
        val start = explore(zfl).starts.single()
        val nodes = Json.parseToJsonElement(start.graphJson("F")).jsonObject["nodes"]!!.jsonArray.map { it.jsonObject }
        val pending = nodes.flatMap { it["pendingAsyncCalls"]?.jsonArray.orEmpty() }.map { it.jsonObject }.distinct().single()
        assertEquals("notify", pending["command"]!!.jsonPrimitive.content)
        assertEquals("open", pending["caller"]!!.jsonPrimitive.content)
        assertEquals(lineOf(zfl, "async call notify"), pending["line"]!!.jsonPrimitive.content.toInt())
        // the plain list of commands is still there
        assertTrue(nodes.any { it["asyncCalls"]?.jsonArray?.map { c -> c.jsonPrimitive.content } == listOf("notify") })
        val members = Json.parseToJsonElement(start.graphJson("F")).jsonObject["members"]!!.jsonArray
        assertEquals(0, members.size)
    }
}
