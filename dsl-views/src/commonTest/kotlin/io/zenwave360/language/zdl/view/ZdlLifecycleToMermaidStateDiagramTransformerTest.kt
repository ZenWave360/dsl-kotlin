package io.zenwave360.language.zdl.view

import io.zenwave360.language.readViewsTestFile
import io.zenwave360.language.zdl.ZdlParser
import kotlin.test.Test
import kotlin.test.assertEquals

class ZdlLifecycleToMermaidStateDiagramTransformerTest {

    private val FM = MermaidLight.FRONT_MATTER

    private fun transform(zdl: String) = ZdlLifecycleToMermaidStateDiagramTransformer().transform(ZdlParser().parseModel(zdl))

    @Test
    fun creationToListFromListMergedLabelsSelfLoopAndTerminals() {
        val zdl = """
            @aggregate
            @lifecycle(field: status, initial: DRAFT)
            entity Doc {
                status DocStatus
            }
            enum DocStatus {
                DRAFT, IMPORTED, REVIEW, APPROVED, REJECTED
            }
            service DocService for (Doc) {
                @transition(to: [DRAFT, IMPORTED])
                create(CreateInput) Doc withEvents DocCreated
                @transition(from: DRAFT, to: REVIEW)
                submit(id) Doc withEvents DocSubmitted
                @transition(from: [REVIEW, DRAFT], to: [APPROVED, REJECTED])
                decide(id, DecideInput) Doc withEvents DocDecided
                @transition(from: REVIEW, to: APPROVED)
                fastApprove(id) Doc withEvents DocDecided
                @transition(from: REJECTED, to: REJECTED)
                retryReject(id) Doc withEvents DocDecided
                getDoc(id) Doc?
            }
        """.trimIndent()

        val expected = FM + """
            stateDiagram-v2
                [*] --> DRAFT : create
                [*] --> IMPORTED : create
                DRAFT --> REVIEW : submit
                REVIEW --> APPROVED : decide, fastApprove
                REVIEW --> REJECTED : decide
                DRAFT --> APPROVED : decide
                DRAFT --> REJECTED : decide
                REJECTED --> REJECTED : retryReject
                IMPORTED --> [*]
                APPROVED --> [*]

        """.trimIndent()

        val lifecycle = transform(zdl).single()
        assertEquals(expected, lifecycle.mermaid)
        assertEquals("Doc", lifecycle.aggregate)
        assertEquals("Field `status`, initial `DRAFT`.", lifecycle.caption)
    }

    @Test
    fun initialStateWithoutCreationEdgeGetsOne() {
        val zdl = """
            @aggregate
            @lifecycle(field: state, initial: OPEN)
            entity Ticket {
                state String
            }
            service TicketService for (Ticket) {
                @transition(from: OPEN, to: CLOSED)
                close(id) Ticket withEvents TicketClosed
            }
        """.trimIndent()

        val expected = FM + """
            stateDiagram-v2
                [*] --> OPEN
                OPEN --> CLOSED : close
                CLOSED --> [*]

        """.trimIndent()
        assertEquals(expected, transform(zdl).single().mermaid)
    }

    @Test
    fun noDiagramWithoutLifecycleOrWithoutTransitions() {
        val zdl = """
            @aggregate
            @lifecycle(field: status, initial: NEW)
            entity A {
                status String
            }
            @aggregate
            entity B {
                status String
            }
            service SB for (B) {
                @transition(to: NEW)
                make(id) B withEvents Made
            }
            service SA for (A) {
                other(id) A withEvents Done
            }
        """.trimIndent()
        assertEquals(emptyList(), transform(zdl))
    }

    @Test
    fun aggregateBlockCommandsContributeTransitions() {
        val zdl = """
            @lifecycle(field: status, initial: NEW)
            entity Job {
                status String
            }
            aggregate JobAggregate(Job) {
                @transition(from: NEW, to: DONE)
                finish(FinishInput) withEvents JobFinished
            }
        """.trimIndent()
        assertEquals(
            FM + "stateDiagram-v2\n    [*] --> NEW\n    NEW --> DONE : finish\n    DONE --> [*]\n",
            transform(zdl).single().mermaid,
        )
    }

