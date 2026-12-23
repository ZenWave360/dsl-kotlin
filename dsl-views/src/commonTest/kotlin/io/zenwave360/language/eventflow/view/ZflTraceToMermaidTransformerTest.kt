package io.zenwave360.language.eventflow.view

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.explore.RowChaining
import io.zenwave360.language.zfl.explore.Semantics
import io.zenwave360.language.zfl.explore.ZflExploration
import io.zenwave360.language.zfl.explore.ZflFlowExplorer
import io.zenwave360.language.zfl.explore.ZflStartExploration
import io.zenwave360.language.zfl.lint.ZflLinter
import io.zenwave360.language.zfl.semantic.ZflFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** spec:dsl-kotlin/flow-explorer#fx-r12: a trace of the explorer as a sequence diagram. */
class ZflTraceToMermaidTransformerTest {

    private val zdl = """
        @aggregate
        @lifecycle(field: status, initial: CREATED)
        entity Order {
            orderId String required unique
            status OrderStatus
        }
        enum OrderStatus { CREATED, CONFIRMED, CANCELLED }

        @aggregate
        @lifecycle(field: status, initial: AUTHORIZED)
        entity Payment {
            orderId String required unique
            status PaymentStatus
        }
        enum PaymentStatus { AUTHORIZED, DECLINED, CAPTURED, VOIDED, VOID_FAILED }

        input OrderInput { orderId String }

        service OrderService for (Order) {
            @transition(to: CREATED)
            placeOrder(OrderInput) Order
            @transition(from: CREATED, to: CONFIRMED)
            confirmOrder(OrderInput) Order
            @transition(from: [CREATED, CONFIRMED], to: CANCELLED)
            cancelOrder(OrderInput) Order
        }

        service PaymentService for (Payment) {
            @transition(to: [AUTHORIZED, DECLINED])
            authorizePayment(OrderInput) Payment
            @transition(from: AUTHORIZED, to: CAPTURED)
            capturePayment(OrderInput) Payment
            @transition(from: AUTHORIZED, to: [VOIDED, VOID_FAILED])
            voidPayment(OrderInput) Payment
        }
    """

    private fun flow(body: String, end: String) = """
        systems {
            Shop {
                service OrderService { commands: placeOrder, confirmOrder, cancelOrder }
                service PaymentService { commands: authorizePayment, capturePayment, voidPayment }
            }
        }

        flow OrderFlow {
            view OrderView by Order.orderId {
                Order
                Payment.orderId
            }

            @actor(Customer)
            start PlaceOrder {
                orderId String
            }

            when PlaceOrder do placeOrder {
                service Shop.OrderService
                emits OrderPlaced
            }

            $body

            end {
                $end
            }
        }
    """.trimIndent()

    private val authorize = """
        when OrderPlaced do authorizePayment {
            service Shop.PaymentService
            @outcome(authorized)
            emits PaymentAuthorized
            @outcome(declined)
            emits PaymentDeclined
        }
    """

    private fun parse(zfl: String): ZflFlow = ZflLinter().lint(zfl, "flow.zfl").model.flows.single()

    private fun explore(zfl: String, enabled: Set<String>): Pair<ZflFlow, ZflExploration> {
        val flow = parse(zfl)
        return flow to ZflFlowExplorer(enabled = enabled).explore(flow, mapOf("Shop" to ZdlParser().parseModel(zdl)))
    }

    private fun diagram(zfl: String, check: String, subject: String? = null): String {
        val (flow, exploration) = explore(zfl, setOf(check))
        val finding = (exploration.starts.flatMap { it.findings } + exploration.findings)
            .first { it.check == check && (subject == null || it.subject == subject) }
        return ZflTraceToMermaidTransformer(flow).finding(finding)!!
    }

    private val happy = authorize + """
        when PaymentAuthorized do confirmOrder {
            service Shop.OrderService
            emits OrderConfirmed
        }
        when OrderConfirmed do capturePayment {
            service Shop.PaymentService
            emits PaymentCaptured
        }
        when PaymentDeclined do cancelOrder {
            service Shop.OrderService
            emits OrderCancelled
        }
    """

    private val raceEnd = "completed: PaymentCaptured { Payment: CAPTURED }\ncancelled: OrderCancelled { Payment: VOIDED }"

    private val happyEnd = "completed: PaymentCaptured { Order: CONFIRMED, Payment: CAPTURED }\ncancelled: OrderCancelled { Order: CANCELLED, Payment: DECLINED }"

    private val race = authorize + """
        when PaymentAuthorized do confirmOrder {
            service Shop.OrderService
            emits OrderConfirmed
        }
        when OrderConfirmed do capturePayment {
            service Shop.PaymentService
            emits PaymentCaptured
        }
        when PaymentAuthorized do cancelOrder {
            service Shop.OrderService
            emits OrderCancelled
        }
    """

