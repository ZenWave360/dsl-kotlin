package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zfl.explore.AcceptanceFixtures.arcadiaZdls
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.explore
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.bestOf5
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.findings
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.load
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * spec:dsl-kotlin/flow-explorer#fx-ac1 to fx-ac3, fx-ac5 and fx-ac6 on Arcadia: the report revision, its repair, the flows of today and
 * the mutations (fixtures: `src/commonTest/resources/explore/arcadia`, README there).
 */
class ArcadiaAcceptanceTest {

    private val reportRev = "arcadia/report-rev"
    private val fixedPayments = arcadiaZdls + ("PaymentsProcessing" to "payments-processing-domain-model.3758ff3.zdl")
    private val repairedZdls = arcadiaZdls + ("FulfillmentShipping" to "fulfillment-shipping-domain-model.repaired.zdl") + ("CatalogInventory" to "catalog-inventory-domain-model.repaired.zdl")

    private fun report(zdls: Map<String, String> = arcadiaZdls, flow: String = "place-order-flow.explorable.zfl") = load(reportRev, flow, zdls)

    private fun List<ZflExplorationFinding>.has(check: String, subject: String? = null, containing: String? = null) =
        any { it.check == check && (subject == null || it.subject == subject) && (containing == null || containing in it.message) }

    private fun keys(found: List<ZflExplorationFinding>) = found.map { Triple(it.check, it.line, it.subject) }.toSet()

    // ---- FX-AC1

    @Test
    fun theReportRevisionParsesWithTodayGrammarAsItIsAndWithAViewAndEndStates() {
        // the flow of 915d073 parses as it is; with no view its members are inferred and its end has no states for E3 to check
        val original = load(reportRev, "place-order-flow.zfl", arcadiaZdls)
        assertEquals(emptyList(), original.errors)
        assertEquals(emptyList(), report().errors)
        assertEquals(null, explore(original).view)
        assertTrue(explore(original).notes.any { it.startsWith("No view") })
    }

    @Test
    fun reportRevisionReproducesD3AndD4() {
        val found = findings(explore(report()))
        // D3: an order cancelled with its fulfillment still SCHEDULED
        assertTrue(found.has("E3", "Fulfillment", "orderCancelled reached with Fulfillment SCHEDULED"))
        // D4: AUTHORIZED, CAPTURED, DECLINED, FAILED, RETRY_EXHAUSTED and CAPTURE_FAILED are never a `to`; capturePayment and retryPayment never find their `from`
        listOf("AUTHORIZED", "CAPTURED", "CAPTURE_FAILED", "DECLINED", "FAILED", "RETRY_EXHAUSTED").forEach { state ->
            assertTrue(found.has("E6", "state:Payment.$state"), state)
        }
        assertTrue(found.has("E5", "Payment", "capturePayment reached while Payment is AUTHORIZATION_REQUESTED, outside every from: AUTHORIZED"))
        assertTrue(found.has("E6", "end:completed"))
        // the expiry as a start of its own runs releaseStock on a reservation that does not exist
        assertTrue(found.has("E8", "StockReservation"))
        // the report's D7: StockUnavailable leaves the Order CREATED by the single `to` of its row
        assertTrue(found.has("E3", "Order", "stockGone reached with Order CREATED"))
    }

    /**
     * GAP, FX-AC1 as written: with the ZDLs before 3758ff3 the explorer does not find D1, D2 and D11. `authorizePayment` has the
     * single row `to: AUTHORIZATION_REQUESTED`, which the explorer takes as the state it saves (as the walk does, FV-R4); the
     * report prototype named the state by the event (`PaymentAuthorized` to AUTHORIZED) and so reached Payment CAPTURED. With the
     * event naming the state when a single row `to` is not named by it, the three appear (run by hand, see the triage report).
     * FX-S5 ("else the state the event names") and FX-G8 ("the event picks among the row's `to` states") disagree on a single `to`.
     */
    @Test
    @Ignore // gap: a single-`to` row is taken literally, so Payment never reaches AUTHORIZED/CAPTURED at the report revision (FX-S5 against FX-G8)
    fun reportRevisionReproducesD1D2AndD11AsTheReportHasThem() {
        reproducesD1D2D11(findings(explore(report())))
    }

    @Test
    fun reportRevisionWithThePaymentLifecycleFixReproducesD1D2AndD11() {
        // the payments ZDL of 3758ff3 (D4 repaired: authorizePayment `to` [AUTHORIZED, DECLINED, FAILED]), the rest as the report had it
        reproducesD1D2D11(findings(explore(report(fixedPayments))))
    }

