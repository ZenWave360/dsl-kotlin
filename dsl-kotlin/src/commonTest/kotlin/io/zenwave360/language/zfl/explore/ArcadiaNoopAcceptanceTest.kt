package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zfl.explore.AcceptanceFixtures.arcadiaZdls
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.describe
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.explore
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.findings
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.load
import kotlin.test.Test
import kotlin.test.assertEquals

/** spec:dsl-kotlin/flow-explorer#fx-ac7: Arcadia migrated to `noop` and `call … returns` (fixtures: `arcadia/noop`, README there). */
class ArcadiaNoopAcceptanceTest {

    @Test
    fun theMigratedFlowHasNoStuckNorWrongEndAndCancelsNoFulfillmentThatDoesNotExist() {
        val loaded = load("arcadia/noop", "place-order-flow.experimental.zfl", arcadiaZdls)
        assertEquals(emptyList(), loaded.errors)
        // its payments model saves AUTHORIZATION_REQUESTED on the way, in the same call: the rows run in steps (spec:dsl-kotlin/flow-explorer#fx-g9)
        val exploration = explore(loaded, Semantics(rowChaining = RowChaining.STEPS))
        val start = exploration.starts.single { it.start == "StartOrderCheckout" }
        assertEquals(emptyList(), start.incomplete)
        assertEquals(emptyList(), start.findings.filter { it.check == "E1" || it.check == "E3" }.map(::describe))
        val cancels = start.steps.filter { it.command == "cancelFulfillment" }
        assertEquals(true, cancels.any { it.noop != null })
        assertEquals(emptyList(), cancels.flatMap { it.found }.filter { it.check == "E8" })
        // triaged by hand: events nobody listens to on purpose, and a state no command of the flow reaches
        assertEquals(setOf("E6", "E7"), findings(exploration).map { it.check }.toSet())
    }

    /** The payments ZDL of the fixture with the row of a call going from where the call finds the payment to its result, and no AUTHORIZATION_REQUESTED on the way. */
    private fun paymentsOfOneRow(): String {
        val file = arcadiaZdls.getValue("PaymentsProcessing")
        val zdl = AcceptanceFixtures.text("arcadia/noop", file).replace("\r\n", "\n")
        val results = "[AUTHORIZED, DECLINED, FAILED]"
        val one = zdl
            .replace("initial: AUTHORIZATION_REQUESTED", "initial: AUTHORIZED")
            .replace("    AUTHORIZATION_REQUESTED(1)\n", "")
            .replace("    @transition(from: AUTHORIZATION_REQUESTED, to: $results)\n", "")
            .replace("to: AUTHORIZATION_REQUESTED)", "to: $results)")
            .replace("from: [AUTHORIZATION_REQUESTED, ", "from: [")
        assertEquals(emptyList(), one.lines().filter { "AUTHORIZATION_REQUESTED" in it && !it.trim().startsWith("*") && "inFlightVisible" !in it })
        return one
    }

    @Test
    fun withAPaymentsModelOfOneRowPerCallTheFlowHasNoBadStateByDefault() {
        // spec:dsl-kotlin/flow-explorer#fx-g9
        val loaded = load("arcadia/noop", "place-order-flow.experimental.zfl", arcadiaZdls, overrides = mapOf(arcadiaZdls.getValue("PaymentsProcessing") to paymentsOfOneRow()))
        assertEquals(emptyList(), loaded.errors)
        assertEquals(emptyList(), loaded.zdls.getValue("PaymentsProcessing").getProblems().map { it["message"] })
        val exploration = explore(loaded)
        assertEquals(emptyMap(), exploration.semantics)
        val start = exploration.starts.single { it.start == "StartOrderCheckout" }
        assertEquals(emptyList(), start.incomplete)
        assertEquals(emptyList(), findings(exploration).filter { it.check !in setOf("E6", "E7") }.map(::describe))
        assertEquals(0, start.atRest.count { it.verdict == "bad" })
        // the payment gets to its end, so the flow is explored past it
        assertEquals(1066 to 56, start.states.size to start.atRest.size)
    }
}
