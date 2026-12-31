package io.zenwave360.language.zfl.semantic

import io.zenwave360.language.zfl.ZflParser
import io.zenwave360.language.zfl.lint.ZflLinter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** spec:dsl-kotlin/zfl-language#zfl-x5, zfl-x6, zfl-x7: `noop`, `on { … }`, `on rules(x)` and `call … returns`. */
class ZflNoopConditionTest {

    private fun flow(body: String, extra: String = "", view: String = "view OrderView by Order.id { Order StockReservation[].orderId Payment.orderId }") = """
        systems {
            Catalog { service InventoryService { commands: expireReservation, getPayment } }
        }

        flow F {
            $view
            rules (Order) {
                minimumAmount "An order total must be at least 10 EUR"
                stock-first "Stock first"
            }
            start OrderCreated { }
            timer after OrderCreated "10 minutes" do expireReservation {
                $body
            }
            do getPayment {
                service Catalog.InventoryService
                response PaymentFound
            }
            $extra
            end {
                completed: StockReleased
            }
        }
    """.trimIndent()

    private val specExample = """
        on { StockReservation: not RESERVED } noop("late fire")
        service Catalog.InventoryService
        call getPayment returns Payment
        on { Payment: not none } noop("payment owns the end")
        emits StockReleased
    """.trimIndent()

    private fun lint(zfl: String) = ZflLinter().lint(zfl)

    private fun steps(zfl: String): List<ZflActionStep> =
        lint(zfl).model.flows.single().commands.single { it.name == "expireReservation" }.occurrences.single().steps

    @Test
    fun theExampleOfZflX5ParsesWithoutProblems() {
        val zfl = flow(specExample)
        assertEquals(emptyList(), ZflParser().parseModel(zfl).getProblems())
        assertEquals(emptyList(), lint(zfl).diagnostics.filter { it.severity == Severity.ERROR })
    }

    @Test
    fun noopWithAStateConditionIsAStepWithItsReasonAndMembers() {
        val noop = steps(flow(specExample)).filterIsInstance<ZflNoopStep>().first()
        assertEquals("late fire", noop.reason)
        val state = noop.condition!!.states.single()
        assertEquals(ZflStateCondition("StockReservation", listOf("RESERVED"), not = true, sourceRef = state.sourceRef), state)
        assertNull(noop.condition!!.rule)
    }

    @Test
    fun theLinesKeepTheirOrderAndCallReturnsAMember() {
        val steps = steps(flow(specExample))
        assertEquals(listOf("noop", "service", "call", "noop", "signal"), steps.map {
            when (it) { is ZflNoopStep -> "noop"; is ZflServiceStep -> "service"; is ZflCallStep -> "call"; is ZflSignalStep -> "signal" }
        })
        val call = steps.filterIsInstance<ZflCallStep>().single()
        assertEquals("Payment", call.returns)
        assertNotNull(call.returnsRef)
        assertEquals("Payment: not none", (steps[3] as ZflNoopStep).condition!!.text)
    }

    @Test
    fun aBareNoopAndAListAndSeveralMembersAreRead() {
        val steps = steps(flow("""
            noop
            on { Order: [CREATED, CONFIRMED], Payment: none } noop
            service Catalog.InventoryService
            emits StockReleased
        """.trimIndent()))
        val bare = steps[0] as ZflNoopStep
        assertNull(bare.reason)
        assertNull(bare.condition)
        val states = (steps[1] as ZflNoopStep).condition!!.states
        assertEquals(listOf(listOf("CREATED", "CONFIRMED"), listOf("none")), states.map { it.states })
        assertEquals(listOf(false, false), states.map { it.not })
    }

    @Test
    fun anOnConditionAlsoGuardsEmitsResponseAndCall() {
        val steps = steps(flow("""
            service Catalog.InventoryService
            on { Order: CREATED } emits StockReleased
            on { Order: CREATED } call getPayment
            """.trimIndent()))
        val signal = steps.filterIsInstance<ZflSignalStep>().single()
        assertEquals("Order: CREATED", signal.condition!!.text)
        assertEquals("Order: CREATED", steps.filterIsInstance<ZflCallStep>().single().condition!!.text)
    }

    @Test
    fun onRulesIsAConditionNamingARuleOfTheFlow() {
        val result = lint(flow("""
            on rules(minimumAmount) noop("too small")
            on rules("stock-first") noop
            service Catalog.InventoryService
            emits StockReleased
        """.trimIndent()))
        assertEquals(emptyList(), result.diagnostics.filter { "rule" in it.message })
        val noops = result.model.flows.single().commands.single { it.name == "expireReservation" }.occurrences.single().steps.filterIsInstance<ZflNoopStep>()
        assertEquals(listOf("minimumAmount", "stock-first"), noops.map { it.condition!!.rule })
        assertEquals("too small", noops.first().reason)
    }

    @Test
    fun anUnknownRuleNameIsAnError() {
        val errors = lint(flow("""
            on rules(nope) noop
            service Catalog.InventoryService
            emits StockReleased
        """.trimIndent())).diagnostics.filter { it.severity == Severity.ERROR }
        assertEquals(listOf("Flow 'F' has no rule 'nope'."), errors.map { it.message })
    }

    @Test
    fun aConditionOnAMemberOutsideTheViewIsAWarning() {
        val messages = lint(flow("""
            on { Shipment: CREATED } noop
            service Catalog.InventoryService
            emits StockReleased
        """.trimIndent())).diagnostics.filter { it.severity == Severity.WARNING }.map { it.message }
        assertTrue("Condition on 'Shipment', which is not a member of view 'OrderView'." in messages, messages.toString())
    }

