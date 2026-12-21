package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zfl.explore.AcceptanceFixtures.arcadiaZdls
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.load
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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
}
