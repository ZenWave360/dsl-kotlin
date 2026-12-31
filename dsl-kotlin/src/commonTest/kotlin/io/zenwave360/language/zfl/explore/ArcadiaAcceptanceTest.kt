package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zfl.explore.AcceptanceFixtures.arcadiaZdls
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.explore
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.medianOf5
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
        val exploration = explore(report())
        val found = findings(exploration)
        // D3: an order cancelled with its fulfillment still SCHEDULED, through PaymentCaptureFailed as the report has it
        assertTrue(found.any { it.check == "E3" && it.subject == "Fulfillment" && it.message.startsWith("orderCancelled reached with Fulfillment SCHEDULED") && it.trace.any { step -> step.step.emits.contains("PaymentCaptureFailed") } })
        // D4: AUTHORIZED, CAPTURED and the others are never the `to` of a row, so every one of them is a state the event named (FX-S5), said as an assumption,
        // and the state the row declares, AUTHORIZATION_REQUESTED, is never reached
        val assumed = exploration.starts.flatMap { it.steps }.flatMap { it.assumed }
        assertTrue(assumed.any { it.startsWith("namedByEvent: authorizePayment Payment none→AUTHORIZED") }, assumed.toString())
        assertTrue(assumed.any { it.startsWith("namedByEvent: scheduleFulfillment Fulfillment none→FAILED") }, assumed.toString())
        assertTrue(found.has("E6", "state:Payment.AUTHORIZATION_REQUESTED"))
        // the expiry as a start of its own runs releaseStock on a reservation that does not exist
        assertTrue(found.has("E8", "StockReservation"))
        // the report's D7: StockUnavailable names no state of Order, so the row `to: CREATED` is kept (an assumption), and the order stays CREATED
        assertTrue(found.has("E3", "Order", "stockGone reached with Order CREATED"))
    }

    /** FX-AC1 as written: the ZDLs before 3758ff3, with FX-S5 `rowThenName` (the event names the state a single `to` does not). */
    @Test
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
     * GAP, FX-AC2: the repair of report 1.9f (R1 to R4, as ZFL and ZDL text in the fixtures) does not give 0 bad states at rest, with the
     * explorer reading FX-S5 as written. Four bad states are left, each with its cause (details in the triage report):
     * 1. the expiry start run alone (`ReservationExpired` as a start of its own, all members none): E1, FX-G12;
     * 2. `StockUnavailable` leaves the Order CREATED and the reservation RESERVED: E3 at `stockGone`; the event names no state of Order,
     *    so the row `to: CREATED` is kept. The ZDL of the repair has no `@success` and `@failure`, which would say it (CO-R9);
     * 3. Payment AUTHORIZED when `confirmOrder` finds the order cancelled and releaseStock/expireReservation released the stock first: the
     *    callee outside its `from` does nothing (FX-G2, FX-D14) and the flow stops (FX-B6), while the repair needs it to answer
     *    `ReservationNotHeld`: a `@failure` without `to` declares events, not a response (CO-R10);
     * 4. Payment CAPTURED and Fulfillment SCHEDULED on a cancelled order, `completed` and `orderCancelled` both reached: when that same
     *    call finds a released reservation, confirmOrder goes on to `emits OrderConfirmed` (FX-R15, FX-D15).
     * The ZDLs of the repair declare no outcomes, so in 3 and 4 the callee does nothing. A `@failure(from: RELEASED, …)` on
     * confirmStockReservation and one on confirmOrder from CANCELLED are where they would say it (CO-R10).
     */
    @Test
    @Ignore // gap: the expiry start alone (FX-G12), D7 (CO-R9), the answer outside `from` (FX-B6, CO-R10, FX-D15)
    fun theRepairGivesNoBadStateAtRest() {
        val repaired = explore(load(reportRev, "place-order-flow.repaired.zfl", fixedRepair()))
        assertEquals(emptyList(), badAtRest(repaired).map { it.first to it.second.members })
    }

    private fun fixedRepair() = repairedZdls + ("PaymentsProcessing" to "payments-processing-domain-model.3758ff3.zdl")

    @Test
    fun theRepairRemovesD1AndD11AndLeavesWhatTheLanguagesCannotSay() {
        val repaired = explore(load(reportRev, "place-order-flow.repaired.zfl", fixedRepair()))
        val found = findings(repaired)
        // D1 and D11 are gone, but for the confirmOrder that goes on when its call is rejected (FX-D15)
        assertTrue(brokenRepairs(found).all(::confirmedWithoutStock), "${brokenRepairs(found)}")
        // R1: PaymentCaptureFailed cancels the fulfillment
        assertTrue(repaired.starts.first().states.any { it.members["Fulfillment"] == "CANCELLED" })
        // what stays: D2 (the confirmOrder that finds the order cancelled is silent), D7, and the bad states at rest they make
        assertTrue(found.has("E3", "Payment", "orderCancelled reached with Payment AUTHORIZED"))
        assertTrue(found.has("E3", "Order", "stockGone reached with Order CREATED"))
        assertTrue(badAtRest(repaired).isNotEmpty())
        // what is left, bad state by bad state (see the triage report): the expiry start run alone (E1), D7 twice (E3 stockGone), Payment AUTHORIZED (E3 orderCancelled)
        val bad = badAtRest(repaired).map { it.second }
        assertTrue(bad.any { it.members["Order"] == "none" && it.members["Payment"] == "none" && it.ends.isEmpty() })
        assertTrue(bad.any { it.ends.contains("StockUnavailableNotificationSent") && it.members["Order"] == "CREATED" })
        assertTrue(bad.any { it.members["Payment"] == "AUTHORIZED" && it.members["Order"] == "CANCELLED" })
    }

    /** The findings the repairs took away: two ends (D1) and `completed` with a wrong state (D11). */
    private fun brokenRepairs(found: List<ZflExplorationFinding>) = found.filter { it.check == "E2" || (it.check == "E3" && it.message.startsWith("completed reached")) }

    /**
     * spec:dsl-kotlin/flow-explorer#fx-r15 (FX-D15): confirmStockReservation is rejected on a released reservation and answers nothing, so
     * confirmOrder goes on to `emits OrderConfirmed`; the flow has no `call … returns StockReservation` with a condition to stop it.
     */
    private fun confirmedWithoutStock(finding: ZflExplorationFinding) = finding.trace.any { (_, step) ->
        step.command == "confirmOrder" && "OrderConfirmed" in step.emits && step.assumed.any { "confirmStockReservation on" in it }
    }

    /**
     * The payments model of `arcadia/today` saves AUTHORIZATION_REQUESTED in one row and the result in another of the same call, as the rule was until
     * FX-D17 (spec:dsl-kotlin/flow-explorer#fx-g9). What is checked on the flow with that model asks for the rows to run in steps.
     */
    private val modelledAsChain = Semantics(rowChaining = RowChaining.STEPS)

    // ---- FX-AC3

    @Test
    fun todayFlowsRunAndTheKnownNoiseIsThere() {
        listOf("place-order-flow.experimental.zfl", "place-order-flow.zfl").forEach { file ->
            val loaded = load("arcadia/today", file, arcadiaZdls)
            assertEquals(emptyList(), loaded.errors, file)
            val exploration = explore(loaded)
            assertTrue(exploration.starts.none { it.result == ZflExplorationResult.INCOMPLETE }, file)
            val found = findings(exploration)
            // the repairs are in: D1 (two ends) and D11 (completed with the reservation released) only appear where confirmOrder goes on
            // after a rejected call
            assertTrue(brokenRepairs(found).all(::confirmedWithoutStock), "$file ${brokenRepairs(found)}")
            // known noise: StockReservationConfirmed has no consumer on purpose (E7)
            assertTrue(found.has("E7", "emit:StockReservationConfirmed"), file)
        }
    }

    @Test
    fun withRowChainingStepsThePaymentIsInFlightAndByDefaultACallOfAuthorizePaymentTakesItsFirstRow() {
        val today = load("arcadia/today", "place-order-flow.experimental.zfl")
        val steps = explore(today, modelledAsChain)
        val alternatives = explore(today)
        // FX-G9: authorizePayment saves AUTHORIZATION_REQUESTED, and in a later step its outcome
        assertTrue(steps.starts.single().steps.any { it.kind == ZflStepKind.CONTINUATION && it.command == "authorizePayment" })
        assertTrue(steps.starts.single().states.any { it.members["Payment"] == "AUTHORIZATION_REQUESTED" && it.continuations.isNotEmpty() })
        assertTrue(alternatives.starts.single().steps.none { it.kind == ZflStepKind.CONTINUATION })
        // one call takes one row: the payment stays in AUTHORIZATION_REQUESTED, and nothing takes the second row nor names the states it leads to
        assertTrue(findings(alternatives).has("E6", containing = "authorizePayment from AUTHORIZATION_REQUESTED"))
        assertTrue(findings(steps).none { it.check == "E6" && it.subject!!.startsWith("row:") })
        assertTrue(findings(alternatives).has("E6", "state:Payment.AUTHORIZED"))
        assertTrue(alternatives.starts.single().states.any { it.members["Payment"] == "AUTHORIZATION_REQUESTED" })
        assertTrue(findings(steps).none { it.check == "E6" && it.subject == "state:Payment.AUTHORIZATION_REQUESTED" })
    }

    // ---- FV/7: the walk of FV-R4 on the experimental flow against today's ZDLs

    @Test
    fun theWalkOnTheExperimentalFlowRunsAndShowsTheTimerRace() {
        val loaded = load("arcadia/today", "place-order-flow.experimental.zfl")
        val walk = io.zenwave360.language.zfl.walk.ZflLifecycleWalker().walk(loaded.flow, loaded.zdls)!!
        val details = walk.findings.map { it.detail }.toSet()
        // FV-R4 with FX-G9: a call of authorizePayment takes its first row only, so Payment is AUTHORIZATION_REQUESTED, which this model means as a step on the way
        val taken = walk.variants.flatMap { it.members }.filter { it.member == "Payment" }.flatMap { it.transitions }.filter { it.command == "authorizePayment" }
        assertEquals(setOf("none" to "AUTHORIZATION_REQUESTED"), taken.map { it.from to it.to }.toSet())
        assertTrue("capturePayment runs on Payment in AUTHORIZATION_REQUESTED; it leaves only AUTHORIZED" in details, details.toString())
        // the timer firing before the steps of the flow: a cancelled order that was confirmed, and a payment left
        // requested for a cancelled order, as confirmOrder does nothing on it: these ZDLs declare no outcomes
        assertTrue("At rest Order is CANCELLED, but 'completed' expects CONFIRMED" in details)
        assertTrue(details.any { it.startsWith("At rest Payment is AUTHORIZATION_REQUESTED, but 'orderCancelled' expects") }, "$details")
        assertTrue("confirmOrder runs on Order in CANCELLED; it leaves only CREATED" in details)
    }

    // ---- FX-AC5

    private val unlessTimer = "timer after OrderCreated \"10 minutes\" unless PaymentAuthorized, PaymentDeclined, PaymentRetryExhausted do expireReservation {"

    private fun mutated(flow: (String) -> String = { it }, zdl: Pair<String, (String) -> String>? = null, semantics: Semantics = modelledAsChain): List<ZflExplorationFinding> {
        val file = "place-order-flow.experimental.zfl"
        val base = AcceptanceFixtures.text("arcadia/today", file).replace("timer after OrderCreated \"10 minutes\" do expireReservation {", unlessTimer)
        val overrides = zdl?.let { (name, change) -> mapOf(name to change(AcceptanceFixtures.text("arcadia/today", name))) }.orEmpty()
        return findings(explore(load("arcadia/today", file, arcadiaZdls, overrides = overrides, flowSource = flow(base)), semantics))
    }

    @Test
    fun removingAnUnlessEventGivesANewFinding() {
        val remove = { flow: String -> flow.replace("unless PaymentAuthorized, PaymentDeclined, PaymentRetryExhausted", "unless PaymentDeclined, PaymentRetryExhausted") }
        assertTrue((keys(mutated(remove)) - keys(mutated())).isNotEmpty(), "no new finding")
        // with the race of FX-R16 an `unless` is an optimisation: what removing one shows was found already
        val race = modelledAsChain.copy(unlessRace = true)
        assertEquals(emptySet(), keys(mutated(remove, semantics = race)) - keys(mutated(semantics = race)))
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
                // the first row of reauthorizePayment (from FAILED): it then leaves only AUTHORIZATION_REQUESTED
                zdl.replaceFirst(Regex("[ \\t]*@transition\\(from: FAILED, to: AUTHORIZATION_REQUESTED\\)\\r?\\n"), "")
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
            val time = medianOf5 { explore(flow) }
            assertTrue(time.inWholeMilliseconds < 1000, "${flow.flow.name} explored in $time")
        }
    }
}