    @Test
    fun aConditionWithoutAViewIsAWarning() {
        val messages = lint(flow("""
            on { Order: CREATED } noop
            service Catalog.InventoryService
            emits StockReleased
        """.trimIndent(), view = "")).diagnostics.map { it.message }
        assertTrue("Condition on 'Order', but flow 'F' has no view." in messages, messages.toString())
    }

    @Test
    fun returnsNamesAMemberOfTheViewAndIsIgnoredByAsyncCalls() {
        val messages = lint(flow("""
            service Catalog.InventoryService
            call getPayment returns Shipment
            async call getPayment returns Payment
            emits StockReleased
        """.trimIndent())).diagnostics.map { it.message }
        assertTrue("Call 'getPayment' returns 'Shipment', which is not a member of view 'OrderView'." in messages, messages.toString())
        assertTrue("Async call 'getPayment' returns nothing: 'returns Payment' is ignored." in messages, messages.toString())
    }

    @Test
    fun aMemberNamedTwiceInOneConditionIsAWarning() {
        val messages = lint(flow("""
            on { Order: CREATED, Order: CONFIRMED } noop
            service Catalog.InventoryService
            emits StockReleased
        """.trimIndent())).diagnostics.map { it.message }
        assertTrue("A condition names 'Order' more than once." in messages, messages.toString())
    }

    @Test
    fun aWordOtherThanNoopNotOrReturnsInItsPlaceIsAProblem() {
        val problems = ZflParser().parseModel(flow("""
            service Catalog.InventoryService
            nothing
            on { Order: nope CREATED } noop
            call getPayment gives Payment
            emits StockReleased
        """.trimIndent())).getProblems().map { it["message"].toString() }
        assertTrue(problems.any { it.startsWith("Expected 'noop' but found") }, problems.toString())
        assertTrue(problems.any { it.startsWith("Expected 'not' but found") }, problems.toString())
        assertTrue(problems.any { it.startsWith("Expected 'returns' but found") }, problems.toString())
    }

    @Test
    fun noopNotAndReturnsStayUsableAsNames() {
        val zfl = """
            systems {
                noop { service returns(not) { commands: noop, returns, not } }
            }

            flow noop {
                start not { returns String  noop String }

                when not do returns {
                    service noop.returns
                    call noop returns not
                    on noop call returns
                    on returns emits not
                    emits noop
                }

                when noop do not {
                    service noop.returns
                    emits returns
                }

                do noop {
                    service noop.returns
                    response returns
                }

                do returns {
                    service noop.returns
                    response noop
                }

                end {
                    not: noop
                    returns: not
                    noop: returns { not: noop }
                }
            }
        """.trimIndent()
        val model = ZflParser().parseModel(zfl)
        assertEquals(emptyList(), model.getProblems())
        val actions = (((model["flows"] as Map<*, *>)["noop"] as Map<*, *>)["actions"] as Map<*, *>)
        assertEquals(setOf("returns", "not", "noop"), actions.keys)
    }

    @Test
    fun anyAndNotAnyAreReadOnAManyMember() {
        val steps = steps(flow("""
            on { StockReservation: any RESERVED } noop
            on { StockReservation: not any [RESERVED, RELEASED], Payment: not none } noop
            service Catalog.InventoryService
            emits StockReleased
        """.trimIndent()))
        val noops = steps.filterIsInstance<ZflNoopStep>()
        val first = noops[0].condition!!.states.single()
        assertEquals(listOf(true, false), listOf(first.any, first.not))
        assertEquals("StockReservation: any RESERVED", noops[0].condition!!.text)
        val second = noops[1].condition!!.states
        assertEquals(listOf(true, true), listOf(second[0].any, second[0].not))
        assertEquals(listOf("RESERVED", "RELEASED"), second[0].states)
        assertEquals(listOf(false, true), listOf(second[1].any, second[1].not))
        assertEquals("StockReservation: not any [RESERVED, RELEASED], Payment: not none", noops[1].condition!!.text)
    }

    @Test
    fun anyOnASingleMemberIsAnError() {
        val errors = lint(flow("""
            on { Payment: any CAPTURED } noop
            service Catalog.InventoryService
            emits StockReleased
        """.trimIndent())).diagnostics.filter { it.severity == Severity.ERROR }
        assertEquals(listOf("'any' is only for '[]' members, and 'Payment' of view 'OrderView' is one per instance."), errors.map { it.message })
    }

    @Test
    fun anyWordsOutOfPlaceAreProblems() {
        val problems = ZflParser().parseModel(flow("""
            on { StockReservation: any not RESERVED } noop
            on { StockReservation: any any RESERVED } noop
            service Catalog.InventoryService
            emits StockReleased
        """.trimIndent())).getProblems().map { it["message"].toString() }
        assertEquals(2, problems.count { it.startsWith("Unexpected word") }, problems.toString())
    }

    @Test
    fun anyStaysUsableAsAName() {
        val zfl = """
            systems { any { service any { commands: any } } }
            flow any {
                view any by any.id { any any[].anyId }
                start any { any String }
                when any do any {
                    service any.any
                    on { any: any any } noop
                    on { any: not any any } noop
                    on { any: any } noop
                    emits any
                }
                end { completed: any { any: any } }
            }
        """.trimIndent()
        val model = ZflParser().parseModel(zfl)
        assertEquals(emptyList(), model.getProblems())
        val flows = model["flows"] as Map<*, *>
        assertEquals(setOf("any"), flows.keys)
    }
}