    private val e5 = """
        when OrderPlaced do authorizePayment {
            service Shop.PaymentService
            @outcome(ok)
            emits PaymentOk
        }
        when PaymentOk do capturePayment {
            service Shop.PaymentService
            emits PaymentCaptured
        }
    """

    private val callee = authorize + """
        when PaymentAuthorized do confirmOrder {
            service Shop.OrderService
            call notifyCustomer
            on CustomerNotified emits OrderConfirmed
            on NotificationFailed emits OrderFailed
        }
        do notifyCustomer {
            service Shop.OrderService
            response CustomerNotified
        }
    """


    private fun atRestWith(start: ZflStartExploration, order: String, payment: String) =
        start.atRest.single { it.members["Order"] == order && it.members["Payment"] == payment }

    private val timerDiagram = """
            sequenceDiagram
                %% OrderFlow: s13
                actor Customer
                participant OrderService as OrderService
                participant PaymentService as PaymentService
                Customer->>OrderService: placeOrder
                OrderService-->>OrderService: emits OrderPlaced
                Note over OrderService: Order: none→CREATED
                OrderService-->>PaymentService: OrderPlaced
                PaymentService->>PaymentService: authorizePayment
                PaymentService-->>PaymentService: emits PaymentAuthorized
                Note over PaymentService: Payment: none→AUTHORIZED
                PaymentService-->>OrderService: PaymentAuthorized
                OrderService->>OrderService: confirmOrder
                OrderService-->>OrderService: emits OrderConfirmed
                Note over OrderService: Order: CREATED→CONFIRMED
                OrderService-->>PaymentService: OrderConfirmed
                PaymentService->>PaymentService: capturePayment
                PaymentService-->>PaymentService: emits PaymentCaptured
                Note over PaymentService: Payment: AUTHORIZED→CAPTURED
                Note over OrderService: ⏳ cancelOrder
                OrderService->>OrderService: cancelOrder
                OrderService-->>OrderService: emits OrderCancelled
                Note over OrderService: Order: CONFIRMED→CANCELLED
        """.trimIndent()

    private val e3Diagram = """
            sequenceDiagram
                %% OrderFlow: E3
                actor Customer
                participant OrderService as OrderService
                participant PaymentService as PaymentService
                Customer->>OrderService: placeOrder
                OrderService-->>OrderService: emits OrderPlaced
                Note over OrderService: Order: none→CREATED
                OrderService-->>PaymentService: OrderPlaced
                PaymentService->>PaymentService: authorizePayment
                PaymentService-->>PaymentService: emits PaymentAuthorized
                Note over PaymentService: Payment: none→AUTHORIZED
                PaymentService-->>OrderService: PaymentAuthorized
                OrderService->>OrderService: cancelOrder
                OrderService-->>OrderService: emits OrderCancelled
                Note over OrderService: Order: CREATED→CANCELLED
                PaymentService-->>OrderService: PaymentAuthorized
                OrderService->>OrderService: confirmOrder
                Note over OrderService: assumed outsideFrom: confirmOrder on Order in CANCELLED#59; no state change, no event
                Note over OrderService: ⚠ E3: cancelled reached with Payment AUTHORIZED#59; expected [VOIDED]
        """.trimIndent()

    private val e5Diagram = """
            sequenceDiagram
                %% OrderFlow: E5
                actor Customer
                participant OrderService as OrderService
                participant PaymentService as PaymentService
                Customer->>OrderService: placeOrder
                OrderService-->>OrderService: emits OrderPlaced
                Note over OrderService: Order: none→CREATED
                OrderService-->>PaymentService: OrderPlaced
                PaymentService->>PaymentService: authorizePayment
                PaymentService-->>PaymentService: emits PaymentOk
                Note over PaymentService: Payment: none→DECLINED
                Note over PaymentService: assumed open: authorizePayment Payment none→DECLINED chosen without data
                PaymentService-->>PaymentService: PaymentOk
                PaymentService->>PaymentService: capturePayment
                Note over PaymentService: assumed outsideFrom: capturePayment on Payment in DECLINED#59; no state change, no event
                Note over PaymentService: ⚠ E5: capturePayment reached while Payment is DECLINED, outside every from: AUTHORIZED
        """.trimIndent()

    private val e7Diagram = """
            sequenceDiagram
                %% OrderFlow: E7
                actor Customer
                participant OrderService as OrderService
                participant PaymentService as PaymentService
                Customer->>OrderService: placeOrder
                OrderService-->>OrderService: emits OrderPlaced
                Note over OrderService: Order: none→CREATED
                OrderService-->>PaymentService: OrderPlaced
                PaymentService->>PaymentService: authorizePayment
                PaymentService-->>PaymentService: emits PaymentAuthorized
                Note over PaymentService: Payment: none→AUTHORIZED
                PaymentService-->>OrderService: PaymentAuthorized
                OrderService->>OrderService: confirmOrder
                OrderService-->>OrderService: emits OrderConfirmed
                Note over OrderService: Order: CREATED→CONFIRMED
                Note over OrderService: ⚠ E7: confirmOrder handles NotificationFailed, which notifyCustomer does not declare
        """.trimIndent()

