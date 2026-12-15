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
}