    @Test
    fun modulithPaymentsProcessing() {
        val expected = FM + """
            stateDiagram-v2
                [*] --> AUTHORIZATION_REQUESTED : authorizePayment
                FAILED --> AUTHORIZATION_REQUESTED : retryPayment
                AUTHORIZED --> CAPTURED : capturePayment
                AUTHORIZED --> VOIDED : voidPayment
                AUTHORIZATION_REQUESTED --> VOIDED : voidPayment
                FAILED --> VOIDED : voidPayment
                CAPTURED --> [*]
                VOIDED --> [*]

        """.trimIndent()
        val lifecycle = transform(readViewsTestFile("arcadia-editions-modulith/payments-processing-domain-model.zdl")).single()
        assertEquals(expected, lifecycle.mermaid)
        assertEquals("Field `status`, initial `AUTHORIZATION_REQUESTED`.", lifecycle.caption)
    }

    private val arcadiaPayments get() = readViewsTestFile("arcadia-editions-modulith/payments-processing-domain-model-fv5.zdl")

    @Test
    fun styledDiagramOfACleanLifecycleHasNoMarksAndNoProblems() {
        val lifecycle = transform(arcadiaPayments).single()
        // the plain diagram, used by Model Docs, has no styling
        assertEquals(false, lifecycle.mermaid.contains("classDef"))
        assertEquals(emptyList(), lifecycle.problems)
        assertEquals(false, lifecycle.styledMermaid.contains("class "), lifecycle.styledMermaid.substringAfter("classDef faulty"))
        assertEquals(FM + """
            stateDiagram-v2
                classDef unreachable fill:#ffffff,color:#111111,stroke:#888888,stroke-dasharray:5 5
                classDef faulty fill:#ffe5e5,color:#b00020,stroke:#d32f2f,stroke-width:2px
                [*] --> AUTHORIZATION_REQUESTED : authorizePayment
                AUTHORIZATION_REQUESTED --> AUTHORIZED : authorizePayment, reauthorizePayment
                AUTHORIZATION_REQUESTED --> DECLINED : authorizePayment, reauthorizePayment
                AUTHORIZATION_REQUESTED --> FAILED : authorizePayment, reauthorizePayment
                FAILED --> AUTHORIZATION_REQUESTED : reauthorizePayment
                FAILED --> FAILED : retryPayment
                FAILED --> RETRY_EXHAUSTED : retryPayment
                AUTHORIZED --> CAPTURED : capturePayment
                AUTHORIZED --> CAPTURE_FAILED : capturePayment
                AUTHORIZED --> VOIDED : voidPayment
                AUTHORIZED --> VOID_FAILED : voidPayment
                CAPTURE_FAILED --> VOIDED : voidPayment
                CAPTURE_FAILED --> VOID_FAILED : voidPayment
                DECLINED --> [*]
                RETRY_EXHAUSTED --> [*]
                CAPTURED --> [*]
                VOIDED --> [*]
                VOID_FAILED --> [*]

        """.trimIndent(), lifecycle.styledMermaid)
    }

    @Test
    fun styledDiagramDashesUnreachableAndMarksFaultyOnArcadiaPayment() {
        // CAPTURE_FAILED leaves the enum (faulty) and nothing reaches RETRY_EXHAUSTED any more (unreachable)
        val broken = arcadiaPayments.replace(Regex("\\s*CAPTURE_FAILED\\(7\\)"), "").replace("to: [FAILED, RETRY_EXHAUSTED]", "to: FAILED")
        val lifecycle = transform(broken).single()
        assertEquals(
        FM + """
            stateDiagram-v2
                classDef unreachable fill:#ffffff,color:#111111,stroke:#888888,stroke-dasharray:5 5
                classDef faulty fill:#ffe5e5,color:#b00020,stroke:#d32f2f,stroke-width:2px
                state "RETRY_EXHAUSTED" as RETRY_EXHAUSTED
                [*] --> AUTHORIZATION_REQUESTED : authorizePayment
                AUTHORIZATION_REQUESTED --> AUTHORIZED : authorizePayment, reauthorizePayment
                AUTHORIZATION_REQUESTED --> DECLINED : authorizePayment, reauthorizePayment
                AUTHORIZATION_REQUESTED --> FAILED : authorizePayment, reauthorizePayment
                FAILED --> AUTHORIZATION_REQUESTED : reauthorizePayment
                FAILED --> FAILED : retryPayment
                AUTHORIZED --> CAPTURED : capturePayment
                AUTHORIZED --> CAPTURE_FAILED : capturePayment ⚠
                AUTHORIZED --> VOIDED : voidPayment
                AUTHORIZED --> VOID_FAILED : voidPayment
                CAPTURE_FAILED --> VOIDED : voidPayment ⚠
                CAPTURE_FAILED --> VOID_FAILED : voidPayment ⚠
                DECLINED --> [*]
                CAPTURED --> [*]
                VOIDED --> [*]
                VOID_FAILED --> [*]
                class RETRY_EXHAUSTED unreachable
                class CAPTURE_FAILED faulty

        """.trimIndent(), lifecycle.styledMermaid)
        assertEquals(listOf("UNREACHABLE: State RETRY_EXHAUSTED of Payment cannot be reached from AUTHORIZATION_REQUESTED.", "STATE_NOT_IN_ENUM: CAPTURE_FAILED is not a state of Payment (PaymentStatus)."), lifecycle.problems.map { it.check + ": " + it.message })
        // the plain diagram does not change with the problems
        assertEquals(false, lifecycle.mermaid.contains("classDef"))
    }

