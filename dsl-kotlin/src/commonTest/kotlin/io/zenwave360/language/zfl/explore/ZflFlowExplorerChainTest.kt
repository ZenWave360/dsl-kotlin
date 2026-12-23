package io.zenwave360.language.zfl.explore

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * spec:dsl-kotlin/flow-explorer#fx-g9: with `rowChaining=steps`, a command whose rows chain stops after one row and goes on in a later step, for a single member and
 * a `[]` member, with its callers waiting for it, each command emitting its events at its own last row.
 */
class ZflFlowExplorerChainTest {

    private fun explore(zfl: String, zdl: String, enabled: Set<String> = emptySet()) = ExplorerFixtures.explore(zfl, Semantics(rowChaining = RowChaining.STEPS), zdl, enabled = enabled)

    private val zdl = """
        @aggregate
        @lifecycle(field: status, initial: CREATED)
        entity Order {
            orderId String required unique
            status OrderStatus
        }
        enum OrderStatus { CREATED, CONFIRMED }

        @aggregate
        @lifecycle(field: status, initial: FAILED)
        entity Payment {
            orderId String required unique
            status PaymentStatus
        }
        enum PaymentStatus { FAILED, REQUESTED, AUTHORIZED, CAPTURED, VOIDED }

        input OrderInput { orderId String }

        service OrderService for (Order) {
            @transition(from: CREATED, to: CONFIRMED)
            confirmOrder(OrderInput) Order
        }

        service PaymentService for (Payment) {
            @transition(from: FAILED, to: REQUESTED)
            @transition(from: REQUESTED, to: AUTHORIZED)
            authorize(OrderInput) Payment
            @transition(from: AUTHORIZED, to: CAPTURED)
            capture(OrderInput) Payment
            @transition(from: REQUESTED, to: VOIDED)
            voidPayment(OrderInput) Payment
        }
    """

    private fun flow(member: String, body: String, end: String) = """
        systems { Shop { service OrderService { commands: confirmOrder } service PaymentService { commands: authorize, capture, voidPayment } } }
        flow ChainFlow {
            view ChainView by Order.orderId { Order $member }
            start Go { orderId String }
            $body
            end { $end }
        }
    """

    /** confirmOrder calls authorize, whose two rows chain, and then capture, which needs the state the second row leaves. */
    private val callers = """
        when Go do confirmOrder {
            service Shop.OrderService
            call authorize
            call capture
            emits Confirmed
        }
        do authorize {
            service Shop.PaymentService
            emits AuthDone
        }
        do capture {
            service Shop.PaymentService
            emits CaptureDone
        }
    """

    @Test
    fun aCallerWaitsForItsCalleeNextRowAndTheCallsAfterItSeeTheFinalState() {
        val zfl = flow("Payment.orderId", callers, "done: Confirmed { Order: CONFIRMED, Payment: CAPTURED }")
        val start = explore(zfl, zdl = zdl, enabled = setOf("E5")).starts.single()
        assertEquals(emptyList(), start.findings.map { it.message })
        val trace = start.traceTo(start.atRest.single().id)
        assertEquals(listOf(ZflStepKind.START, ZflStepKind.DELIVERY, ZflStepKind.CONTINUATION), trace.map { it.step.kind })
        // the first step stops at the callee's first row: the caller has not gone on to capture, and has emitted nothing
        assertEquals(mapOf("Order" to "CREATED→CONFIRMED", "Payment" to "FAILED→REQUESTED"), trace[1].step.diff)
        assertEquals(emptyList(), trace[1].step.emits)
        // the continuation runs the second row, then the caller's next call, then its events
        assertEquals(mapOf("Payment" to "REQUESTED→CAPTURED"), trace[2].step.diff)
        assertEquals(setOf("AuthDone", "CaptureDone", "Confirmed"), trace[2].step.emits.toSet())
        assertEquals("CAPTURED", start.atRest.single().members["Payment"])
    }

    @Test
    fun aContinuationInTheStoryNamesTheStateItReaches() {
        fun step(diff: Map<String, String>) = ZflTraceStep(
            "s", ZflExploredStep("a", "b", ZflStepKind.CONTINUATION, "authorizePayment", null, null, emptyList(), emptyList(), diff, emptyList(), emptyList()),
        )
        assertEquals("authorizePayment → AUTHORIZED", ZflFindingStories.how(listOf(step(mapOf("Payment" to "REQUESTED→AUTHORIZED")))))
        assertEquals("authorizePayment (no change)", ZflFindingStories.how(listOf(step(emptyMap()))))
        val zfl = flow("Payment.orderId", callers, "done: Confirmed { Order: CONFIRMED, Payment: CAPTURED }")
        val start = explore(zfl, zdl = zdl, enabled = setOf("E5")).starts.single()
        val how = ZflFindingStories.how(start.traceTo(start.atRest.single().id))
        assertTrue(how.endsWith(" → CAPTURED"), how)
        assertTrue("(rest)" !in how, how)
    }

    @Test
    fun aContinuationThatFindsNoRowEmitsNothingAndItsCallerGoesOn() {
        val timer = """
            timer after Go "1 minutes" do voidPayment {
                service Shop.PaymentService
                emits Voided
            }
        """
        val zfl = flow("Payment.orderId", callers + timer, "done: Confirmed { Order: CONFIRMED, Payment: CAPTURED }\n voided: Voided { Payment: VOIDED }")
        val start = explore(zfl, zdl = zdl, enabled = setOf("E5")).starts.single()
        val lost = start.findings.single { it.message.startsWith("the next row of authorize found Payment in VOIDED") }
        val last = lost.trace.last().step
        assertEquals(ZflStepKind.CONTINUATION, last.kind)
        // authorize is silent, and so is capture on a voided payment: confirmOrder goes on and emits its own event (spec:dsl-kotlin/flow-explorer#fx-r15)
        assertEquals(listOf("Confirmed"), last.emits)
        assertTrue(start.atRest.any { it.members["Payment"] == "VOIDED" && "Confirmed" in it.ends })
        assertTrue(start.steps.none { it.from == lost.trace.last().step.from && "CaptureDone" in it.emits })
    }

