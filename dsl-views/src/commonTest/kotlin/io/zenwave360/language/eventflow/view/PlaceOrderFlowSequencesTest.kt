package io.zenwave360.language.eventflow.view

import io.zenwave360.language.readViewsTestFile
import io.zenwave360.language.zfl.ZflParser
import io.zenwave360.language.zfl.semantic.ZflSemanticAnalyzer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Paths of the real place-order flow (PLAN.md D20-D23), read from the live ZFL copy in dsl-views test resources. */
class PlaceOrderFlowSequencesTest {

    private fun diagrams(mode: MermaidSequenceRenderMode): MermaidDiagramsView =
        ZflToMermaidDiagramsTransformer().transform(
            ZflSemanticAnalyzer().analyze(ZflParser().parseModel(readViewsTestFile("flow/place-order-flow.zfl"))),
            mode
        )

    @Test
    fun separateVariantsListsEveryPathOnce() {
        val titles = diagrams(MermaidSequenceRenderMode.SEPARATE_VARIANTS).sequences.map { it.title }

        assertEquals(
            listOf(
                "from StartOrderCheckout → StockReservedResult → authorized → FulfillmentScheduled → PaymentCaptured to completed",
                "from StartOrderCheckout → StockReservedResult → failed → retried → authorized → FulfillmentScheduled → PaymentCaptured to completed",
                "from StartOrderCheckout → StockUnavailableResult to stockGone",
                "from StartOrderCheckout → StockReservedResult → declined to orderCancelled",
                "from StartOrderCheckout → StockReservedResult → authorized → FulfillmentFailed to orderCancelled",
                "from StartOrderCheckout → StockReservedResult → authorized → FulfillmentScheduled → PaymentCaptureFailed to orderCancelled",
                "from StartOrderCheckout → StockReservedResult → failed → retried → declined to orderCancelled",
                "from StartOrderCheckout → StockReservedResult → failed → retried → authorized → FulfillmentFailed to orderCancelled",
                "from StartOrderCheckout → StockReservedResult → failed → loop retryPayment → retry-exhausted to orderCancelled",
                "from StartOrderCheckout → StockReservedResult → failed → retried → authorized → FulfillmentScheduled → PaymentCaptureFailed to orderCancelled",
                "from ReservationExpired to orderCancelled"
            ),
            titles
        )
        assertEquals(titles.size, titles.toSet().size, "titles must be unique")
    }

    @Test
    fun aCycleIsOneVariantDrawnOnceAsALoopAndTheOthersKeepTheirIds() {
        val flow = ZflSemanticAnalyzer().analyze(ZflParser().parseModel(readViewsTestFile("flow/place-order-flow.zfl"))).flows.single()
        val ids = zflFlowVariants(flow).map { it.variant.id }
        // `sequence:orderCancelled:5` (failed → retry-exhausted, no turn) is the same variant as the loop, which keeps the id of its own path (9)
        assertEquals(
            listOf(
                "completed:0", "completed:1", "stockGone:2", "orderCancelled:3", "orderCancelled:4", "orderCancelled:6", "orderCancelled:7",
                "orderCancelled:8", "orderCancelled:9", "orderCancelled:10", "orderCancelled:11",
            ).map { "sequence:$it" },
            ids
        )
        val loop = diagrams(MermaidSequenceRenderMode.SEPARATE_VARIANTS).sequences.single { "loop retryPayment" in it.title }
        assertEquals(listOf("StockReservedResult", "failed", "loop retryPayment", "retry-exhausted"), loop.branchLabels)
        val lines = loop.mermaid.lines()
        val open = lines.indexOf("    loop retryPayment")
        assertEquals(
            listOf(
                "        PaymentsProcessingService-->>PaymentsProcessingService: PaymentFailed",
                "        PaymentsProcessingService->>PaymentsProcessingService: retryPayment",
                "        PaymentsProcessingService-->>PaymentsProcessingService: PaymentRetried",
                "        PaymentsProcessingService->>PaymentsProcessingService: authorizePayment",
                "    end",
                "    PaymentsProcessingService-->>PaymentsProcessingService: PaymentFailed",
                "    PaymentsProcessingService->>PaymentsProcessingService: retryPayment",
            ),
            lines.subList(open + 1, open + 8)
        )
        // the turn is drawn once, and no other variant has a loop
        assertEquals(1, lines.count { it == "    loop retryPayment" })
        assertEquals(1, diagrams(MermaidSequenceRenderMode.SEPARATE_VARIANTS).sequences.count { "loop " in it.mermaid })
    }

    @Test
    fun anAltDiagramNeverCutsALoopInTwo() {
        val model = ZflSemanticAnalyzer().analyze(ZflParser().parseModel(readViewsTestFile("flow/place-order-flow.zfl")))
        val variants = zflFlowVariants(model.flows.single()).map { it.variant }
        val loop = variants.first { "loop retryPayment" in it.title }
        // the line that holds the loop with at least one other variant of its outcome
        val line = flowVariantTree(variants).first { it.outcome == loop.outcome }.nodes.first { loop.id in it.variantIds && it.variantIds.size > 1 }
        val lines = ZflToMermaidDiagramsTransformer().transformVariants(model, line.id)!!.mermaid.lines().map { it.trim() }
        assertTrue(lines.any { it == "loop retryPayment" }, lines.joinToString("\n"))
        assertEquals(lines.count { it == "loop retryPayment" }, lines.count { it == "end" } - lines.count { it.startsWith("alt ") })
    }

