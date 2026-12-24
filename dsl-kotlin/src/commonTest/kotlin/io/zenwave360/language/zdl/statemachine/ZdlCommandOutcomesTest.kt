package io.zenwave360.language.zdl.statemachine

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zdl.formatter.ZdlFormatter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** spec:dsl-kotlin/command-outcomes: the union, `@commitOn`, `@success` and `@failure`. */
class ZdlCommandOutcomesTest {

    private fun zdl(methods: String) = """
        @aggregate
        @lifecycle(field: status, initial: AUTHORIZED)
        entity Payment {
            status PaymentStatus
        }

        enum PaymentStatus {
            AUTHORIZED
            CAPTURE_FAILED
            VOIDED
            VOID_FAILED
        }

        input VoidPaymentInput {
            reason String
        }

        output VoidFailed {
            reason String
            retryable Boolean
        }

        event PaymentVoided {
            id String
        }

        event PaymentVoidFailed {
            id String
        }

        event CaptureCompensated {
            id String
        }

        service PaymentService for (Payment) {
$methods
        }
    """.trimIndent()

    private val voidPayment = """
            @commitOn(VoidFailed)
            @success(to: VOIDED, returns: Payment, events: PaymentVoided)
            @success(from: CAPTURE_FAILED, to: VOIDED, returns: Payment, events: [PaymentVoided, CaptureCompensated])
            @failure(to: VOID_FAILED, error: VoidFailed, events: PaymentVoidFailed)
            @failure(error: PaymentNotFound)
            @failure(from: VOIDED, error: AlreadyVoided)
            @transition(from: [AUTHORIZED, CAPTURE_FAILED], to: [VOIDED, VOID_FAILED])
            voidPayment(id, VoidPaymentInput) Payment | VoidFailed | PaymentNotFound | AlreadyVoided withEvents [PaymentVoided | PaymentVoidFailed | CaptureCompensated]
    """

    private fun model(methods: String) = ZdlParser().parseModel(zdl(methods))
    /** Problems, without the FV-R3 reachability warnings of this partial lifecycle. */
    private fun messages(methods: String) = model(methods).getProblems().map { it["message"] }.filterNot { it.toString().contains("cannot be reached") }
    private fun method(methods: String, name: String) =
        ((model(methods)["services"] as Map<*, *>)["PaymentService"] as Map<*, *>).let { (it["methods"] as Map<*, *>)[name] as Map<*, *> }

    @Test
    fun aCompleteMethodHasNoProblemsAndCarriesItsUnionCommitOnAndOutcomes() {
        assertEquals(emptyList(), messages(voidPayment))
        val m = method(voidPayment, "voidPayment")
        assertEquals("Payment", m["returnType"])
        assertEquals(
            listOf(mapOf("name" to "VoidFailed", "output" to true), mapOf("name" to "PaymentNotFound", "output" to false), mapOf("name" to "AlreadyVoided", "output" to false)),
            m["errors"],
        )
        assertEquals(listOf("VoidFailed"), m["commitOn"])
        val outcomes = ZdlCommandOutcomes.outcomesOf(m, "services.PaymentService.methods.voidPayment")
        assertEquals(listOf(true, true, false, false, false), outcomes.map { it.success })
        assertEquals(listOf(null, listOf("CAPTURE_FAILED"), null, null, listOf("VOIDED")), outcomes.map { it.from })
        assertEquals(listOf("PaymentVoided", "CaptureCompensated"), outcomes[1].events)
        assertNull(outcomes[3].to)
    }

    @Test
    fun voidIsNoReturnTypeAndIsOptionalWithoutErrors() {
        val methods = """
            cancel(id) void | NotCancellable
            close(id) void
            archive(id)
        """
        assertEquals(emptyList(), messages(methods))
        assertNull(method(methods, "cancel")["returnType"])
        assertNull(method(methods, "close")["returnType"])
        assertEquals(listOf(mapOf("name" to "NotCancellable", "output" to false)), method(methods, "cancel")["errors"])
        assertEquals(emptyList<Any>(), method(methods, "archive")["errors"])
    }

    @Test
    fun anErrorWithNoReturnTypeDoesNotParse() {
        val problems = ZdlParser().parseModel(zdl("cancel(id) | NotCancellable")).getProblems()
        assertTrue(problems.isNotEmpty())
    }

    @Test
    fun aStandardFieldTypeIsAValidReturnType() {
        assertEquals(emptyList(), messages("count() Long\nexists(id) Boolean"))
    }

    @Test
    fun errorsAreOutputsOrUndeclaredListedOnceAndCommitOnNamesThem() {
        val found = messages("""
            @commitOn(VoidFailed, Missing)
            voidPayment(id) Payment | VoidFailed | VoidFailed | VoidPaymentInput
        """)
        assertTrue("VoidFailed is listed twice" in found, "$found")
        assertTrue(found.any { it.toString().startsWith("VoidPaymentInput is not an output") }, "$found")
        assertTrue("Missing is not an error of this method" in found, "$found")
    }