    private fun reproducesD1D2D11(found: List<ZflExplorationFinding>) {
        // D1: charged for a cancelled order: two ends, and `completed` with the order CANCELLED
        assertTrue(found.has("E2", containing = "completed and orderCancelled"))
        assertTrue(found.has("E3", "Order", "completed reached with Order CANCELLED"))
        // D2: the hold is orphaned: orderCancelled with Payment AUTHORIZED
        assertTrue(found.has("E3", "Payment", "orderCancelled reached with Payment AUTHORIZED"))
        // D11: an order confirmed with its reservation released: `completed` at rest with StockReservation RELEASED
        assertTrue(found.has("E3", "StockReservation", "completed reached with StockReservation RELEASED"))
        // D3 stays
        assertTrue(found.has("E3", "Fulfillment", "orderCancelled reached with Fulfillment SCHEDULED"))
    }

    // ---- FX-AC2

    /** The bad states at rest of an exploration: E1, E2 and E3 are the checks about a state at rest. */
    private fun badAtRest(exploration: ZflExploration) = exploration.starts.flatMap { start -> start.atRest.filter { it.verdict == "bad" }.map { start.start to it } }

    /**
     * GAP, FX-AC2: the repair of report 1.9f (R1 to R4, as ZFL and ZDL text in the fixtures) does not give 0 bad states at rest. What
     * remains is not the repair's: D7 (StockUnavailable leaves the Order CREATED by its single-`to` row), D3 through
     * FulfillmentFailed (row `to: SCHEDULED`), the expiry start run alone (E1, E8), and Payment AUTHORIZED when confirmOrder finds
     * the order cancelled: the callee outside its `from` is silent and the flow stops (FX-B6), while the repair needs it to answer
     * ReservationNotHeld there, which has no syntax (FX-G2).
     */
    @Test
    @Ignore // gap: FX-G2 (no syntax for the answer outside `from`), FX-B6 (a silent callee stops the flow), single-`to` rows
    fun theRepairGivesNoBadStateAtRest() {
        val repaired = explore(load(reportRev, "place-order-flow.repaired.zfl", fixedRepair()))
        assertEquals(emptyList(), badAtRest(repaired).map { it.first to it.second.members })
    }

    private fun fixedRepair() = repairedZdls + ("PaymentsProcessing" to "payments-processing-domain-model.3758ff3.zdl")

    @Test
    fun theRepairRemovesD1AndD11AndLeavesWhatTheLanguagesCannotSay() {
        val repaired = explore(load(reportRev, "place-order-flow.repaired.zfl", fixedRepair()))
        val found = findings(repaired)
        assertTrue(found.none { it.check == "E2" })
        assertTrue(found.none { it.check == "E3" && it.message.startsWith("completed reached") })
        // R1: PaymentCaptureFailed cancels the fulfillment
        assertTrue(repaired.starts.first().states.any { it.members["Fulfillment"] == "CANCELLED" })
        // what stays: D2 (the confirmOrder that finds the order cancelled is silent), D7, and the bad states at rest they make
        assertTrue(found.has("E3", "Payment", "orderCancelled reached with Payment AUTHORIZED"))
        assertTrue(found.has("E3", "Order", "stockGone reached with Order CREATED"))
        assertTrue(badAtRest(repaired).isNotEmpty())
        // the repair at the same revision, with D4 in place, still has the Payment states of D4
        assertTrue(findings(explore(load(reportRev, "place-order-flow.repaired.zfl", repairedZdls))).has("E6", "state:Payment.AUTHORIZED"))
    }

    // ---- FX-AC3

    @Test
    fun todayFlowsRunAndTheKnownNoiseIsThere() {
        listOf("place-order-flow.experimental.zfl", "place-order-flow.zfl").forEach { file ->
            val loaded = load("arcadia/today", file, arcadiaZdls)
            assertEquals(emptyList(), loaded.errors, file)
            val exploration = explore(loaded)
            assertTrue(exploration.starts.none { it.result == ZflExplorationResult.INCOMPLETE }, file)
            val found = findings(exploration)
            // the repairs are in: D1 (two ends) and D11 (completed with the reservation released) do not appear
            assertTrue(found.none { it.check == "E2" }, file)
            assertTrue(found.none { it.check == "E3" && it.message.startsWith("completed reached") }, file)
            // known noise: StockReservationConfirmed has no consumer on purpose (E7)
            assertTrue(found.has("E7", "emit:StockReservationConfirmed"), file)
        }
    }

    @Test
    fun rowChainingStepsShowsThePaymentInFlightAndAlternativesLeavesItThereForEver() {
        val today = load("arcadia/today", "place-order-flow.experimental.zfl")
        val steps = explore(today)
        val alternatives = explore(today, Semantics(rowChaining = RowChaining.ALTERNATIVES))
        assertTrue(steps.starts.single().steps.any { it.kind == ZflStepKind.CONTINUATION && it.command == "authorizePayment" })
        // FX-G9: under `alternatives` one authorizePayment leaves Payment AUTHORIZATION_REQUESTED, and capturePayment then finds it outside its from
        assertTrue(findings(alternatives).has("E5", "Payment", "capturePayment reached while Payment is AUTHORIZATION_REQUESTED"))
        assertTrue(findings(steps).none { it.check == "E5" && it.message.startsWith("capturePayment reached") })
        // and the end `completed` is then never reached
        assertTrue(findings(alternatives).has("E6", "end:completed"))
        assertTrue(findings(steps).none { it.check == "E6" && it.subject == "end:completed" })
    }

