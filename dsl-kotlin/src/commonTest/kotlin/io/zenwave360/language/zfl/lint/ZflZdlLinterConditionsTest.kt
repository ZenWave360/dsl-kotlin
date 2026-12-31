package io.zenwave360.language.zfl.lint

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.semantic.Severity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** spec:dsl-kotlin/zfl-language#zfl-x5, zfl-x6: the cross-file checks of state conditions and `returns`. */
class ZflZdlLinterConditionsTest {

    private val inventoryZdl = """
        @aggregate
        @lifecycle(field: status, initial: RESERVED)
        entity StockReservation {
            orderId String
            status ReservationStatus
        }

        enum ReservationStatus {
            RESERVED
            RELEASED
        }

        @aggregate
        entity Plain {
            orderId String
        }

        input ExpireInput {
            orderId String
        }

        service InventoryService for (StockReservation) {
            @transition(from: RESERVED, to: RELEASED)
            expireReservation(ExpireInput) StockReservation withEvents StockReleased
        }

        event StockReleased {
            orderId String
        }
    """

    private val paymentsZdl = """
        @aggregate
        @lifecycle(field: status, initial: PENDING)
        entity Payment {
            orderId String
            status PaymentStatus
        }

        enum PaymentStatus {
            PENDING
            CAPTURED
        }

        input QueryInput {
            orderId String
        }

        service PaymentsService for (Payment) {
            getPayment(QueryInput) Payment?
            getPayments(QueryInput) Payment[]
            getNothing(QueryInput)
            getStock(QueryInput) StockReservation?
        }
    """

    private fun flow(body: String, view: String = "view V by StockReservation.orderId { StockReservation Payment.orderId Plain.orderId }") = """
        systems {
            Inventory { service InventoryService { commands: expireReservation } }
            Payments { service PaymentsService { commands: getPayment, getPayments, getNothing, getStock } }
        }

        flow F {
            $view
            start OrderCreated { }
            when OrderCreated do expireReservation {
                $body
            }
            do getPayment { service Payments.PaymentsService  response Found }
            do getPayments { service Payments.PaymentsService  response Found }
            do getNothing { service Payments.PaymentsService  response Found }
            do getStock { service Payments.PaymentsService  response Found }
            end { completed: StockReleased }
        }
    """.trimIndent()

    private fun lint(zfl: String, paymentsZdl: String = this.paymentsZdl, severity: Severity = Severity.WARNING): List<String> {
        val zdls = mapOf("Inventory" to ZdlParser().parseModel(inventoryZdl), "Payments" to ZdlParser().parseModel(paymentsZdl))
        val result = ZflLinter().lint(zfl, "flow.zfl")
        assertEquals(emptyList(), result.diagnostics.filter { it.severity == Severity.ERROR }.map { it.message })
        return ZflZdlLinter().lint(result.model, zdls).filter { it.severity == severity }.map { it.message }
    }

    private fun conditions(messages: List<String>) = messages.filter { "conditions on" in it || "returns" in it }

    @Test
    fun aCleanFlowWarnsOfNothing() {
        val messages = lint(flow("""
            on { StockReservation: not RELEASED } noop("late")
            service Inventory.InventoryService
            call getPayment returns Payment
            on { Payment: [PENDING, none] } noop
            emits StockReleased
        """.trimIndent()))
        assertEquals(emptyList(), conditions(messages))
    }

    @Test
    fun aStateOutsideTheLifecycleIsAWarning() {
        val messages = lint(flow("""
            on { StockReservation: GONE } noop
            service Inventory.InventoryService
            emits StockReleased
        """.trimIndent()))
        assertTrue(
            "'expireReservation' conditions on 'StockReservation' being GONE, which is not a state of its lifecycle (RESERVED, RELEASED)." in messages,
            messages.toString(),
        )
    }

    @Test
    fun anAggregateWithoutLifecycleHasNoStates() {
        val messages = lint(flow("""
            on { Plain: CREATED } noop
            service Inventory.InventoryService
            emits StockReleased
        """.trimIndent()))
        assertTrue("'expireReservation' conditions on 'Plain' being CREATED, but 'Plain' has no @lifecycle." in conditions(messages) + messages, messages.toString())
        // nor can it be told whether it is there (spec:dsl-kotlin/flow-explorer#fx-r15)
        val none = lint(flow("""
            on { Plain: not none } noop
            service Inventory.InventoryService
            emits StockReleased
        """.trimIndent()))
        assertTrue("'expireReservation' conditions on 'Plain' being none, but 'Plain' has no @lifecycle." in none, none.toString())
    }

