package io.zenwave360.language.eventmodeling.navigation

import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.lint.ZflFile
import io.zenwave360.language.eventmodeling.readTestFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What is behind the screens: spec:flows/navigation-map#nav-r20. */
class NavigationBehindTest {

    private val shopText = """
        config { id "urn:acme:shop" }
        apis { zdl client StockZdl "./stock.zdl" }
        @aggregate entity Order { total Long, status OrderStatus }
        enum OrderStatus { OPEN(1), PAID(2) }
        service OrderService for (Order) {
            listOrders() Order[]
            @calls(zdl: StockZdl, command: StockService.reserve)
            placeOrder(Order) Order withEvents OrderPlaced
            @listener(event: OrderPlaced) prepareOrder(id) withEvents OrderPrepared
        }
        /** It is bought. */
        event OrderPlaced { orderId String, status OrderStatus }
        event OrderPrepared { orderId String }
        """.trimIndent()
    private val shop = ZdlFile("models/shop.zdl", shopText)
    private val stock = ZdlFile(
        "models/stock.zdl",
        """
        config { id "urn:acme:stock" }
        apis { zdl client ShopZdl "./shop.zdl"
               zdl client OtherZdl "./other.zdl" }
        @aggregate entity Stock { units Long }
        service StockService for (Stock) {
            reserve(id) Stock
            @listener(zdl: ShopZdl, event: OrderPlaced) count(id)
            @listener(zdl: OtherZdl, event: OrderPlaced) countOfOther(id)
        }
        """.trimIndent(),
    )
    private val flows = ZflFile(
        "flows/orders.zfl",
        """
        systems {
            @zdl("../models/shop.zdl") Shop { service OrderService { commands: placeOrder, prepareOrder } }
        }
        flow Deliver {
            @system(Shop) start OrderPlaced { }
            when OrderPlaced do prepareOrder { service Shop.OrderService emits OrderPrepared }
            end { done: OrderPrepared }
        }
        flow Buy {
            @actor(Client) start Purchase { }
            when Purchase do placeOrder { service Shop.OrderService emits OrderPlaced }
            when OrderPlaced do prepareOrder { service Shop.OrderService emits OrderPrepared }
            end { done: OrderPrepared }
        }
        """.trimIndent(),
    )

    private fun graph(vararg frames: String, zdls: List<ZdlFile> = listOf(shop, stock), zfls: List<ZflFile> = listOf(flows)): NavigationGraph {
        val text = "eventmodeling\n\n" + frames.withIndex().joinToString("\n") { (at, frame) -> "tf ${(at + 1).toString().padStart(2, '0')} $frame" }
        return NavigationMaps().read(listOf(EventModelFile("em/a.mmd", text)), zdls, zfls).graph
    }

    private fun NavigationGraph.arrows() = flows.map { "${it.from.substringAfterLast('.')} ${it.kind} ${it.to.substringAfterLast('.')}" }

    private val buying = arrayOf("ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced ->> 02", "rmo Shop.listOrders ->> 02", "ui Client.Orders")

    @Test
    fun theArrowsAreTheOnesOfTheEventModel() {
        val graph = graph(*buying)
        assertEquals(listOf("placeOrder PUBLISHES OrderPlaced", "placeOrder SHOWS listOrders"), graph.arrows())
        assertEquals(listOf("placeOrder PUBLISHES OrderPlaced", "OrderPlaced UPDATES listOrders"), graph("ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced", "rmo Shop.listOrders", "ui Client.Orders").arrows())
        val ids = graph.commands.map { it.id } + graph.events.map { it.id } + graph.views.map { it.id }
        assertTrue(graph.flows.all { it.from in ids && it.to in ids }, "$ids")
        assertEquals(graph.commands.single().id, graph.actions.single().command)
        assertEquals(listOf(graph.actions.single().id), graph.commands.single().actions)
    }

    /** spec:flows/navigation-map#nav-r25 */
    @Test
    fun theEventOfAFailureIsToldApart() {
        val soldText = shopText.replace("placeOrder(Order) Order withEvents OrderPlaced", "@success(events: OrderPlaced) @failure(events: SoldOut) placeOrder(Order) Order withEvents [OrderPlaced | SoldOut]") + "\nevent SoldOut { orderId String }"
        val sold = ZdlFile("models/shop.zdl", soldText)
        fun of(vararg after: String, zdl: ZdlFile = sold) = graph("ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced ->> 02", "evt Shop.SoldOut ->> 02", "rmo Shop.listOrders ->> 02", "ui Client.Orders", *after, zdls = listOf(zdl, stock))
        fun NavigationGraph.results() = actions.first().results.map { "${it.kind} ${it.name} ${it.to} ${it.staysOnForm} ${it.isFailure}" }

        // Nothing says where it goes: nothing came back, so the person is still on the form.
        val alone = of()
        assertEquals(listOf(false, true), alone.events.map { it.isFailure })
        assertEquals(listOf("VIEW listOrders Client.Orders false false", "EVENT SoldOut null true true"), alone.results())
        // With a screen of its own, as an error.
        val shown = graph("ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced ->> 02", "rmo Shop.listOrders ->> 02", "ui Client.Orders", "evt Shop.SoldOut ->> 02", "ui Client.SoldOut ->> 06", zdls = listOf(sold, stock))
        assertEquals(listOf("VIEW listOrders Client.Orders false false", "EVENT SoldOut Client.SoldOut false true"), shown.results())
        assertEquals(listOf("SUCCESS Client.Orders", "FAILURE Client.SoldOut"), shown.edges.filter { it.kind != NavigationEdgeKind.ACTION }.map { "${it.kind} ${it.to}" })
        // One that also ends well is not a failure, and without the annotation nobody knows.
        assertEquals(listOf(false, false), of(zdl = ZdlFile("models/shop.zdl", soldText.replace("events: OrderPlaced)", "events: [OrderPlaced, SoldOut])"))).events.map { it.isFailure })
        assertEquals(listOf(false, false), of(zdl = ZdlFile("models/shop.zdl", soldText.replace("@failure(events: SoldOut)", ""))).events.map { it.isFailure })
    }

