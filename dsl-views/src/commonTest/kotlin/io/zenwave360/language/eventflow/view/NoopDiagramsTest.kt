package io.zenwave360.language.eventflow.view

import io.zenwave360.language.zfl.ZflParser
import io.zenwave360.language.zfl.semantic.ZflSemanticAnalyzer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** spec:dsl-kotlin/zfl-language#zfl-x5, zfl-x6: Mermaid draws a `noop` exit and labels a call with what it returns. */
class NoopDiagramsTest {

    private val zfl = """
        systems {
            Catalog { service InventoryService { commands: expireReservation, getPayment } }
        }

        flow F {
            view OrderView by Order.id { Order StockReservation[].orderId Payment.orderId }
            start OrderCreated { }
            timer after OrderCreated "10 minutes" do expireReservation {
                on { StockReservation: not RESERVED } noop("late fire")
                service Catalog.InventoryService
                call getPayment returns Payment
                on { Payment: not none } noop("payment owns the end")
                emits StockReleased
            }
            do getPayment {
                service Catalog.InventoryService
            }
            end {
                completed: StockReleased
            }
        }
    """.trimIndent()

    private val diagrams = ZflToMermaidDiagramsTransformer().transform(ZflSemanticAnalyzer().analyze(ZflParser().parseModel(zfl)))

    @Test
    fun theFlowchartDrawsEachNoopExitWithItsConditionAndReason() {
        val lines = diagrams.flowchart.lines().map { it.trim() }
        assertTrue("""noop_expireReservation_1(["noop: late fire"])""" in lines, diagrams.flowchart)
        assertTrue("""noop_expireReservation_2(["noop: payment owns the end"])""" in lines, diagrams.flowchart)
        assertTrue("""action_expireReservation -.->|"StockReservation: not RESERVED"| noop_expireReservation_1""" in lines, diagrams.flowchart)
        assertTrue("""action_expireReservation -.->|"Payment: not none"| noop_expireReservation_2""" in lines, diagrams.flowchart)
        assertTrue("class noop_expireReservation_1 noop" in lines, diagrams.flowchart)
        assertTrue(lines.any { it.startsWith("classDef noop ") }, diagrams.flowchart)
    }

    @Test
    fun theFlowchartLabelsTheCallWithWhatItReturns() {
        val lines = diagrams.flowchart.lines().map { it.trim() }
        assertTrue("action_expireReservation -->|returns Payment| action_getPayment" in lines, diagrams.flowchart)
    }

    @Test
    fun aFlowWithoutNoopDrawsNoNoopClass() {
        val plain = zfl.lines().filterNot { "noop" in it || "returns" in it }.joinToString("\n").replace("call getPayment", "")
        val flowchart = ZflToMermaidDiagramsTransformer().transform(ZflSemanticAnalyzer().analyze(ZflParser().parseModel(plain))).flowchart
        assertTrue("noop" !in flowchart, flowchart)
    }

    @Test
    fun theSequenceNotesTheNoopAndLabelsTheCallArrowAndGoesOn() {
        val sequence = diagrams.sequences.single()
        assertEquals("completed", sequence.endOutcome)
        val lines = sequence.mermaid.lines().map { it.trim() }
        assertTrue("Note over InventoryService: noop when StockReservation: not RESERVED (late fire)" in lines, sequence.mermaid)
        assertTrue("InventoryService->>InventoryService: getPayment returns Payment" in lines, sequence.mermaid)
        assertTrue("Note over InventoryService: noop when Payment: not none (payment owns the end)" in lines, sequence.mermaid)
        // the call answers data, not an event: the caller goes on and ends with its own event
        assertTrue(lines.indexOf("InventoryService->>InventoryService: getPayment returns Payment") <
            lines.indexOf("Note over InventoryService: noop when Payment: not none (payment owns the end)"), sequence.mermaid)
        assertTrue(lines.last().startsWith("Note over") && "end completed" in lines.last(), sequence.mermaid)
    }

    @Test
    fun aNoopInACalledCommandAnswersNothingAndTheCallerGoesOn() {
        // spec:dsl-kotlin/zfl-language#zfl-x5 (owner 2026-12-21): no `on` of the caller fires, the caller continues
        val noopInCallee = """
            systems { S { service Svc { commands: caller, callee } } }
            flow F {
                start Go { }
                when Go do caller {
                    service S.Svc
                    call callee
                    emits Done
                }
                do callee {
                    service S.Svc
                    on rules(r) noop("nothing to do")
                }
                rules { r "text" }
                end { completed: Done }
            }
        """.trimIndent()
        val sequence = ZflToMermaidDiagramsTransformer()
            .transform(ZflSemanticAnalyzer().analyze(ZflParser().parseModel(noopInCallee))).sequences.single()
        assertTrue(sequence.mermaid.lines().any { it.trim() == "Note over Svc: noop when rules(r) (nothing to do)" }, sequence.mermaid)
        assertTrue("Done" in sequence.mermaid, sequence.mermaid)
    }

    @Test
    fun theFlowchartDrawsTheNoopOfAnOnLineWithTheAnswerThatLeadsToIt() {
        val handled = """
            flow F {
                start Go { }
                when Go do find {
                    service S.Svc
                    call query
                    on Lost noop("down")
                    emits Done
                }
                do query {
                    service S.Svc
                    response Lost
                }
                end { done: Done }
            }
        """.trimIndent()
        val lines = ZflToMermaidDiagramsTransformer().transform(ZflSemanticAnalyzer().analyze(ZflParser().parseModel(handled))).flowchart.lines().map { it.trim() }
        assertTrue("""noop_find_1(["noop: down"])""" in lines, "$lines")
        assertTrue("""action_find -.->|"Lost"| noop_find_1""" in lines, "$lines")
    }
}