    @Test
    fun aMemberOfAnotherBoundedContextNeedsACallThatReturnsIt() {
        val without = lint(flow("""
            on { Payment: CAPTURED } noop
            service Inventory.InventoryService
            emits StockReleased
        """.trimIndent()))
        assertTrue(
            "'expireReservation' conditions on 'Payment', which is not in the bounded context of 'Inventory': add 'call … returns Payment' before it." in without,
            without.toString(),
        )
        // the call must come before the condition
        val after = lint(flow("""
            service Inventory.InventoryService
            on { Payment: CAPTURED } noop
            call getPayment returns Payment
            emits StockReleased
        """.trimIndent()))
        assertTrue(after.any { "bounded context of 'Inventory'" in it }, after.toString())
        val before = lint(flow("""
            service Inventory.InventoryService
            call getPayment returns Payment
            on { Payment: CAPTURED } noop
            emits StockReleased
        """.trimIndent()))
        assertTrue(before.none { "bounded context" in it }, before.toString())
    }

    @Test
    fun aDeclaredFailureThatNoOnHandlesIsAnInformation() {
        val failing = paymentsZdl.replace("getPayment(QueryInput) Payment?", "getPayment(QueryInput) Payment? | PaymentNotFound | PaymentLookupFailed")
        fun failures(lines: String, severity: Severity = Severity.INFO) =
            lint(flow("service Inventory.InventoryService\n$lines\nemits StockReleased").replace("do getPayment { service Payments.PaymentsService  response Found }", "do getPayment { service Payments.PaymentsService\nresponse PaymentNotFound\nresponse PaymentLookupFailed }"), failing, severity).filter { "may fail" in it }
        val call = "call getPayment returns Payment"
        assertEquals(listOf("'expireReservation' calls 'getPayment', which may fail: PaymentNotFound, PaymentLookupFailed, and no 'on' of the call handles it."), failures(call))
        assertEquals(listOf("'expireReservation' calls 'getPayment', which may fail: PaymentLookupFailed, and no 'on' of the call handles it."), failures("$call\non PaymentNotFound noop"))
        assertEquals(emptyList(), failures("$call\non PaymentNotFound noop\non PaymentLookupFailed noop"))
        assertEquals(emptyList(), failures(call, Severity.WARNING))
    }

    @Test
    fun returnsMustMatchWhatTheZdlMethodReturns() {
        val messages = lint(flow("""
            service Inventory.InventoryService
            call getPayment returns StockReservation
            call getPayments returns Payment
            call getNothing returns Payment
            call getStock returns StockReservation
            emits StockReleased
        """.trimIndent()).replace("  response Found", ""))
        assertTrue("Call 'getPayment' returns 'StockReservation', but its ZDL method returns 'Payment'." in messages, messages.toString())
        assertTrue("Call 'getPayments' returns 'Payment', but its ZDL method returns a list of them." in messages, messages.toString())
        assertTrue("Call 'getNothing' returns 'Payment', but its ZDL method returns nothing." in messages, messages.toString())
        assertTrue(messages.none { "'getStock'" in it }, messages.toString())
    }

    @Test
    fun theMethodOfACallIsTheOneOfItsServiceAndNoOtherSystem() {
        // three services have a getPayment: another of the same system, declared first, and one of another system
        val payments = paymentsZdl.replace("service PaymentsService", "service AuditService for (Payment) {\n getPayment(QueryInput) Payment? | AuditFailed\n }\n service PaymentsService")
            .replace("getPayment(QueryInput) Payment?\n            getPayments", "getPayment(QueryInput) Payment? | PaymentLookupFailed\n            getPayments")
        fun found(payments: String) = lint(flow("service Inventory.InventoryService\ncall getPayment returns Payment\nemits StockReleased"), payments, Severity.INFO).filter { "may fail" in it }
        assertEquals(listOf("'expireReservation' calls 'getPayment', which may fail: PaymentLookupFailed, and no 'on' of the call handles it."), found(payments))
        // its own service does not have it: nothing is said of the method of another one
        assertEquals(emptyList(), found(payments.replace("getPayment(QueryInput) Payment? | PaymentLookupFailed", "")))
    }

    @Test
    fun theMethodOfACallIsNotLookedForInAnotherSystem() {
        val inventory = inventoryZdl.replace("service InventoryService", "service LookupService for (StockReservation) {\n getPayment(ExpireInput) StockReservation? | StockLookupFailed\n }\n service InventoryService")
        val zdls = mapOf("Inventory" to ZdlParser().parseModel(inventory), "Payments" to ZdlParser().parseModel(paymentsZdl.replace("getPayment(QueryInput) Payment?", "")))
        val model = ZflLinter().lint(flow("service Inventory.InventoryService\ncall getPayment returns Payment\nemits StockReleased"), "flow.zfl").model
        assertEquals(emptyList(), ZflZdlLinter().lint(model, zdls).map { it.message }.filter { "getPayment'" in it && ("may fail" in it || "returns" in it) })
    }
}
