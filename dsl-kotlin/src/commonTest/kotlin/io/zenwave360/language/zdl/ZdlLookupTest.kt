package io.zenwave360.language.zdl

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a ZDL says of a service, a method and an event (spec:flows/event-modeling#em-r7, #em-r8, #em-r9). */
class ZdlLookupTest {

    private val text = """
        /** config { id "a comment" } */
        config {
            title "id"
            // id "another comment"
            id "urn:acme:orders"
            plugins {
                SomePlugin { id "of-the-plugin" }
            }
        }
        apis {
            zdl client PaymentsZdl "../payments.zdl"
        }

        @aggregate
        entity Order {
            total BigDecimal required
            lines OrderLine[] { sku String }
            customer Customer
        }
        entity Customer { name String }

        input OrderInput {
            sku String required
            tags String[]
        }
        output Found { orderId String, lines FoundLine[] { quantity Integer } }

        service OrderService for (Order) {
            @listener(zdl: PaymentsZdl, event: PaymentAuthorized)
            @listener(event: OrderPlaced)
            @calls(zdl: PaymentsZdl, command: PaymentService.capture)
            @calls(command: StockService.reserve)
            @success(events: [OrderConfirmed])
            @failure(error: Rejected, events: [OrderRejected])
            updateOrder(id, OrderInput) Order | Rejected withEvents OrderPlaced [OrderConfirmed | OrderCancelled]
            optional(id?, OrderInput?) Found
            getOrder(id) Order?
            untyped(Elsewhere) Elsewhere
            nothing()
        }
        output Rejected { reason String }

        event OrderPlaced { orderId String }
    """.trimIndent()

    private val zdl = ZdlLookup(ZdlParser().parseModel(text))

    @Test
    fun findsServicesMethodsAndEventsByName() {
        assertEquals("urn:acme:orders", zdl.id)
        assertFalse(zdl.hasSyntaxErrors)
        assertTrue(zdl.hasService("OrderService"))
        assertFalse(zdl.hasService("Order"))
        assertTrue(zdl.hasEvent("OrderPlaced"))
        assertFalse(zdl.hasEvent("OrderLost"))
        assertNull(zdl.method("OrderService", "missing"))
        assertNull(zdl.method("Missing", "getOrder"))
        assertEquals("OrderService", zdl.methods(null, "getOrder").single().owner)
        assertEquals(5, zdl.methods().size)
        assertEquals("../payments.zdl", zdl.zdlUri("PaymentsZdl"))
    }

    @Test
    fun theInputIsTheIdAndTheFieldsOfTheParameter() {
        assertEquals(
            listOf(ZdlInputField("id", null, false, true), ZdlInputField("sku", "String", false, true), ZdlInputField("tags", "String", true, false)),
            zdl.method("OrderService", "updateOrder")!!.input,
        )
        assertEquals("String[]", zdl.method("OrderService", "updateOrder")!!.input.last().typeName)
        assertTrue(zdl.method("OrderService", "optional")!!.input.none { it.required })
        assertEquals(emptyList(), zdl.method("OrderService", "nothing")!!.input)
        assertTrue(zdl.method("OrderService", "nothing")!!.inputComplete)
        assertFalse(zdl.method("OrderService", "untyped")!!.inputComplete)
    }

    @Test
    fun theEventsAreThoseOfWithEventsAndOfTheOutcomes() {
        val method = zdl.method("OrderService", "updateOrder")!!
        assertEquals(listOf("OrderPlaced", "OrderConfirmed", "OrderCancelled"), method.withEvents)
        assertEquals(listOf("OrderPlaced", "OrderConfirmed", "OrderCancelled", "OrderRejected"), method.events)
        assertEquals(listOf(ZdlListenedEvent("PaymentAuthorized", "PaymentsZdl"), ZdlListenedEvent("OrderPlaced", null)), method.listensTo)
        assertEquals(listOf(ZdlCalledCommand("PaymentService", "capture", "PaymentsZdl"), ZdlCalledCommand("StockService", "reserve", null)), method.calls)
    }

    @Test
    fun whatItReturnsShowsTheFieldsOfNestedTypesAndTheIdOfTheEntities() {
        val order = zdl.method("OrderService", "getOrder")!!.shown
        listOf("total", "sku", "name", "orderId", "customerId").forEach { assertTrue(order.shows(it), it) }
        listOf("quantity", "orderLineId").forEach { assertFalse(order.shows(it), it) }
        assertTrue(order.shows("id", "Order"))
        assertTrue(order.shows("id"))
        assertFalse(order.shows("id", "Payment"))
        assertTrue(order.shows("orderIds") && order.shows("customerIds"))
        assertFalse(order.shows("orderLineIds") || order.shows("totals"))

        val found = zdl.method("OrderService", "optional")!!.shown
        assertTrue(found.shows("id", "Order") && found.shows("quantity"))
        assertFalse(found.shows("id"))

        assertFalse(zdl.method("OrderService", "untyped")!!.shown.complete)
        assertTrue(zdl.method("OrderService", "nothing")!!.shown.complete)
        assertEquals("Order", zdl.method("OrderService", "getOrder")!!.idOf)
    }

    @Test
    fun theIdIsReadWithoutParsingAlsoWithSyntaxErrors() {
        assertEquals("urn:acme:orders", ZdlParser().readId(text))
        assertEquals("urn:acme:orders", ZdlParser().readId("$text entity {{{ "))
        assertEquals("a", ZdlParser().readId("config { id 'a'"))
        assertNull(ZdlParser().readId("config { title \"x\" } entity A { id String }"))
        assertNull(ZdlParser().readId(""))
    }
}
