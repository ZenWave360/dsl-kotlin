package io.zenwave360.language.eventmodeling.navigation

import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.lint.ZflFile
import io.zenwave360.language.eventmodeling.readTestFile
import kotlin.test.Test
import kotlin.test.assertEquals

/** The maps of the examples, whole. */
class NavigationExamplesTest {

    private val zdls = listOf("catalog-inventory", "catalog-products", "fulfillment-shipping", "notifications-consumer", "orders-checkout", "payments-processing")
        .map { "arcadia-monolith/models/$it-domain-model.zdl" }.map { ZdlFile(it, readTestFile(it)) }
    private val zfls = "arcadia-monolith/business-flows/place-order-flow.zfl".let { listOf(ZflFile(it, readTestFile(it))) }

    private fun graph(vararg files: String): NavigationGraph =
        NavigationMaps().read(files.map { "arcadia-monolith/eventmodeling/$it" }.map { EventModelFile(it, readTestFile(it)) }, zdls, zfls).graph

    private fun NavigationGraph.arrows() = edges.filter { it.kind != NavigationEdgeKind.ACTION }.map { "${it.from.substringAfterLast('.')} ${it.kind} ${it.to} ${it.names}" }

    /** spec:flows/navigation-map#nav-r1: the headings of one are the timelines of the other. */
    @Test
    fun theShopIsTheSameInMermaidAndInEmlang() {
        val mermaid = graph("mermaid/customer-order.md")
        assertEquals(mermaid.withoutPlaces(), graph("emlang/customer-order.em.yaml").withoutPlaces())
        assertEquals(listOf("Customer gets the piece", "Customer is too late", "Customer gets the order cancelled"), mermaid.screens.first().journeys)
        val order = "Customer.?OrdersCheckout.OrdersCheckoutService.getOrder"
        assertEquals(listOf("startOrderCheckout SUCCESS $order [PaymentCaptured, OrderCancelled]", "startOrderCheckout FAILURE Customer.Checkout [StockUnavailable]"), mermaid.arrows())
        // all the endings in one diagram are one journey, with the name of the file
        assertEquals(mermaid.withoutPlaces(journeys = false).arrows(), graph("mermaid/customer-order-all-endings.mmd").arrows())
    }

    @Test
    fun theWarehouseIsTheSameInMermaidAndInEmlang() {
        val mermaid = graph("mermaid/warehouse.mmd")
        assertEquals(mermaid.withoutPlaces(journeys = false), graph("emlang/warehouse.em.yaml").withoutPlaces(journeys = false))
        assertEquals(
            listOf(
                "createPickingWave SUCCESS WarehouseOperator.PickingList [PickingWaveCreated]", "completePickingWave SUCCESS WarehouseOperator.PackingTable [PickingWaveCompleted]",
                "markReadyToShip SUCCESS WarehouseOperator.PackingTable [FulfillmentReadyToShip]",
            ),
            mermaid.arrows(),
        )
        assertEquals(emptyList(), mermaid.findings)
        assertEquals(listOf("Orders to prepare"), mermaid.screens.filter { it.isEntry }.map { it.title })
    }

    @Test
    fun pistaAberta() {
        val models = listOf("accounts", "analytics", "bookings", "facilities", "notifications").map { "pista-aberta/models/$it-domain-model.zdl" }.map { ZdlFile(it, readTestFile(it)) }
        val file = "pista-aberta/eventmodeling/emlang/booking.em.yaml"
        val graph = NavigationMaps().read(listOf(EventModelFile(file, readTestFile(file))), models).graph
        assertEquals(emptyList(), graph.actions.filterNot { it.isInZdl }.map { it.id })
        assertEquals(emptySet(), graph.edges.flatMap { listOf(it.from, it.to) }.toSet() - (graph.screens.map { it.id } + graph.actions.map { it.id }).toSet())
        assertEquals(graph.screens.flatMap { it.views }.toSet() - graph.views.map { it.id }.toSet(), emptySet())
        assertEquals(1, graph.actions.count { it.name == "bookSlot" })
    }
}