    @Test
    fun separateVariantsHaveNoWarningsNothingAfterTerminalEventAndExactlyOneHappyPath() {
        val view = diagrams(MermaidSequenceRenderMode.SEPARATE_VARIANTS)

        view.sequences.forEach { sequence ->
            assertEquals("    %% PlaceOrderFlow: ${sequence.title}", sequence.mermaid.lines()[1])
            assertFalse(sequence.mermaid.lines().drop(2).any { "%%" in it }, sequence.mermaid)
            val lines = sequence.mermaid.lines()
            assertTrue(lines.last().startsWith("    Note over "), sequence.mermaid)
            assertTrue(lines[lines.size - 2].contains("-->>"), sequence.mermaid)
        }
        val happy = view.sequences.filter { it.happy }
        assertEquals(1, happy.size)
        assertEquals("completed", happy.single().endOutcome)
        assertEquals(
            "from StartOrderCheckout → StockReservedResult → authorized → FulfillmentScheduled → PaymentCaptured to completed",
            happy.single().title
        )
        assertEquals(listOf("StockReservedResult", "authorized", "FulfillmentScheduled", "PaymentCaptured"), happy.single().branchLabels)
    }

    @Test
    fun happyPathMermaidExactText() {
        val happy = diagrams(MermaidSequenceRenderMode.SEPARATE_VARIANTS).sequences.single { it.happy }

        assertEquals(
            """
            sequenceDiagram
                %% PlaceOrderFlow: from StartOrderCheckout → StockReservedResult → authorized → FulfillmentScheduled → PaymentCaptured to completed
                actor Customer
                participant OrdersCheckoutService as OrdersCheckoutService
                participant InventoryService as InventoryService
                participant PaymentsProcessingService as PaymentsProcessingService
                participant FulfillmentShippingService as FulfillmentShippingService
                participant NotificationsConsumerService as NotificationsConsumerService
                Customer->>OrdersCheckoutService: startOrderCheckout
                OrdersCheckoutService->>InventoryService: reserveStock
                InventoryService-->>OrdersCheckoutService: StockReservedResult
                OrdersCheckoutService-->>PaymentsProcessingService: OrderCreated
                PaymentsProcessingService->>PaymentsProcessingService: authorizePayment
                PaymentsProcessingService-->>OrdersCheckoutService: PaymentAuthorized
                OrdersCheckoutService->>OrdersCheckoutService: confirmOrder
                OrdersCheckoutService->>InventoryService: confirmStockReservation
                InventoryService-->>OrdersCheckoutService: StockReservationConfirmed
                OrdersCheckoutService-->>FulfillmentShippingService: OrderConfirmed
                FulfillmentShippingService->>FulfillmentShippingService: scheduleFulfillment
                FulfillmentShippingService-->>PaymentsProcessingService: FulfillmentScheduled
                PaymentsProcessingService->>PaymentsProcessingService: capturePayment
                PaymentsProcessingService-->>NotificationsConsumerService: PaymentCaptured
                NotificationsConsumerService->>NotificationsConsumerService: sendOrderConfirmation
                NotificationsConsumerService-->>NotificationsConsumerService: OrderConfirmationSent
                Note over NotificationsConsumerService: end completed
            """.trimIndent(),
            happy.mermaid
        )
    }

    @Test
    fun stockGonePathDoesNotGoThroughPayments() {
        val stockGone = diagrams(MermaidSequenceRenderMode.SEPARATE_VARIANTS).sequences.single { it.endOutcome == "stockGone" }

        assertFalse(stockGone.mermaid.contains("authorizePayment"), stockGone.mermaid)
        assertTrue(stockGone.mermaid.contains("InventoryService-->>OrdersCheckoutService: StockUnavailableResult"), stockGone.mermaid)
    }

    @Test
    fun altBlocksKeepsOneDiagramPerOutcomeAndStartWithoutWarnings() {
        val view = diagrams(MermaidSequenceRenderMode.ALT_BLOCKS)

        assertEquals(
            listOf(
                "from StartOrderCheckout to completed",
                "from StartOrderCheckout → StockUnavailableResult to stockGone",
                "from StartOrderCheckout to orderCancelled",
                "from ReservationExpired to orderCancelled"
            ),
            view.sequences.map { it.title }
        )
        view.sequences.forEach { assertFalse(it.mermaid.lines().drop(2).any { line -> "%%" in line }, it.mermaid) }
        assertEquals(1, view.sequences.count { it.happy })
        assertTrue(view.sequences.single { it.title == "from StartOrderCheckout to completed" }.happy)
    }

    @Test
    fun actorsFirstThenParticipantsWithoutBoxes() {
        val mermaid = diagrams(MermaidSequenceRenderMode.SEPARATE_VARIANTS).sequences.first().mermaid.lines()

        assertEquals("sequenceDiagram", mermaid[0])
        assertTrue(mermaid[1].startsWith("    %% PlaceOrderFlow: "))
        assertEquals("    actor Customer", mermaid[2])
        assertEquals("    participant OrdersCheckoutService as OrdersCheckoutService", mermaid[3])
        assertTrue(mermaid.none { it.trimStart().startsWith("box ") })
    }
}
