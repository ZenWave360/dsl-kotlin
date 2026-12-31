package io.zenwave360.language.zdl

import io.zenwave360.language.zfl.explore.ZflFlowExplorer
import io.zenwave360.language.zfl.lint.ZflLinter
import kotlin.test.Test
import kotlin.test.assertEquals

/** The line of an element is the one of its keyword or name, not the one of its doc comment or annotations (spec:dsl-kotlin/flow-explorer#fx-r7). */
class ZdlSourceLinesTest {

    private val zdl = """
        /**
         * The order.
         */
        @aggregate
        @lifecycle(field: status, initial: CREATED)
        entity Order {
            status OrderStatus
        }
        /**
         * The states.
         */
        enum OrderStatus {
            /** Placed. */
            CREATED,
            /**
             * Never used.
             */
            LOST, /** after it */
            CLOSED
        }
        /**
         * The aggregate.
         */
        aggregate OrderAggregate(Order) {
            /**
             * The aggregate's command.
             */
            @transition(from: CREATED, to: CLOSED)
            closeOrder()
        }
        input OrderInput { id String }
        /**
         * The service.
         */
        @inline
        service OrderService for (Order) {
            /**
             * Places it.
             */
            @transition(to: CREATED)
            placeOrder(OrderInput) Order
            /**
             * Closes it.
             */
            @transition(from: CREATED, to: CLOSED)
            @transition(from: LOST, to: CLOSED)
            @failure(from: CLOSED, error: AlreadyClosed)
            closeOrder(OrderInput) Order | AlreadyClosed
        }
    """.trimIndent()

    private fun lineWith(text: String, nth: Int = 0) = zdl.lines().withIndex().filter { text in it.value }[nth].index + 1

    private val model = ZdlParser().parseModel(zdl)

    @Test
    fun theLineOfAnElementIsNotTheOneOfItsDocComment() {
        val close = "services.OrderService.methods.closeOrder"
        val expected = mapOf(
            "entities.Order" to lineWith("entity Order"),
            "entities.Order.options.lifecycle" to lineWith("@lifecycle"),
            "enums.OrderStatus" to lineWith("enum OrderStatus"),
            "enums.OrderStatus.values.CREATED" to lineWith("CREATED,"),
            "enums.OrderStatus.values.LOST" to lineWith("LOST,"),
            "enums.OrderStatus.values.CLOSED" to lineWith("CLOSED"),
            "aggregates.OrderAggregate" to lineWith("aggregate OrderAggregate"),
            "aggregates.OrderAggregate.commands.closeOrder" to lineWith("closeOrder()"),
            "services.OrderService" to lineWith("service OrderService"),
            "services.OrderService.methods.placeOrder" to lineWith("placeOrder("),
            close to lineWith("closeOrder(OrderInput)"),
            "$close.optionsList.0" to lineWith("@transition(from: CREATED, to: CLOSED)", 1),
            "$close.optionsList.1" to lineWith("@transition(from: LOST"),
            "$close.optionsList.2" to lineWith("@failure"),
        )
        assertEquals(expected, expected.mapValues { model.lineOf(it.key) })
    }

    @Test
    fun theRangesInLocationsKeepTheDocComment() {
        fun startLine(path: String) = (model.getLocations()[path] as IntArray)[2]
        assertEquals(1, startLine("entities.Order"))
        assertEquals(lineWith("The states.") - 1, startLine("enums.OrderStatus"))
        assertEquals(lineWith("The service.") - 1, startLine("services.OrderService"))
        assertEquals(lineWith("Closes it.") - 1, startLine("services.OrderService.methods.closeOrder"))
        assertEquals(emptyList(), model.getLocations().keys.filter { it.startsWith("enums.OrderStatus.values") })
    }

    @Test
    fun aStateNeverReachedIsOnItsOwnLineAndARowOnItsAnnotation() {
        val zfl = """
            systems { Shop { service OrderService { commands: placeOrder, closeOrder } } }
            flow Orders {
                view OrderView by Order.id { Order }
                start Placed { id String }
                when Placed do placeOrder { service Shop.OrderService emits OrderPlaced }
                when OrderPlaced do closeOrder { service Shop.OrderService emits OrderClosed }
                end { done: OrderClosed }
            }
        """.trimIndent()
        val flow = ZflLinter().lint(zfl, "orders.zfl").model.flows.single()
        val findings = ZflFlowExplorer().explore(flow, mapOf("Shop" to model)).findings.filter { it.system != null }
        assertEquals(
            mapOf<String?, Int?>("state:Order.LOST" to lineWith("LOST,"), "row:services.OrderService.methods.closeOrder.optionsList.1" to lineWith("@transition(from: LOST")),
            findings.associate { it.subject to it.line },
        )
    }
}
