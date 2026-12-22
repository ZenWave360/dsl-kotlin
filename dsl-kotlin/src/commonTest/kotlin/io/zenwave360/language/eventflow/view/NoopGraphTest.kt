package io.zenwave360.language.eventflow.view

import io.zenwave360.language.zfl.ZflParser
import io.zenwave360.language.zfl.semantic.ZflSemanticAnalyzer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** spec:dsl-kotlin/flow-explorer#fx-r18: the flow graph and its view model carry a `noop` exit, additively. */
class NoopGraphTest {

    private val zfl = """
        systems { Catalog { service InventoryService { commands: expireReservation, getPayment } } }
        flow F {
            view V by Order.id { Order Payment.orderId }
            start OrderCreated { }
            timer after OrderCreated "10 minutes" do expireReservation {
                on { Order: not CREATED } noop("late fire")
                service Catalog.InventoryService
                call getPayment returns Payment
                noop
                emits StockReleased
            }
            do getPayment { service Catalog.InventoryService }
            end { completed: StockReleased }
        }
    """.trimIndent()

    private val model = ZflSemanticAnalyzer().analyze(ZflParser().parseModel(zfl))

    @Test
    fun theGraphHasANoopNodeWithItsReasonAndAnEdgeWithItsCondition() {
        val graph = ZflToFlowGraphTransformer().transform(model)
        val noops = graph.nodes.filter { it.type == FlowGraphNodeType.NOOP }
        assertEquals(listOf("noop:expireReservation:1", "noop:expireReservation:2"), noops.map { it.id })
        assertEquals(listOf("noop: late fire", "noop"), noops.map { it.label })
        assertEquals(listOf("late fire", null), noops.map { it.reason })
        assertEquals("InventoryService", noops.first().service)
        val edges = graph.edges.filter { it.target.startsWith("noop:") }
        assertEquals(listOf("command:expireReservation"), edges.map { it.source }.distinct())
        assertEquals(listOf(FlowGraphEdgeType.CONDITIONAL, FlowGraphEdgeType.CAUSATION), edges.map { it.type })
        assertEquals(listOf("Order: not CREATED", null), edges.map { it.condition })
        assertEquals("Order: not CREATED", edges.first().label)
    }

    @Test
    fun theCallEdgeCarriesWhatItReturns() {
        val call = ZflToFlowGraphTransformer().transform(model).edges.single { it.type == FlowGraphEdgeType.CALL }
        assertEquals("returns Payment", call.label)
    }

    @Test
    fun theViewModelJsonAddsOnlyFieldsAndTheNewType() {
        val view = ZflToFlowViewModelTransformer().transform(model)
        val noop = view.nodes.first { it.type == FlowNodeType.NOOP }
        assertEquals("late fire", noop.reason)
        val json = Json { encodeDefaults = true }.encodeToString(view)
        assertTrue("\"type\":\"NOOP\"" in json, json)
        assertTrue("\"condition\":\"Order: not CREATED\"" in json, json)
        // a flow without noop has the same nodes and edges as before, the new fields only null
        val plain = ZflToFlowViewModelTransformer().transform(
            ZflSemanticAnalyzer().analyze(ZflParser().parseModel(zfl.lines().filterNot { "noop" in it }.joinToString("\n")))
        )
        assertTrue(plain.nodes.none { it.type == FlowNodeType.NOOP })
        assertTrue(plain.nodes.all { it.reason == null } && plain.edges.all { it.condition == null })
    }

    @Test
    fun aPathViewKeepsTheNoopOfItsCommand() {
        val paths = ZflSequencePaths(model.flows.single()).paths()
        val view = ZflToFlowViewModelTransformer().transform(model, paths)
        assertEquals(2, view.nodes.count { it.type == FlowNodeType.NOOP })
    }

    @Test
    fun layoutPlacesNoopNodesInTheLanesAndWithDimensions() {
        val view = ZflToFlowViewModelTransformer().transform(model)
        val laid = FlowLayoutEngine().layout(view)
        val noop = laid.nodes.first { it.type == FlowNodeType.NOOP }
        assertNotNull(noop.position)
        assertNotNull(noop.dimensions)
        val lanes = FlowLaneLayout.apply(laid, FlowLanes.SERVICES)
        assertEquals(
            lanes.nodes.first { it.id == "command:expireReservation" }.lane,
            lanes.nodes.first { it.type == FlowNodeType.NOOP }.lane
        )
    }

    @Test
    fun aNoopOfAnOnLineIsAnExitOfTheCommandToo() {
        val zfl = """
            systems { Catalog { service InventoryService { commands: find, query } } }
            flow F {
                start Go { }
                when Go do find {
                    service Catalog.InventoryService
                    call query
                    on Found noop("already there")
                    on Lost noop("already there")
                    on rules(r) noop("late")
                    emits Done
                }
                do query {
                    service Catalog.InventoryService
                    response Found
                    response Lost
                    response Missing
                }
                rules { r "a rule" }
                end { done: Done }
            }
        """.trimIndent()
        val graph = ZflToFlowGraphTransformer().transform(ZflSemanticAnalyzer().analyze(ZflParser().parseModel(zfl)))
        val noops = graph.nodes.filter { it.type == FlowGraphNodeType.NOOP }
        // the lines of the command first, as before, then the ones of its calls
        assertEquals(listOf("noop:find:1" to "late", "noop:find:2" to "already there", "noop:find:3" to "already there"), noops.map { it.id to it.reason })
        val edges = graph.edges.filter { it.target.startsWith("noop:") }
        assertEquals(listOf("rules(r)", "Found", "Lost"), edges.map { it.label })
        assertEquals(setOf(FlowGraphEdgeType.CONDITIONAL), edges.map { it.type }.toSet())
        assertEquals(setOf("command:find"), edges.map { it.source }.toSet())
    }
}
