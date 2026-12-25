package io.zenwave360.language.zfl.lint

import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.semantic.Severity
import io.zenwave360.language.zfl.walk.ZflFlowWalk
import io.zenwave360.language.zfl.walk.ZflVariantWalk
import io.zenwave360.language.zfl.walk.ZflWalkCheck
import io.zenwave360.language.zfl.walk.ZflWalkFinding
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a flow uses that the ZDL of its system lacks (spec:dsl-kotlin/state-machines#fv-r1). */
class ZflZdlUsageTest {

    private val zdl = """
        @aggregate
        @lifecycle(field: status, initial: CREATED)
        entity Order {
            orderId String required unique
            status OrderStatus
        }
        enum OrderStatus { CREATED, CONFIRMED }

        input OrderInput { orderId String }

        service OrderService for (Order) {
            @transition(to: CREATED)
            placeOrder(OrderInput) Order withEvents OrderPlaced
            @transition(from: CREATED, to: CONFIRMED)
            confirmOrder(OrderInput) Order withEvents OrderConfirmed
        }

        event OrderPlaced { orderId String }
        event OrderConfirmed { orderId String }
    """.trimIndent()

    private val flow = """
        systems {
            Shop {
                service OrderService { commands: placeOrder, confirmOrder }
            }
        }
        flow OrderFlow {
            view OrderView by Order.orderId {
                Order
            }
            start PlaceOrder {
                orderId String
            }
            when PlaceOrder do placeOrder {
                service Shop.OrderService
                emits OrderPlaced
            }
            when OrderPlaced do confirmOrder {
                service Shop.OrderService
                emits OrderConfirmed
            }
            end {
                completed: OrderConfirmed { Order: CONFIRMED }
            }
        }
    """.trimIndent()

    private val withoutView = flow.replace(Regex("view OrderView by Order.orderId \\{[^}]*\\}"), "")

    private fun lineOf(text: String, fragment: String) = text.lines().indexOfFirst { fragment in it } + 1

    private fun check(zdl: String, flow: String = this.flow): ZflZdlLintResult {
        val model = ZdlParser().parseModel(zdl)
        return ZflZdlLinter().check(ZflLinter().lint(flow, "order.zfl").model, mapOf("Shop" to model))
    }

    private fun usage(zdl: String, flow: String = this.flow) = check(zdl, flow).usage

    /** The ZDLs of the flow, which fail at the read [failsAt] of one of them by its system. */
    private class ReadZdls(zdl: ZdlModel, private val failsAt: Int? = null, private val zdls: Map<String, ZdlModel> = mapOf("Shop" to zdl)) : Map<String, ZdlModel> by zdls {
        var reads = 0

        override fun get(key: String): ZdlModel? = if (++reads == failsAt) error("broken") else zdls[key]
    }

    @Test
    fun aFailureOfTheUsageIsAFindingAndLeavesThoseOfTheLinter() {
        val model = ZflLinter().lint(flow.replace("Order: CONFIRMED", "Order: SHIPPED"), "order.zfl").model
        val all = ReadZdls(ZdlParser().parseModel(zdl))
        val right = ZflZdlLinter().check(model, all)
        assertEquals(emptyList(), right.usage)
        assertTrue(right.diagnostics.isNotEmpty())

        // the usage is what reads them last
        val result = ZflZdlLinter().check(model, ReadZdls(ZdlParser().parseModel(zdl), failsAt = all.reads))
        assertEquals(right.diagnostics, result.diagnostics)
        assertEquals(right.walks, result.walks)
        val failure = result.usage.single()
        assertEquals("zfl.zdl.check-failed", failure.ruleId)
        assertEquals("What the flows use of their ZDLs could not be checked: broken.", failure.message)
        assertEquals(Severity.WARNING, failure.severity)
        assertEquals("order.zfl", failure.sourceRef.file)
    }

    @Test
    fun aFailureOfTheLinterIsAFindingAndLeavesTheUsage() {
        // the usage of a command of a service that is missing never looks for an entity
        val zdl = ZdlParser().parseModel(zdl.replace("service OrderService", "service OtherService"))
        zdl["entities"] = object : MutableMap<String, Any?> by mutableMapOf() {
            override val entries get() = error("broken")
            override val keys get() = error("broken")
            override val values get() = error("broken")
            override fun get(key: String) = error("broken")
        }
        val result = ZflZdlLinter().check(ZflLinter().lint(flow, "order.zfl").model, mapOf("Shop" to zdl))
        assertEquals(
            listOf("Flow 'OrderFlow' could not be checked against its ZDLs: broken.", "The flows could not be walked over the lifecycles of their views: broken."),
            result.diagnostics.map { it.message },
        )
        assertEquals(listOf("zfl.zdl.service-missing"), result.usage.map { it.ruleId }.distinct())
    }

    @Test
    fun aFlowThatIsRightHasNoFinding() {
        assertEquals(emptyList(), usage(zdl))
        assertEquals(emptyList(), usage(zdl, withoutView))
    }

    @Test
    fun aCommandThatTheZdlLacksIsAWarningAtTheCommand() {
        val finding = usage(zdl.replace("confirmOrder(", "confirmOrders(")).single()
        assertEquals("zfl.zdl.command-missing", finding.ruleId)
        assertEquals("Command 'confirmOrder' is not a method of service OrderService in the ZDL of system Shop.", finding.message)
        assertEquals(Severity.WARNING, finding.severity)
        assertEquals("order.zfl", finding.sourceRef.file)
        assertEquals(lineOf(flow, "do confirmOrder"), finding.sourceRef.line)
    }

    @Test
    fun aServiceThatTheZdlLacksIsAWarningAndItsCommandsAreNotAlsoMissing() {
        val findings = usage(zdl.replace("service OrderService for", "service OrdersService for"))
        assertEquals(listOf("zfl.zdl.service-missing"), findings.map { it.ruleId }.distinct())
        assertEquals(listOf("Service 'OrderService' is not in the ZDL of system Shop."), findings.map { it.message }.distinct())
    }

    @Test
    fun aCommandWithoutATransitionOnAViewMemberWithALifecycleIsAWarning() {
        val finding = usage(zdl.replace("    @transition(from: CREATED, to: CONFIRMED)\n", "")).single()
        assertEquals("zfl.zdl.no-transition", finding.ruleId)
        assertEquals("Command 'confirmOrder' runs on Order, which has a lifecycle, but its method has no @transition.", finding.message)
        assertEquals(lineOf(flow, "do confirmOrder"), finding.sourceRef.line)
        assertEquals(emptyList(), usage(zdl.replace("    @transition(from: CREATED, to: CONFIRMED)\n", ""), withoutView))
    }

    @Test
    fun whatTheWalkSaysOfACommandAndAMemberIsNotRepeated() {
        val withoutTransition = zdl.replace("    @transition(from: CREATED, to: CONFIRMED)\n", "")
        val model = ZflLinter().lint(flow, "order.zfl").model
        val zdls = mapOf("Shop" to ZdlParser().parseModel(withoutTransition))
        val at = zflZdlUsage(model, zdls, emptyList()).single().sourceRef
        val finding = ZflWalkFinding(ZflWalkCheck.entries.first(), Severity.WARNING, "x", "v", "v", member = "Order", sourceRef = at)
        val walk = ZflFlowWalk("OrderFlow", "OrderView", 1, listOf(ZflVariantWalk("v", "v", "completed", null, emptyList(), emptyList(), listOf(finding), false)), emptyList())
        assertEquals(emptyList(), zflZdlUsage(model, zdls, listOf(walk)))
    }

    @Test
    fun anEventThatTheMethodDoesNotDeclareIsAWarning() {
        val finding = usage(zdl.replace("Order withEvents OrderPlaced", "Order")).single()
        assertEquals("zfl.zdl.event-not-declared", finding.ruleId)
        assertEquals("Event 'OrderPlaced' is emitted by 'placeOrder', but its method does not declare it in withEvents.", finding.message)
        assertTrue(finding.sourceRef.line in lineOf(flow, "do placeOrder")..lineOf(flow, "emits OrderPlaced"))
    }

    @Test
    fun aMissingEventIsHereOnlyWithoutAViewAsTheLinterHasItWithOne() {
        val lacking = zdl.replace("event OrderPlaced { orderId String }", "").replace("Order withEvents OrderPlaced", "Order")
        assertEquals(listOf("zfl.zdl.event-missing"), usage(lacking, withoutView).map { it.ruleId })
        assertEquals("Event 'OrderPlaced' is not in the ZDL of system Shop.", usage(lacking, withoutView).single().message)

        val withView = check(lacking)
        assertEquals(emptyList(), withView.usage)
        assertTrue(withView.diagnostics.any { "OrderPlaced" in it.message })
    }

    @Test
    fun aCommandOfAnAggregateBlockIsAMethodToo() {
        val inAggregate = zdl.replace("confirmOrder(OrderInput) Order withEvents OrderConfirmed", "otherOrder(OrderInput) Order") + """

            aggregate OrderAggregate (Order) {
                @transition(from: CREATED, to: CONFIRMED)
                confirmOrder(OrderInput) withEvents OrderConfirmed
            }
        """.trimIndent()
        assertEquals(emptyList(), usage(inAggregate))
    }

    @Test
    fun aSystemWithoutAZdlHasNoFinding() {
        assertEquals(emptyList(), ZflZdlLinter().check(ZflLinter().lint(flow).model, emptyMap()).usage)
    }
}
