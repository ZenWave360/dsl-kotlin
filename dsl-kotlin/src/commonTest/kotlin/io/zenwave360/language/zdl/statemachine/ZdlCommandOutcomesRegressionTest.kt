package io.zenwave360.language.zdl.statemachine

import io.zenwave360.language.zdl.ZdlParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ZdlCommandOutcomesRegressionTest {

    private fun warnings(method: String): List<String> {
        val model = ZdlParser().parseModel("""
            @aggregate
            @lifecycle(field: status, initial: A)
            entity Doc { status Status }
            enum Status { A, B, C }
            service Docs for (Doc) {
                $method
            }
        """)
        assertTrue(model.getProblems().none { it["severity"] != "WARNING" }, model.getProblems().toString())
        return ZdlCommandOutcomes.warnings(model).map { it["message"].toString() }
    }

    @Test
    fun anOutcomeFromListCanCoverPairsDeclaredInSeparateRows() {
        val found = warnings("""
            @success(from: [A, B], to: C)
            @transition(from: A, to: C)
            @transition(from: B, to: C)
            finish(id) Doc
        """)
        assertEquals(emptyList(), found)
    }

    @Test
    fun overlappingFromListsStillDeclareDuplicateOutcomePairs() {
        val found = warnings("""
            @success(from: [A, B], to: C)
            @success(from: A, to: C)
            @transition(from: [A, B], to: C)
            finish(id) Doc
        """)
        assertTrue(found.any { "two outcomes with the same from, to and events" in it }, found.toString())
    }

    @Test
    fun differentErrorsDoNotHideDuplicateFromToAndEvents() {
        val found = warnings("""
            @commitOn(FirstFailure, SecondFailure)
            @failure(from: A, to: C, error: FirstFailure)
            @failure(from: A, to: C, error: SecondFailure)
            @transition(from: A, to: C)
            finish(id) Doc | FirstFailure | SecondFailure
        """)
        assertTrue(found.any { "two outcomes with the same from, to and events" in it }, found.toString())
    }

    /** The coverage findings of a row `[A, B]` to `[C, D]`, or of [rows], with [outcomes]. */
    private fun coverage(outcomes: String, rows: String = "@transition(from: [A, B], to: [C, D])"): List<String> =
        ZdlCommandOutcomes.warnings(ZdlParser().parseModel("""
            @aggregate
            @lifecycle(field: status, initial: A)
            entity Doc { status Status }
            enum Status { A, B, C, D }
            service Docs for (Doc) {
                $outcomes
                $rows
                finish(id) Doc | Refused
            }
        """)).map { it["message"].toString() }.filter { "no outcome" in it && "error" !in it }

    @Test
    fun outcomesThatSayWhichPairsHappenLeaveOutTheOthers() {
        // spec:dsl-kotlin/command-outcomes#co-r6: every `from` and every `to` has its outcome, so A to D and B to C are left out on purpose
        val model = ZdlParser().parseModel(cancelling)
        assertEquals(emptyList(), ZdlCommandOutcomes.warnings(model).map { it["message"] })
        assertEquals(emptyList(), model.getProblems().map { it["message"] })
        assertEquals(emptyList(), coverage("@success(from: A, to: C)\n@success(from: B, to: D)"))
        assertEquals(emptyList(), coverage("@success(to: C)\n@success(from: B, to: D)"))
    }

    @Test
    fun aTargetWithNoOutcomeIsToldOnceWhateverTheStarts() {
        assertEquals(listOf("finish: D has no outcome."), coverage("@success(to: C)"))
        // one from a state of no row leads to D from nowhere
        assertEquals(listOf("finish: D has no outcome."), coverage("@success(to: C)\n@success(from: D, to: D)"))
        // no outcome at all in the row: its starts have none either, which is the same gap
        assertEquals(listOf("finish: C has no outcome.", "finish: D has no outcome."), coverage("@failure(from: C)"))
    }

    @Test
    fun aStartWithNoOutcomeIsToldOnceWhateverTheTargets() {
        assertEquals(listOf("finish: no outcome from B."), coverage("@success(from: A, to: C)\n@success(from: A, to: D)"))
        // a rejection there leads to no `to` of the row
        assertEquals(listOf("finish: no outcome from B."), coverage("@success(from: A, to: C)\n@success(from: A, to: D)\n@failure(from: B, error: Refused)"))
    }

    @Test
    fun aTargetAndAStartWithNoOutcomeAreTwoGaps() {
        assertEquals(listOf("finish: D has no outcome.", "finish: no outcome from B."), coverage("@success(from: A, to: C)"))
    }

    @Test
    fun eachRowIsCheckedOnItsOwn() {
        val rows = "@transition(from: A, to: C)\n@transition(from: B, to: C)"
        assertEquals(emptyList(), coverage("@success(to: C)", rows))
        // C has an outcome, but not one of the second row
        assertEquals(listOf("finish: C from B has no outcome."), coverage("@success(from: A, to: C)", rows))
        assertEquals(listOf("finish: C has no outcome."), coverage("@success(from: A, to: D)", "@transition(to: C)\n@transition(from: A, to: D)"))
    }

    private val cancelling = """
        @aggregate
        @lifecycle(field: status, initial: PLACED)
        entity Order { status OrderStatus }
        enum OrderStatus { PLACED, SHIPPED, CANCELLED, RETURN_REQUESTED }
        event OrderCancelled { id String }
        event ReturnRequested { id String }
        service OrderService for (Order) {
            @transition(from: PLACED, to: SHIPPED)
            ship(id) Order
            @transition(from: [PLACED, SHIPPED], to: [CANCELLED, RETURN_REQUESTED])
            @success(from: PLACED, to: CANCELLED, events: OrderCancelled)
            @success(from: SHIPPED, to: RETURN_REQUESTED, events: ReturnRequested)
            cancelOrder(id) Order withEvents [OrderCancelled | ReturnRequested]
        }
    """
}