    @Test
    fun aTraceToAStateIsOneCommandPerStepWithItsEventsAndTheStateChange() {
        val (flow, exploration) = explore(flow(happy, happyEnd), emptySet())
        val start = exploration.starts.single()
        val state = atRestWith(start, "CONFIRMED", "CAPTURED")
        val expected = """
            sequenceDiagram
                %% OrderFlow: @@STATE@@
                actor Customer
                participant OrderService as OrderService
                participant PaymentService as PaymentService
                Customer->>OrderService: placeOrder
                OrderService-->>OrderService: emits OrderPlaced
                Note over OrderService: Order: none→CREATED
                OrderService-->>PaymentService: OrderPlaced
                PaymentService->>PaymentService: authorizePayment
                PaymentService-->>PaymentService: emits PaymentAuthorized
                Note over PaymentService: Payment: none→AUTHORIZED
                PaymentService-->>OrderService: PaymentAuthorized
                OrderService->>OrderService: confirmOrder
                OrderService-->>OrderService: emits OrderConfirmed
                Note over OrderService: Order: CREATED→CONFIRMED
                OrderService-->>PaymentService: OrderConfirmed
                PaymentService->>PaymentService: capturePayment
                PaymentService-->>PaymentService: emits PaymentCaptured
                Note over PaymentService: Payment: AUTHORIZED→CAPTURED
        """.trimIndent().replace("@@STATE@@", state.id)
        assertEquals(expected, ZflTraceToMermaidTransformer(flow).state(start, state.id))
        assertNull(ZflTraceToMermaidTransformer(flow).state(start, "s9999"))
    }

    @Test
    fun aContinuationStepIsTheNextRowOfTheCommandAndCarriesItsEvents() {
        // spec:dsl-kotlin/flow-explorer#fx-g9: the first row saves REQUESTED and, with rowChaining=steps, a later step saves AUTHORIZED and emits the event
        val chainZdl = """
            @aggregate
            @lifecycle(field: status, initial: FAILED)
            entity Payment {
                orderId String required unique
                status PaymentStatus
            }
            enum PaymentStatus { FAILED, REQUESTED, AUTHORIZED }
            input OrderInput { orderId String }
            service PaymentService for (Payment) {
                @transition(from: FAILED, to: REQUESTED)
                @transition(from: REQUESTED, to: AUTHORIZED)
                reauthorizePayment(OrderInput) Payment
            }
        """
        val zfl = """
            systems { Shop { service PaymentService { commands: reauthorizePayment } } }
            flow RetryFlow {
                view RetryView by Payment.orderId { Payment }
                start Retry { orderId String }
                when Retry do reauthorizePayment {
                    service Shop.PaymentService
                    emits RetryDone
                }
                end { done: RetryDone }
            }
        """
        val flow = ZflLinter().lint(zfl, "flow.zfl").model.flows.single()
        val start = ZflFlowExplorer(Semantics(rowChaining = RowChaining.STEPS)).explore(flow, mapOf("Shop" to ZdlParser().parseModel(chainZdl))).starts.single()
        val diagram = ZflTraceToMermaidTransformer(flow).state(start, start.atRest.single().id)!!
        val lines = diagram.lines().map { it.trim() }
        assertTrue("Note over PaymentService: Payment: FAILED→REQUESTED" in lines, diagram)
        assertTrue("PaymentService->>PaymentService: reauthorizePayment (next row)" in lines, diagram)
        assertTrue("Note over PaymentService: Payment: REQUESTED→AUTHORIZED" in lines, diagram)
        // the event comes once, after the last row
        assertEquals(1, lines.count { it == "PaymentService-->>PaymentService: emits RetryDone" })
        assertTrue(lines.indexOf("PaymentService-->>PaymentService: emits RetryDone") > lines.indexOf("PaymentService->>PaymentService: reauthorizePayment (next row)"))
    }

    @Test
    fun aTimerStepNotesTheTimerBeforeItsCommand() {
        val timer = """
            timer after OrderPlaced "10 minutes" do cancelOrder {
                service Shop.OrderService
                emits OrderCancelled
            }
        """
        val (flow, exploration) = explore(flow(happy + timer, happyEnd), emptySet())
        val start = exploration.starts.single()
        val state = atRestWith(start, "CANCELLED", "CAPTURED")
        assertEquals(timerDiagram.replace("OrderFlow: s13", "OrderFlow: ${state.id}"), ZflTraceToMermaidTransformer(flow).state(start, state.id))
    }

