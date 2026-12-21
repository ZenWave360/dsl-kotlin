package io.zenwave360.language.eventflow.view

import io.zenwave360.language.zfl.ZflParser
import io.zenwave360.language.zfl.semantic.ZflSemanticAnalyzer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** spec:flows/eventflow#ef-r26: a cycle of the flow is one turn and its exit, whatever its number of turns. */
class ZflCycleVariantsTest {

    private val retry = """
        flow PayFlow {
            start Pay {}
            when Pay do authorize {
                service Payments.PaymentService
                @outcome(ok)
                emits Authorized
                @failure @outcome(failed)
                emits Failed
            }
            when Failed do retry {
                service Payments.PaymentService
                @outcome(again)
                emits Retried
                @outcome(spent)
                emits Exhausted
            }
            when Retried do reauthorize {
                service Payments.PaymentService
                @outcome(ok)
                emits Authorized
                @failure @outcome(failed)
                emits Failed
            }
            end {
                paid: Authorized
                cancelled: Exhausted
            }
        }
    """.trimIndent()

    private fun variants(zfl: String, visits: Int = 2) = zflFlowVariants(ZflSemanticAnalyzer().analyze(ZflParser().parseModel(zfl)).flows.single(), visits)

    @Test
    fun theTurnsOfACycleAreOneVariantNamedOnce() {
        val all = variants(retry)
        val cancelled = all.filter { it.variant.outcome == "cancelled" }
        assertEquals(listOf("from Pay → failed → loop retry → spent to cancelled"), cancelled.map { it.variant.title })
        assertEquals(listOf("Pay", "failed", "loop retry", "spent"), cancelled.single().variant.steps)
        val loop = assertNotNull(cancelled.single().path.loop)
        assertEquals("retry", loop.command)
        assertEquals(1, loop.turns)
        // the path keeps every turn, for the walk
        assertEquals(listOf("authorize", "retry", "reauthorize", "retry"), cancelled.single().path.runs.map { it.command })
    }

    @Test
    fun moreTurnsAreTheSameVariant() {
        val cancelled = variants(retry, visits = 3).filter { it.variant.outcome == "cancelled" }
        assertEquals(listOf("from Pay → failed → loop retry → spent to cancelled"), cancelled.map { it.variant.title })
    }

    @Test
    fun aVariantWithoutACycleKeepsItsPathAndItsId() {
        val all = variants(retry)
        val ok = all.first { it.variant.outcome == "paid" }
        assertNull(ok.path.loop)
        assertEquals("sequence:paid:0", ok.variant.id)
        assertEquals("from Pay → ok to paid", ok.variant.title)
        // a single retry then ok is the same variant with no turn: one variant, which keeps the id of the path with a turn (spec:flows/eventflow#ef-r26)
        val looped = all.single { it.variant.title == "from Pay → failed → loop retry → again → ok to paid" }
        assertEquals("sequence:paid:2", looped.variant.id)
        assertEquals(listOf("sequence:paid:0", "sequence:paid:2", "sequence:cancelled:4"), all.map { it.variant.id })
    }

    @Test
    fun theLoopIsDrawnOnceAndTheExitFollows() {
        val path = variants(retry).single { it.variant.outcome == "cancelled" }.path
        val drawn = path.drawnMessages
        val open = drawn.indexOfFirst { it.loop == SequenceLoopEdge.OPEN }
        val close = drawn.indexOfFirst { it.loop == SequenceLoopEdge.CLOSE }
        assertEquals("retry", drawn[open].label)
        assertEquals(listOf("Failed", "retry", "Retried", "reauthorize"), drawn.subList(open + 1, close).map { it.label })
        assertEquals(listOf("Failed", "retry"), drawn.subList(close + 1, close + 3).map { it.label })
    }
}
