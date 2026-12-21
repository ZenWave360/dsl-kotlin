package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zfl.explore.AcceptanceFixtures.arcadiaZdls
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.load
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import io.zenwave360.language.zdl.ZdlParser
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** spec:dsl-kotlin/flow-explorer#fx-r17 on the Arcadia flow of today: no two nodes look the same, and the JSON is the same every time. */
class ZflStateGraphJsonTest {

    @Test
    fun noTwoNodesOfTheArcadiaGraphLookTheSameAndTheTextIsStable() {
        val loaded = load("arcadia/today", "place-order-flow.experimental.zfl", arcadiaZdls)
        val first = AcceptanceFixtures.explore(loaded)
        val second = AcceptanceFixtures.explore(load("arcadia/today", "place-order-flow.experimental.zfl", arcadiaZdls))
        first.starts.forEach { start ->
            val graph = Json.parseToJsonElement(start.graphJson(first.flow)).jsonObject
            val nodes = graph["nodes"]!!.jsonArray.map { it.jsonObject.filterKeys { key -> key != "id" } }
            assertEquals(nodes.size, nodes.toSet().size, "${start.start}: ${nodes.size - nodes.toSet().size} nodes look like another")
            assertTrue(graph["edges"]!!.jsonArray.all { "diff" in it.jsonObject && "flowNodes" in it.jsonObject && "flowEdges" in it.jsonObject })
            assertEquals(start.graphJson(first.flow), second.starts.single { it.start == start.start }.graphJson(first.flow))
        }
        assertEquals(first.toJson(), second.toJson())
    }

    private fun assertDistinct(start: ZflStartExploration, flow: String = "F") {
        val nodes = Json.parseToJsonElement(start.graphJson(flow)).jsonObject["nodes"]!!.jsonArray.map { it.jsonObject.filterKeys { key -> key != "id" } }
        val same = nodes.withIndex().groupBy { it.value }.values.filter { it.size > 1 }
        assertEquals(emptyList(), same.map { group -> group.map { "s${it.index}" } }, "${same.map { it.first().value }}")
    }

    private val slowZdl = """
        @aggregate
        @lifecycle(field: status, initial: RESERVED)
        entity Reservation { orderId String required unique  status ReservationStatus }
        enum ReservationStatus { RESERVED, RELEASING, RELEASED }
        input StockInput { orderId String }
        service StockService for (Reservation) {
            @transition(from: RESERVED, to: RELEASING)
            @transition(from: RELEASING, to: RELEASED)
            slow(StockInput) Reservation
            @transition(from: RESERVED, to: RELEASED)
            release(StockInput) Reservation
        }
    """

    private fun slow(body: String, semantics: Semantics = Semantics()) = ZflFlowExplorer(semantics, enabled = emptySet()).explore(
        ExplorerFixtures.parse(
            """
            systems { Stock { service StockService { commands: slow, release, open } } }
            flow F {
                view V by Reservation.orderId { Reservation }
                start Go { orderId String }
                $body
                end { done: Done }
            }
            """,
        ),
        mapOf("Stock" to ZdlParser().parseModel(slowZdl)),
    ).starts.single()

    private val open = "when Go do open {\nservice Stock.StockService\nemits A, B\n}\n"

    @Test
    fun aContinuationTellsTheEventAndTheWhenThatStartedIt() {
        val start = slow(open + "when A, B do slow {\nservice Stock.StockService\nemits Done\n}")
        assertDistinct(start)
        val going = Json.parseToJsonElement(start.graphJson("F")).jsonObject["nodes"]!!.jsonArray.map { it.jsonObject }.filter { "continuations" in it }
        assertEquals(setOf("A", "B"), going.map { it["chosen"]!!.jsonArray.single().jsonObject["trigger"]!!.jsonPrimitive.content }.toSet())
        assertDistinct(slow(open + "when A do slow {\nservice Stock.StockService\nemits Done\n}\nwhen B do slow {\nservice Stock.StockService\nemits Done\n}"))
    }

    @Test
    fun aPendingDeliveryTellsTheWhenThatWillConsumeIt() {
        val start = slow(open + "when A do release {\nservice Stock.StockService\nemits Done\n}\nwhen A, B do release {\nservice Stock.StockService\nemits Done\n}")
        assertDistinct(start)
        assertEquals(2, start.states.flatMap { it.pending }.filter { it.event == "A" }.map { it.line }.toSet().size)
        assertDistinct(slow("when Go do open {\nservice Stock.StockService\nemits Done\n}\nwhen Go do open {\nservice Stock.StockService\nemits Done\n}"))
    }

    @Test
    fun twoTimersOfOneCommandAndEventLookDifferent() {
        val timer = "do release {\nservice Stock.StockService\nemits Done\n}\n"
        assertDistinct(slow("when Go do open {\nservice Stock.StockService\nemits A\n}\ntimer after A \"1 minute\" $timer timer after A \"2 minutes\" $timer"))
    }
}