    @Test
    fun aCommandThatNobodyAsksForIsThereWithoutActions() {
        listOf(arrayOf("cmd Shop.prepareOrder"), arrayOf("pcr Preparer", "cmd Shop.prepareOrder")).forEach { after ->
            val graph = graph("ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced", *after, "evt Shop.OrderPrepared")
            assertEquals(listOf("placeOrder PUBLISHES OrderPlaced", "OrderPlaced TRIGGERS prepareOrder", "prepareOrder PUBLISHES OrderPrepared"), graph.arrows())
            assertEquals(listOf(1, 0), graph.commands.map { it.actions.size })
        }
    }

    @Test
    fun theSameCommandOnTwoScreensIsOne() {
        val graph = graph("ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced", "ui Clerk.Desk", "cmd Shop.placeOrder", "evt Shop.OrderPlaced")
        assertEquals(listOf("Client.Cart/Shop.OrderService.placeOrder", "Clerk.Desk/Shop.OrderService.placeOrder"), graph.commands.single().actions)
        assertEquals(listOf(4, 7), graph.commands.single().sources.map { it.line })
        assertEquals(listOf(5, 8), graph.events.single().sources.map { it.line })
        assertEquals(1, graph.flows.count { it.kind == NavigationFlowKind.PUBLISHES })
    }

    @Test
    fun whatHappensByAnEvent() {
        val reactions = graph(*buying).events.single().reactions
        assertEquals(
            listOf(
                "START Deliver null orders.zfl:5", "WHEN Buy prepareOrder orders.zfl:12",
                "LISTENER Shop.OrderService prepareOrder shop.zdl:9", "LISTENER Stock.StockService count stock.zdl:7",
            ),
            reactions.map { "${it.kind} ${it.flow ?: "${it.module}.${it.service}"} ${it.command} ${it.place.file.substringAfterLast('/')}:${it.place.line}" },
        )
        assertEquals(emptyList(), graph(*buying, zdls = listOf(shop), zfls = emptyList()).events.single().reactions.filter { it.module != "Shop" })
    }

    @Test
    fun theDiagrams() {
        val graph = graph(*buying)
        val command = graph.commands.single().diagram!!
        assertTrue("OrderPlaced" in command && "1. calls" in command && "reserve(id) Stock" in command, command)
        assertTrue("listOrders()" in graph.views.single().diagram!!)
        val event = graph.events.single()
        assertTrue("<<event>>" in event.diagram!! && "OrderStatus" in event.diagram!!, event.diagram)
        assertEquals("It is bought.", event.description)
        assertEquals("models/shop.zdl:12", event.zdl?.let { "${it.file}:${it.line}" })
        assertEquals(listOf("orderId", "status"), event.fields.map { it.name })
    }

    @Test
    fun withoutAZdlThereIsWhatTheEventModelWrites() {
        val graph = graph("ui Client.Cart", "cmd Shop.placeOrder { total: Long }", "evt Shop.OrderPlaced { orderId: String }", "rmo Shop.listOrders", zdls = emptyList(), zfls = emptyList())
        val event = graph.events.single()
        assertEquals(listOf("orderId"), event.fields.map { it.name })
        assertEquals(NavigationFieldsFrom.MODEL, event.fieldsFrom)
        assertEquals(listOf("total") to NavigationFieldsFrom.MODEL, graph.commands.single().let { command -> command.input.map { it.name } to command.fieldsFrom })
        assertEquals(listOf(false, false), listOf(event.isInZdl, graph.commands.single().isInZdl))
        listOf(event.diagram, event.zdl, graph.commands.single().diagram, graph.views.single().diagram).forEach { assertNull(it) }
        assertEquals(listOf("placeOrder PUBLISHES OrderPlaced", "OrderPlaced UPDATES listOrders"), graph.arrows())
    }

    @Test
    fun theOrderOfArcadia() {
        val zdls = listOf("catalog-inventory", "catalog-products", "fulfillment-shipping", "notifications-consumer", "orders-checkout", "payments-processing")
            .map { "arcadia-monolith/models/$it-domain-model.zdl" }.map { ZdlFile(it, readTestFile(it)) }
        val zfl = "arcadia-monolith/business-flows/place-order-flow.zfl".let { ZflFile(it, readTestFile(it)) }
        val file = "arcadia-monolith/eventmodeling/mermaid/customer-order.md"
        val graph = NavigationMaps().read(listOf(EventModelFile(file, readTestFile(file))), zdls, listOf(zfl)).graph
        assertTrue((graph.commands.map { it.diagram } + graph.events.map { it.diagram } + graph.views.map { it.diagram }).none { it == null })
        assertTrue(graph.events.single { it.name == "PaymentCaptured" }.reactions.any { it.flow == "PlaceOrderFlow" && it.kind == NavigationReactionKind.WHEN })
    }
}
