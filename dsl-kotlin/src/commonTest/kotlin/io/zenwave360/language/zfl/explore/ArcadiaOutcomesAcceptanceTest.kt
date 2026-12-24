package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zfl.explore.AcceptanceFixtures.arcadiaZdls
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.explore
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.findings
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.load
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * spec:dsl-kotlin/command-outcomes#co-r9 on Arcadia today: the payments ZDL with `@success`/`@failure` taken from its javadoc
 * (`payments-processing-domain-model.outcomes.zdl`, `orders-checkout-domain-model.outcomes.zdl`) against the same ZDL without them.
 */
class ArcadiaOutcomesAcceptanceTest {
    private val flow = "place-order-flow.experimental.zfl"
    private val withOutcomes = arcadiaZdls + ("PaymentsProcessing" to "payments-processing-domain-model.outcomes.zdl") + ("OrdersCheckout" to "orders-checkout-domain-model.outcomes.zdl")

    /** The payments model goes through AUTHORIZATION_REQUESTED in the same call (spec:dsl-kotlin/flow-explorer#fx-g9). */
    private val steps = Semantics(rowChaining = RowChaining.STEPS)

    private fun key(f: ZflExplorationFinding) = "${f.check} line ${f.line} [${f.subject.orEmpty()}] ${f.message}"
    private fun assumed(e: ZflExploration, kind: String) = e.starts.flatMap { it.steps }.flatMap { it.assumed }.count { it.startsWith("$kind:") }

    @Test
    fun theOutcomesOfThePaymentsZdlAreConsistentAndLackOnlyTheStateItsRowsGoThrough() {
        val loaded = load("arcadia/today", flow, withOutcomes)
        fun problems(system: String) = loaded.zdls.getValue(system).getProblems().map { it["message"] }
        assertEquals(emptyList(), problems("OrdersCheckout"))
        // spec:dsl-kotlin/command-outcomes#co-r6: the state this model saves on the way is where a call ends, and no outcome says so
        assertEquals(listOf("authorizePayment: AUTHORIZATION_REQUESTED has no outcome.", "reauthorizePayment: AUTHORIZATION_REQUESTED from FAILED has no outcome."), problems("PaymentsProcessing"))
    }

    @Test
    fun outcomesRemoveTheOpenBranchesAndTheE5TheyCaused() {
        val plain = explore(load("arcadia/today", flow, arcadiaZdls), steps)
        val declared = explore(load("arcadia/today", flow, withOutcomes), steps)
        // without outcomes, capture and void outcomes are chosen without data; with them, every branch is declared
        assertTrue(assumed(plain, "open") > 0)
        assertEquals(0, assumed(declared, "open"))
        val reauthorize = "E5 line 145 [Payment] reauthorizePayment reached while Payment is RETRY_EXHAUSTED, outside every from: FAILED, AUTHORIZATION_REQUESTED"
        assertTrue(reauthorize in findings(plain).map(::key))
        assertTrue(reauthorize !in findings(declared).map(::key))
        // the Order outcomes declare that confirmOrder leaves a rejected Order CREATED, and the no-ops on CANCELLED: the stuck run and those E5 go,
        // and so does the payment left AUTHORIZED: on a CANCELLED order confirmOrder emits OrderConfirmationRejected, as declared (CO-R10)
        val removed = findings(plain).map(::key).toSet() - findings(declared).map(::key).toSet()
        val added = findings(declared).map(::key).toSet() - findings(plain).map(::key).toSet()
        assertEquals(
            setOf(
                reauthorize,
                "E1 line 281 [] stuck: at rest no end was reached (Order CREATED, StockReservation [RELEASED], Payment RETRY_EXHAUSTED, Fulfillment none)",
                "E3 line 338 [Payment] orderCancelled reached with Payment AUTHORIZED; expected [none, DECLINED, FAILED, RETRY_EXHAUSTED, VOIDED, VOID_FAILED]",
                "E5 line 162 [Order] confirmOrder reached while Order is CANCELLED, outside every from: CREATED",
                "E5 line 301 [Order] cancelOrder reached while Order is CANCELLED, outside every from: CREATED, CONFIRMED",
            ),
            removed,
        )
        // not new: one finding is kept per line and member, and the AUTHORIZED one hid it; the reservation ZDL here declares no outcomes
        assertEquals(setOf("E3 line 338 [Payment] orderCancelled reached with Payment CAPTURED; expected [none, DECLINED, FAILED, RETRY_EXHAUSTED, VOIDED, VOID_FAILED]"), added)
        assertTrue(plain.starts.flatMap { it.atRest }.any { "OrderCancelledNotificationSent" in it.ends && it.members["Payment"] == "CAPTURED" })
    }
}