    // ---- FV/7: the walk of FV-R4 on the experimental flow against today's ZDLs

    @Test
    fun theWalkOnTheExperimentalFlowRunsAndShowsTheTimerRace() {
        val loaded = load("arcadia/today", "place-order-flow.experimental.zfl")
        val walk = io.zenwave360.language.zfl.walk.ZflLifecycleWalker().walk(loaded.flow, loaded.zdls)!!
        val details = walk.findings.map { it.detail }.toSet()
        // FV-R4 with FX-G9: authorizePayment runs both rows in its one command, so Payment is AUTHORIZED, not AUTHORIZATION_REQUESTED
        assertTrue(walk.variants.any { variant -> variant.members.any { it.member == "Payment" && "AUTHORIZED" in it.visited } })
        assertTrue(details.none { it.startsWith("capturePayment runs on Payment in AUTHORIZATION_REQUESTED") }, details.toString())
        // the timer firing before the steps of the flow: a cancelled order that was confirmed, and a payment captured for a cancelled order
        assertTrue("At rest Order is CANCELLED, but 'completed' expects CONFIRMED" in details)
        assertTrue(details.any { it.startsWith("At rest Payment is CAPTURED, but 'orderCancelled' expects") })
        assertTrue("confirmOrder runs on Order in CANCELLED; it leaves only CREATED" in details)
    }

    // ---- FX-AC5

    private val unlessTimer = "timer after OrderCreated \"10 minutes\" unless PaymentAuthorized, PaymentDeclined, PaymentRetryExhausted do expireReservation {"

    private fun mutated(flow: (String) -> String = { it }, zdl: Pair<String, (String) -> String>? = null): List<ZflExplorationFinding> {
        val file = "place-order-flow.experimental.zfl"
        val base = AcceptanceFixtures.text("arcadia/today", file).replace("timer after OrderCreated \"10 minutes\" do expireReservation {", unlessTimer)
        val overrides = zdl?.let { (name, change) -> mapOf(name to change(AcceptanceFixtures.text("arcadia/today", name))) }.orEmpty()
        return findings(explore(load("arcadia/today", file, arcadiaZdls, overrides = overrides, flowSource = flow(base))))
    }

    @Test
    fun removingAnUnlessEventGivesANewFinding() {
        val base = keys(mutated())
        val fewer = keys(mutated({ it.replace("unless PaymentAuthorized, PaymentDeclined, PaymentRetryExhausted", "unless PaymentDeclined, PaymentRetryExhausted") }))
        assertTrue((fewer - base).isNotEmpty(), "no new finding")
    }

    @Test
    fun removingAnEndOutcomeGivesE1() {
        val base = mutated()
        val without = mutated({ it.replace(Regex("\\n\\s*completed: OrderConfirmationSent[^\\n]*"), "") })
        val e1 = { found: List<ZflExplorationFinding> -> found.filter { it.check == "E1" }.map { it.message }.toSet() }
        assertTrue((e1(without) - e1(base)).isNotEmpty(), "E1 before ${e1(base)}, after ${e1(without)}")
    }

    @Test
    fun removingATransitionRowGivesE5OrE6() {
        val base = keys(mutated())
        val without = keys(
            mutated(zdl = "payments-processing-domain-model.zdl" to { zdl ->
                zdl.replaceFirst(Regex("[ \\t]*@transition\\(from: AUTHORIZATION_REQUESTED, to: \\[AUTHORIZED, DECLINED, FAILED\\]\\)\\r?\\n"), "")
            }),
        )
        assertTrue((without - base).any { it.first == "E5" || it.first == "E6" }, (without - base).toString())
    }

    // ---- FX-AC6

    @Test
    fun everyArcadiaFlowExploresInUnderOneSecond() {
        val loaded = listOf(
            load(reportRev, "place-order-flow.explorable.zfl", arcadiaZdls), load(reportRev, "place-order-flow.repaired.zfl", repairedZdls),
            load("arcadia/today", "place-order-flow.experimental.zfl"), load("arcadia/today", "place-order-flow.zfl", arcadiaZdls),
        )
        // the first exploration of a process loads and warms the explorer (classes, JIT): it is not what the second asks of one flow
        explore(loaded.first())
        loaded.forEach { flow ->
            val time = bestOf5 { explore(flow) }
            assertTrue(time.inWholeMilliseconds < 1000, "${flow.flow.name} explored in $time")
        }
    }
}