    @Test
    fun isolatedUnreachableStateIsDeclaredAndDashed() {
        val zdl = """
            @aggregate
            @lifecycle(field: status, initial: OPEN)
            entity Ticket {
                status TicketStatus
            }
            enum TicketStatus {
                OPEN, CLOSED, CANCELLED
            }
            service TicketService for (Ticket) {
                @transition(to: OPEN)
                open(OpenInput) Ticket withEvents TicketOpened
                @transition(from: OPEN, to: CLOSED)
                close(id) Ticket withEvents TicketClosed
            }
        """.trimIndent()
        val lifecycle = transform(zdl).single()
        assertEquals(true, lifecycle.styledMermaid.contains("    state \"CANCELLED\" as CANCELLED\n"), lifecycle.styledMermaid)
        assertEquals(true, lifecycle.styledMermaid.contains("    class CANCELLED unreachable\n"), lifecycle.styledMermaid)
        assertEquals(false, lifecycle.styledMermaid.contains("CANCELLED --> [*]"), lifecycle.styledMermaid)
        assertEquals(listOf("UNREACHABLE"), lifecycle.problems.map { it.check })
    }

    @Test
    fun initialStateWithoutOutgoingTransitionIsDrawnAsTerminal() {
        val zdl = """
            @aggregate
            @lifecycle(field: status, initial: OPEN)
            entity Ticket {
                status TicketStatus
            }
            enum TicketStatus {
                OPEN, CLOSED
            }
            service TicketService for (Ticket) {
                @transition(from: CLOSED, to: CLOSED)
                touch(id) Ticket withEvents TicketTouched
            }
        """.trimIndent()
        val styled = transform(zdl).single().styledMermaid
        assertEquals(true, styled.contains("    [*] --> OPEN\n"), styled)
        assertEquals(true, styled.contains("    OPEN --> [*]\n"), styled)
    }

    /** spec:dsl-kotlin/command-outcomes#co-r11: edges labelled by outcome, a pair left out not drawn, the outcome warnings listed. */
    @Test
    fun styledDiagramLabelsEdgesByOutcome() {
        val zdl = """
            @aggregate
            @lifecycle(field: status, initial: AUTHORIZED)
            entity Payment { status PaymentStatus }
            enum PaymentStatus { AUTHORIZED, CAPTURE_FAILED, VOIDED, VOID_FAILED }
            service PaymentService for (Payment) {
                @transition(from: AUTHORIZED, to: CAPTURE_FAILED)
                capture(id) Payment
                @commitOn(VoidFailed)
                @success(to: VOIDED)
                @failure(from: AUTHORIZED, to: VOID_FAILED, error: VoidFailed)
                @transition(from: [AUTHORIZED, CAPTURE_FAILED], to: [VOIDED, VOID_FAILED])
                voidPayment(id) Payment | VoidFailed
            }
        """.trimIndent()
        val lifecycle = transform(zdl).single()
        val styled = lifecycle.styledMermaid
        assertEquals(true, styled.contains("    AUTHORIZED --> VOIDED : voidPayment ✓\n"), styled)
        assertEquals(true, styled.contains("    AUTHORIZED --> VOID_FAILED : voidPayment ✗ VoidFailed\n"), styled)
        // spec:dsl-kotlin/command-outcomes#co-r6: CAPTURE_FAILED has its outcome and so has VOID_FAILED: the pair is left out
        assertEquals(false, styled.contains("CAPTURE_FAILED --> VOID_FAILED"), styled)
        assertEquals(true, styled.contains("    CAPTURE_FAILED --> VOIDED : voidPayment ✓\n"), styled)
        assertEquals(true, styled.contains("    AUTHORIZED --> CAPTURE_FAILED : capture\n"), styled)
        assertEquals(emptyList(), lifecycle.problems.map { it.message })
    }
}
