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
 * (`payments-processing-domain-model.outcomes.zdl`) against the same ZDL without them.
 */
class ArcadiaOutcomesAcceptanceTest {
    private val flow = "place-order-flow.experimental.zfl"
    private val withOutcomes = arcadiaZdls + ("PaymentsProcessing" to "payments-processing-domain-model.outcomes.zdl")

    private fun key(f: ZflExplorationFinding) = "${f.check} line ${f.line} [${f.subject.orEmpty()}] ${f.message}"
    private fun assumed(e: ZflExploration, kind: String) = e.starts.flatMap { it.steps }.flatMap { it.assumed }.count { it.startsWith("$kind:") }

    @Test
    fun theOutcomesOfThePaymentsZdlAreCompleteAndConsistent() {
        val loaded = load("arcadia/today", flow, withOutcomes)
        assertEquals(emptyList(), loaded.zdls.getValue("PaymentsProcessing").getProblems().map { it["message"] })
    }

    @Test
    fun outcomesRemoveTheOpenBranchesAndTheE5TheyCaused() {
        val plain = explore(load("arcadia/today", flow, arcadiaZdls))
        val declared = explore(load("arcadia/today", flow, withOutcomes))
        // without outcomes, capture and void outcomes are chosen without data; with them, every branch is declared
        assertTrue(assumed(plain, "open") > 0)
        assertEquals(0, assumed(declared, "open"))
        val reauthorize = "E5 line 145 [Payment] reauthorizePayment reached while Payment is RETRY_EXHAUSTED, outside every from: FAILED, AUTHORIZATION_REQUESTED"
        assertTrue(reauthorize in findings(plain).map(::key))
        assertTrue(reauthorize !in findings(declared).map(::key))
        // what remains is not about Payment's branches: the same findings, but for one stuck state that the open branches hid
        val removed = findings(plain).map(::key).toSet() - findings(declared).map(::key).toSet()
        val added = findings(declared).map(::key).toSet() - findings(plain).map(::key).toSet()
        assertEquals(2, removed.size, removed.toString())
        assertEquals(listOf("E1 line 275 [] stuck: at rest no end was reached (Order CANCELLED, StockReservation [RELEASED], Payment VOIDED, Fulfillment none)"), added.toList())
    }
}
