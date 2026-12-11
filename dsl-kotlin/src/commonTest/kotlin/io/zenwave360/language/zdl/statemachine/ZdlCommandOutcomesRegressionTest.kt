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
}
