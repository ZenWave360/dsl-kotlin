package io.zenwave360.language.eventflow.view

import io.zenwave360.language.zfl.ZflParser
import io.zenwave360.language.zfl.semantic.ZflSemanticAnalyzer
import kotlin.test.Test
import kotlin.test.assertEquals

/** The commands a path runs, with what each ends with, as the walk of spec:dsl-kotlin/state-machines#fv-r4 reads them. */
class ZflSequenceRunsTest {

    private val flow = ZflSemanticAnalyzer().analyze(
        ZflParser().parseModel(
            """
            flow CheckoutFlow {
                start Checkout {}
                when Checkout do startCheckout {
                    service Orders.CheckoutService
                    call reserveStock
                    on StockReserved emits CheckoutStarted
                }
                do reserveStock {
                    service Inventory.StockService
                    response StockReserved
                    response StockMissing
                }
                when CheckoutStarted do payOrder {
                    service Payments.PaymentService
                    @outcome(paid)
                    emits OrderPaid
                    @outcome(refused)
                    emits PaymentRefused
                }
                end {
                    completed: OrderPaid
                    refused: PaymentRefused
                }
            }
            """.trimIndent()
        )
    ).flows.single()

    @Test
    fun aPathRecordsEachRunWithItsTriggerAndWhatItEndsWith() {
        val path = ZflSequencePaths(flow).paths().first { it.endOutcome == "completed" }
        assertEquals("OrderPaid", path.endEvent)
        assertEquals(
            listOf(
                // the outcome of a handled response is the response, as the variant's choice is named
                SequenceRun("startCheckout", "Checkout", events = listOf("CheckoutStarted"), outcome = "StockReserved"),
                SequenceRun("reserveStock", null, responses = listOf("StockReserved")),
                SequenceRun("payOrder", "CheckoutStarted", events = listOf("OrderPaid"), outcome = "paid"),
            ),
            path.runs,
        )
    }

    @Test
    fun aCommandsOutcomesIncludeTheSilentOnesWhenAsked() {
        assertEquals(listOf("payOrder"), ZflSequencePaths(flow).consumers("CheckoutStarted"))
        // a missing stock is answered, and startCheckout handles only StockReserved: it ends with nothing
        val outcomes = ZflSequencePaths(flow, silentOutcomes = true).runOutcomes("startCheckout", "Checkout")
        assertEquals(listOf(listOf("CheckoutStarted"), emptyList()), outcomes.map { it.events })
        assertEquals(listOf("StockMissing"), outcomes[1].runs[1].responses)
        assertEquals(1, ZflSequencePaths(flow).runOutcomes("startCheckout", "Checkout").size)
    }
}