    /** spec:dsl-kotlin/flow-explorer#fx-r15 */
    @Test
    fun aNoopStepNotesItsReason() {
        val zfl = flow(
            """
            when OrderPlaced do confirmOrder {
                service Shop.OrderService
                on { Order: CREATED } noop("not yet")
                emits OrderConfirmed
            }
            """,
            "confirmed: OrderConfirmed",
        )
        val diagram = diagram(zfl, "E1")
        assertTrue("Note over OrderService: noop: not yet" in diagram, diagram)
    }

    @Test
    fun aStepOfAnAndJoinSaysWhatItWaitsForAndAnAsyncCallIsNamed() {
        val zfl = flow(
            """
            when OrderPlaced do authorizePayment {
                service Shop.PaymentService
                @outcome(authorized)
                emits PaymentAuthorized
                @outcome(declined)
                emits PaymentDeclined
            }
            when PaymentAuthorized and PaymentDeclined do confirmOrder {
                service Shop.OrderService
                emits OrderConfirmed
            }
            """,
            "confirmed: OrderConfirmed",
        )
        val waiting = diagram(zfl, "E1")
        assertTrue("Note over OrderService: confirmOrder join: waits for PaymentDeclined" in waiting, waiting)
        assertTrue("OrderService->>OrderService: confirmOrder" !in waiting, waiting)

        val called = diagram(flow("when OrderPlaced do confirmOrder {\nservice Shop.OrderService\nasync call capturePayment\n}\ndo capturePayment {\nservice Shop.PaymentService\nemits PaymentCaptured\n}", "confirmed: OrderConfirmed"), "E1")
        assertTrue("PaymentService->>PaymentService: capturePayment (async call)" in called, called)
    }

    @Test
    fun anAssumedStepListsWhatItTookForGranted() {
        val diagram = diagram(flow(race, raceEnd), "E3")
        assertTrue("    Note over OrderService: assumed outsideFrom: confirmOrder on Order in CANCELLED#59; no state change, no event" in diagram.lines(), diagram)
    }

    @Test
    fun aFindingOfTheRestMarksTheLastStepWithItsCheckId() {
        assertEquals(e3Diagram, diagram(flow(race, raceEnd), "E3"))
    }

    @Test
    fun aStepFindingIsMarkedOnTheStepWhereItHappens() {
        assertEquals(e5Diagram, diagram(flow(e5, "captured: PaymentCaptured { Payment: CAPTURED }"), "E5"))
        assertEquals(e7Diagram, diagram(flow(callee, "done: OrderConfirmed\ncancelled: PaymentDeclined"), "E7", "on:NotificationFailed"))
    }

    @Test
    fun aFindingWithNoTraceHasNoDiagramAndTheOutputIsDeterministic() {
        val (flow, exploration) = explore(flow(happy, happyEnd), setOf("E6"))
        val transformer = ZflTraceToMermaidTransformer(flow)
        assertEquals(null, transformer.finding(io.zenwave360.language.zfl.explore.ZflExplorationFinding("E6", "never reached", 1, emptyList())))
        assertEquals(transformer.state(exploration.starts.single(), "s1"), ZflTraceToMermaidTransformer(flow).state(exploration.starts.single(), "s1"))
    }

    @Test
    fun anOccurrenceIsChosenByTheLineOfTheStepNotByCommandAndTrigger() {
        val zfl = """
            systems {
                Shop {
                    service OrderService { commands: placeOrder }
                }
                Audit {
                    service AuditA { commands: audit }
                    service AuditB { commands: audit }
                    service AuditC { commands: audit }
                }
            }

            flow AuditFlow {
                start PlaceOrder {
                    orderId String
                }
                when PlaceOrder do placeOrder {
                    service Shop.OrderService
                    emits OrderPlaced
                }
                when OrderPlaced do audit {
                    service Audit.AuditA
                    emits AuditedA
                }
                when OrderPlaced do audit {
                    service Audit.AuditB
                    emits AuditedB
                }
                timer after OrderPlaced "1 minute" do audit {
                    service Audit.AuditC
                    emits AuditedC
                }
                end {
                    a: AuditedA
                    b: AuditedB
                    c: AuditedC
                }
            }
        """.trimIndent()
        val flow = parse(zfl)
        val start = ZflFlowExplorer().explore(flow, emptyMap()).starts.single()
        val diagrams = start.steps.filter { it.command == "audit" }.map { step ->
            val target = start.state(step.to)!!
            ZflTraceToMermaidTransformer(flow).state(start, target.id)!!.lines().last { "->>" in it && "audit" in it }.trim()
        }.toSet()
        assertEquals(setOf("AuditA->>AuditA: audit", "AuditB->>AuditB: audit", "AuditC->>AuditC: audit"), diagrams)
    }
}
