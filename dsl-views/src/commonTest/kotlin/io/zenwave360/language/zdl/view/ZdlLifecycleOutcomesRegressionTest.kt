package io.zenwave360.language.zdl.view

import io.zenwave360.language.zdl.ZdlParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ZdlLifecycleOutcomesRegressionTest {

    @Test
    fun outcomeWarningsOfAPrefixedMethodStayOnItsOwnAggregate() {
        val model = ZdlParser().parseModel("""
            @aggregate
            @lifecycle(field: status, initial: READY)
            entity Payment { status Status }
            @aggregate
            @lifecycle(field: status, initial: READY)
            entity Order { status Status }
            enum Status { READY, DONE }
            service Operations for (Payment, Order) {
                @success(to: DONE)
                @transition(from: READY, to: DONE)
                finish(id) Payment

                @success(to: DONE, returns: Payment)
                @transition(from: READY, to: DONE)
                finishOrder(id) Order
            }
        """)
        val diagrams = ZdlLifecycleToMermaidStateDiagramTransformer().transform(model)
        val payment = diagrams.single { it.root == "Payment" }
        val order = diagrams.single { it.root == "Order" }
        assertTrue(order.problems.any { it.check == "OUTCOME" && "returns Payment" in it.message })
        assertEquals(emptyList(), payment.problems.filter { it.check == "OUTCOME" }.map { it.message })
    }

    @Test
    fun aRejectionOnlyMethodStillContributesOutcomeWarningsToItsAggregate() {
        val model = ZdlParser().parseModel("""
            @aggregate
            @lifecycle(field: status, initial: READY)
            entity Payment { status Status }
            enum Status { READY, DONE }
            service Operations for (Payment) {
                @transition(from: READY, to: DONE)
                finish(id) Payment

                @failure(from: DONE, error: MissingError)
                inspect(id) Payment
            }
        """)
        assertTrue(model.getProblems().any { "MissingError is not an error" in it["message"].toString() })
        val diagram = ZdlLifecycleToMermaidStateDiagramTransformer().transform(model).single()
        assertTrue(diagram.problems.any { it.check == "OUTCOME" && "MissingError is not an error" in it.message }, diagram.problems.toString())
    }

    private fun orders(outcomes: String) = ZdlLifecycleToMermaidStateDiagramTransformer().transform(ZdlParser().parseModel("""
        @aggregate
        @lifecycle(field: status, initial: PLACED)
        entity Order { status OrderStatus }
        enum OrderStatus { PLACED, SHIPPED, CANCELLED, RETURN_REQUESTED }
        service OrderService for (Order) {
            @transition(from: PLACED, to: SHIPPED)
            ship(id) Order
            $outcomes
            @transition(from: [PLACED, SHIPPED], to: [CANCELLED, RETURN_REQUESTED])
            cancelOrder(id) Order
        }
    """)).single()

    private fun edges(diagram: String) = diagram.lines().map { it.trim() }.filter { "-->" in it && "[*]" !in it }

    @Test
    fun aPairThatTheOutcomesLeaveOutIsNotDrawn() {
        val lifecycle = orders("@success(from: PLACED, to: CANCELLED)\n@success(from: SHIPPED, to: RETURN_REQUESTED)")
        assertEquals(listOf("PLACED --> SHIPPED : ship", "PLACED --> CANCELLED : cancelOrder ✓", "SHIPPED --> RETURN_REQUESTED : cancelOrder ✓"), edges(lifecycle.styledMermaid))
        assertEquals(listOf("PLACED --> SHIPPED : ship", "PLACED --> CANCELLED : cancelOrder", "SHIPPED --> RETURN_REQUESTED : cancelOrder"), edges(lifecycle.mermaid))
        assertEquals(emptyList(), lifecycle.problems)
    }

    @Test
    fun theRowOfATargetOrAStartWithNoOutcomeIsStillFaulty() {
        val target = orders("@success(to: CANCELLED)")
        assertEquals(listOf("PLACED --> RETURN_REQUESTED : cancelOrder ⚠", "SHIPPED --> RETURN_REQUESTED : cancelOrder ⚠"), edges(target.styledMermaid).filter { "⚠" in it })
        assertEquals(listOf("cancelOrder: RETURN_REQUESTED has no outcome."), target.problems.map { it.message })
        assertEquals(5, edges(target.mermaid).size)
        val start = orders("@success(from: PLACED, to: CANCELLED)\n@success(from: PLACED, to: RETURN_REQUESTED)")
        assertEquals(listOf("SHIPPED --> CANCELLED : cancelOrder ⚠", "SHIPPED --> RETURN_REQUESTED : cancelOrder ⚠"), edges(start.styledMermaid).filter { "⚠" in it })
        assertEquals(listOf("cancelOrder: no outcome from SHIPPED."), start.problems.map { it.message })
    }
}
