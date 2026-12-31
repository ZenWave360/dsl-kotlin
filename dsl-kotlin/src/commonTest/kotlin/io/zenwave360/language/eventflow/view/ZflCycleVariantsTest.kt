package io.zenwave360.language.eventflow.view

import io.zenwave360.language.zfl.ZflParser
import io.zenwave360.language.zfl.semantic.ZflSemanticAnalyzer
import kotlin.test.assertTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** spec:flows/eventflow#ef-r27: a cycle of the flow is one turn and its exit, whatever its number of turns. */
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
        val loop = assertNotNull(cancelled.single().path.loops.firstOrNull())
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
        assertNull(ok.path.loops.firstOrNull())
        assertEquals("sequence:paid:0", ok.variant.id)
        assertEquals("from Pay → ok to paid", ok.variant.title)
        // a single retry then ok is the same variant with no turn: one variant, which keeps the id of the path with a turn (spec:flows/eventflow#ef-r27)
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

    /** Two cycles, one after the other: `first` retried until `next`, then `second` until `done`. */
    private val twoCycles = """
        flow TwoFlow {
            start Go {}
            when Go, Again1 do first {
                service S.Svc
                emits Failed1
            }
            when Failed1 do retry1 {
                service S.Svc
                @outcome(again)
                emits Again1
                @outcome(next)
                emits Next
            }
            when Next, Again2 do second {
                service S.Svc
                emits Failed2
            }
            when Failed2 do retry2 {
                service S.Svc
                @outcome(again)
                emits Again2
                @outcome(done)
                emits Done
            }
            end { done: Done }
        }
    """.trimIndent()

    @Test
    fun everyCycleOfAPathIsDrawnOnce() {
        listOf(2, 3).forEach { visits ->
            val all = variants(twoCycles, visits)
            // whatever the turns of each cycle, one variant
            assertEquals(listOf("from Go → loop retry1 → next → loop retry2 → done to done"), all.map { it.variant.title }, "$visits visits")
            assertEquals(listOf("retry1", "retry2"), all.single().path.loops.map { it.command })
            val labels = all.single().path.drawnMessages.filter { it.loop == null }.map { it.label }
            assertEquals(2, labels.count { it == "Failed1" }, "a turn and its exit: $labels")
            assertEquals(2, labels.count { it == "Failed2" }, "a turn and its exit: $labels")
        }
    }

    @Test
    fun aCycleInsideATurnIsDrawnInsideItsLoop() {
        val nested = """
            flow NestedFlow {
                start Go {}
                when Go, Reopened do open {
                    service S.Svc
                    emits Opened
                }
                when Opened, Retried do charge {
                    service S.Svc
                    @outcome(failed)
                    emits Failed
                    @outcome(charged)
                    emits Charged
                }
                when Failed do retry {
                    service S.Svc
                    emits Retried
                }
                when Charged do close {
                    service S.Svc
                    @outcome(reopen)
                    emits Reopened
                    @outcome(closed)
                    emits Closed
                }
                end { closed: Closed }
            }
        """.trimIndent()
        val all = variants(nested, 4)
        val whole = all.first { variant -> variant.path.loops.any { loop -> loop.turn.any { it.loop != null } } }.path
        val edges = whole.drawnMessages.mapNotNull { message -> message.loop?.let { it to message.label } }
        assertEquals(listOf(SequenceLoopEdge.OPEN, SequenceLoopEdge.OPEN, SequenceLoopEdge.CLOSE, SequenceLoopEdge.CLOSE), edges.map { it.first }.take(4), "$edges")
        // no variant repeats a cycle next to itself
        all.forEach { variant -> assertTrue(variant.path.loops.zipWithNext().none { (a, b) -> a.command == b.command && a.turn == b.turn }, variant.variant.title) }
        assertEquals(all.size, all.map { it.path.drawnMessages }.distinct().size)
    }
}