    @Test
    fun outcomesAreCheckedAgainstTheSignatureTheTransitionAndWithEvents() {
        val found = messages("""
            @success(from: AUTHORIZED, to: VOID_FAILED, returns: VoidPaymentInput, events: PaymentVoided, error: VoidFailed)
            @failure(to: VOIDED, error: Unknown, events: Other)
            @transition(from: [CAPTURE_FAILED], to: [VOIDED, VOID_FAILED])
            voidPayment(id) Payment | VoidFailed withEvents [PaymentVoided | PaymentVoidFailed]
        """)
        listOf(
            "voidPayment: @success has no error; VoidFailed goes in a @failure.",
            "voidPayment: @success from AUTHORIZED to VOID_FAILED is not a pair of its @transition.",
            "voidPayment: returns VoidPaymentInput, but the method returns Payment.",
            "voidPayment: Other is not in withEvents.",
            "voidPayment: Unknown is not an error of the method.",
            "voidPayment: VOIDED is not saved: Unknown rolls back (add it to @commitOn).",
            "voidPayment: event PaymentVoidFailed has no outcome.",
            "voidPayment: error VoidFailed has no outcome.",
        ).forEach { assertTrue(it in found, "missing <$it> in $found") }
    }

    @Test
    fun everyPairOfTheTransitionNeedsAnOutcomeOnceTheMethodHasOne() {
        val found = messages("""
            @success(from: AUTHORIZED, to: VOIDED)
            @transition(from: [AUTHORIZED, CAPTURE_FAILED], to: [VOIDED])
            voidPayment(id) Payment
        """)
        assertEquals(listOf("voidPayment: VOIDED from CAPTURE_FAILED has no outcome."), found)
    }

    @Test
    fun anOutcomeWithNoFromHoldsOnlyWhereARowLeadsToItsTarget() {
        // spec:dsl-kotlin/command-outcomes#co-r6: VOIDED comes from AUTHORIZED only, so the two are of different states
        val apart = messages("""
            @success(to: VOIDED, events: PaymentVoided)
            @success(from: CAPTURE_FAILED, to: VOIDED, events: PaymentVoided)
            @success(to: VOID_FAILED, events: PaymentVoided)
            @transition(from: AUTHORIZED, to: VOIDED)
            @transition(from: CAPTURE_FAILED, to: VOID_FAILED)
            voidPayment(id) Payment withEvents PaymentVoided
        """)
        assertEquals(listOf("voidPayment: @success from CAPTURE_FAILED to VOIDED is not a pair of its @transition."), apart)
        val same = messages("""
            @success(to: VOIDED, events: PaymentVoided)
            @success(from: AUTHORIZED, to: VOIDED, events: PaymentVoided)
            @transition(from: AUTHORIZED, to: VOIDED)
            voidPayment(id) Payment withEvents PaymentVoided
        """)
        assertEquals(listOf("voidPayment: two outcomes with the same from, to and events."), same)
    }

    @Test
    fun aTargetThatAnotherRowLeavesNeedsAnOutcomeToo() {
        // spec:dsl-kotlin/command-outcomes#co-r6: rows do not chain, so VOIDED is where a call ends
        val found = messages("""
            @success(from: VOIDED, to: VOID_FAILED)
            @transition(from: AUTHORIZED, to: VOIDED)
            @transition(from: VOIDED, to: VOID_FAILED)
            voidPayment(id) Payment
        """)
        assertEquals(listOf("voidPayment: VOIDED from AUTHORIZED has no outcome."), found)
    }

    @Test
    fun aMethodWithoutOutcomesGetsNoOutcomeWarnings() {
        assertEquals(emptyList(), messages("""
            @transition(from: [AUTHORIZED, CAPTURE_FAILED], to: [VOIDED, VOID_FAILED])
            voidPayment(id, VoidPaymentInput) Payment | VoidFailed withEvents [PaymentVoided | PaymentVoidFailed]
        """))
    }

    @Test
    fun aRejectionMayNameAStateOutsideEveryRow() {
        assertEquals(emptyList(), messages("""
            @success(to: VOIDED)
            @failure(from: VOIDED, error: AlreadyVoided)
            @transition(from: AUTHORIZED, to: VOIDED)
            voidPayment(id) Payment | AlreadyVoided
        """))
    }

    @Test
    fun twoEqualOutcomesAreAWarning() {
        val found = messages("""
            @success(to: VOIDED)
            @success(to: VOIDED)
            @transition(from: AUTHORIZED, to: VOIDED)
            voidPayment(id) Payment
        """)
        assertEquals(listOf("voidPayment: two outcomes with the same from, to and events."), found)
    }

    @Test
    fun theFormatterKeepsTheUnionOnTheSignatureLine() {
        val text = zdl(voidPayment + "\n            cancel(id) void | NotCancellable\n")
        val formatted = ZdlFormatter().format(text)
        assertEquals(formatted, ZdlFormatter().format(formatted))
        assertTrue(formatted.lines().any { "voidPayment(id, VoidPaymentInput) Payment | VoidFailed | PaymentNotFound | AlreadyVoided withEvents" in it }, formatted)
        assertTrue(formatted.lines().any { it.trim() == "cancel(id) void | NotCancellable" }, formatted)
        assertEquals(model(voidPayment).getProblems().map { it["message"] }, ZdlParser().parseModel(formatted).getProblems().map { it["message"] }.filterNot { "cancel" in it.toString() })
    }
}