    @Test
    fun aCallerThatMovedForAnAnswerThatNeverComesKeepsItsChangeAndEmitsNothing() {
        val waits = """
            when Go do confirmOrder {
                service Shop.OrderService
                call authorize
                on AuthDone emits Confirmed
            }
            do authorize {
                service Shop.PaymentService
                response AuthDone
            }
            timer after Go "1 minutes" do voidPayment {
                service Shop.PaymentService
                emits Voided
            }
        """
        val start = explore(flow("Payment.orderId", waits, "done: Confirmed\n voided: Voided"), zdl = zdl, enabled = setOf("E5")).starts.single()
        val lost = start.steps.filter { it.kind == ZflStepKind.CONTINUATION && start.state(it.from)!!.members["Payment"] == "VOIDED" }
        assertEquals(setOf(emptyList()), lost.map { it.emits }.toSet())
        assertTrue(lost.all { start.state(it.to)!!.members["Order"] == "CONFIRMED" })
        val left = start.steps.map { it.from }.toSet()
        assertEquals(emptyList(), start.states.filter { !it.atRest && it.id !in left }.map { it.id })
    }

    @Test
    fun theEventsAreOnTheStepThatEmitsThemAndTheirEdgesToo() {
        val zfl = flow("Payment.orderId", "when Go do authorize {\n service Shop.PaymentService\n emits AuthDone\n}", "done: AuthDone { Payment: AUTHORIZED }")
        val start = explore(zfl, zdl = zdl).starts.single()
        val steps = start.steps.filter { it.kind == ZflStepKind.DELIVERY || it.kind == ZflStepKind.CONTINUATION }
        val first = steps.single { it.kind == ZflStepKind.DELIVERY }
        val continuation = steps.single { it.kind == ZflStepKind.CONTINUATION }
        assertEquals(emptyList(), first.emits)
        assertEquals(listOf("AuthDone"), continuation.emits)
        assertTrue("event:AuthDone" !in first.flowNodes, first.flowNodes.toString())
        assertTrue("event:AuthDone" in continuation.flowNodes, "first ${first.flowNodes} continuation ${continuation.flowNodes}")
        assertTrue(first.flowEdges.none { "to[event:AuthDone]" in it }, first.flowEdges.toString())
        assertTrue(continuation.flowEdges.any { "from[command:authorize]to[event:AuthDone]" in it }, continuation.flowEdges.toString())
    }

    @Test
    fun aRowThatWasNotTakenDoesNotStopTheNextOne() {
        // from NEW both rows apply; the first one leads to MID, which the second leaves: it runs in a later step
        val rows = """
            @aggregate
            @lifecycle(field: status, initial: NEW)
            entity Payment {
                orderId String required unique
                status PaymentStatus
            }
            enum PaymentStatus { NEW, MID, DONE }
            input OrderInput { orderId String }
            service PaymentService for (Payment) {
                @transition(from: NEW, to: MID)
                @transition(from: [NEW, MID], to: DONE)
                advance(OrderInput) Payment
            }
        """
        val zfl = """
            systems { Shop { service PaymentService { commands: advance } } }
            flow RowsFlow {
                view RowsView by Payment.orderId { Payment }
                start Go { orderId String }
                when Go do advance {
                    service Shop.PaymentService
                    emits Advanced
                }
                end { done: Advanced }
            }
        """
        val start = explore(zfl, zdl = rows).starts.single()
        assertTrue(start.steps.any { it.kind == ZflStepKind.CONTINUATION && it.diff == mapOf("Payment" to "MID→DONE") }, start.steps.map { it.diff }.toString())
        assertEquals(setOf("DONE"), start.atRest.map { it.members["Payment"] }.toSet())
    }

    @Test
    fun aArrayMemberWaitsForItsNextRowAsOneUnitAndATimerSeesTheStateInBetween() {
        val timer = """
            timer after Go "1 minutes" do voidPayment {
                service Shop.PaymentService
                emits Voided
            }
        """
        val zfl = flow("Payment[].orderId", "when Go do authorize {\n service Shop.PaymentService\n emits AuthDone\n}\n$timer", "done: AuthDone { Payment: AUTHORIZED }\n voided: Voided { Payment: VOIDED }")
        val start = explore(zfl, zdl = zdl, enabled = setOf("E5")).starts.single()
        val between = start.states.filter { it.continuations.isNotEmpty() }
        assertTrue(between.isNotEmpty())
        assertEquals(listOf("authorize on Payment ([REQUESTED])"), between.first().continuations)
        assertTrue(start.steps.any { it.kind == ZflStepKind.TIMER && start.state(it.from)!!.continuations.isNotEmpty() && it.diff == mapOf("Payment" to "[REQUESTED]→[VOIDED]") })
        assertTrue(start.steps.any { it.kind == ZflStepKind.CONTINUATION && it.diff == mapOf("Payment" to "[REQUESTED]→[AUTHORIZED]") })
        assertTrue(start.findings.any { it.message.startsWith("the next row of authorize found Payment in VOIDED") })
    }
}
