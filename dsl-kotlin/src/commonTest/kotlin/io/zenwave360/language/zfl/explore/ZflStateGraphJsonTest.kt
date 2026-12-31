package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zfl.explore.AcceptanceFixtures.arcadiaZdls
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.load
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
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

    private fun arcadia(semantics: Semantics) = AcceptanceFixtures.explore(load("arcadia/today", "place-order-flow.experimental.zfl", arcadiaZdls), semantics)

    /** With `rowChaining=steps`, as a state tells the outcome chosen when its command has a row to run yet (spec:dsl-kotlin/flow-explorer#fx-g9). */
    private val arcadia by lazy { arcadia(Semantics(rowChaining = RowChaining.STEPS)) }

    private fun graph(start: ZflStartExploration, flow: String = "F") = Json.parseToJsonElement(start.graphJson(flow)).jsonObject

    private fun edges(start: ZflStartExploration) = graph(start)["edges"]!!.jsonArray.map { it.jsonObject }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    @Test
    fun theStartOfTheArcadiaFlowIsOnTheLineOfItsKeyword() {
        val start = arcadia.starts.single { it.start == "StartOrderCheckout" }
        assertEquals(86, start.line)
        assertEquals(86, start.traceTo("s1").first().step.line)
    }

    @Test
    fun theStepsOfOneCommandTellTheOutcomeChosenAsTheNodeTheyReachDoes() {
        val start = arcadia.starts.single { it.start == "StartOrderCheckout" }
        val nodes = graph(start)["nodes"]!!.jsonArray.map { it.jsonObject }.associateBy { it.text("id") }
        val authorize = edges(start).filter { it["command"]?.jsonPrimitive?.content == "authorizePayment" && it.text("kind") == "delivery" }.groupBy { it.text("from") }.values.first()
        assertEquals(3, authorize.size)
        assertEquals(3, authorize.map { it.getValue("chosen").jsonObject.text("outcome") }.toSet().size)
        authorize.forEach { edge ->
            val chosen = edge.getValue("chosen").jsonObject
            assertEquals(setOf("command", "option", "outcome"), chosen.keys)
            val node = nodes.getValue(edge.text("to")).getValue("chosen").jsonArray.map { it.jsonObject }.single { it.text("command") == "authorizePayment" }
            assertEquals(chosen, JsonObject(node.filterKeys { it in chosen.keys }))
        }
        // a trace step says the same as its edge
        val reached = authorize.last()
        val step = ZflTraceStep(reached.text("to"), start.steps.single { it.from == reached.text("from") && it.to == reached.text("to") }).toJsonObject()
        assertEquals(reached["chosen"], step["chosen"])
    }

    @Test
    fun noTwoStepsOutOfAnArcadiaStateLookTheSame() = (arcadia.starts + arcadia(Semantics()).starts).forEach { start ->
        val same = edges(start).groupBy { edge -> edge.filterKeys { it != "to" } }.values.filter { it.size > 1 }
        assertEquals(emptyList(), same.map { group -> "${group.first().text("from")} to ${group.map { it.text("to") }}" }, start.start)
    }

    @Test
    fun aStepWithNothingToChooseSaysNothing() {
        val start = slow(open + "when A, B do slow {\nservice Stock.StockService\nemits Done\n}")
        assertTrue(edges(start).none { "chosen" in it })
    }

    companion object {
        fun assertDistinct(start: ZflStartExploration, flow: String = "F") {
            val nodes = Json.parseToJsonElement(start.graphJson(flow)).jsonObject["nodes"]!!.jsonArray.map { it.jsonObject.filterKeys { key -> key != "id" } }
            val same = nodes.withIndex().groupBy { it.value }.values.filter { it.size > 1 }
            assertEquals(emptyList(), same.map { group -> group.map { "s${it.index}" } }, "${same.map { it.first().value }}")
        }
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

    /** With `rowChaining=steps`, the way a command stops in the middle here: its rows run in steps of their own (spec:dsl-kotlin/flow-explorer#fx-g9). */
    private fun slow(body: String, semantics: Semantics = Semantics()) = ZflFlowExplorer(semantics.copy(rowChaining = RowChaining.STEPS), enabled = emptySet()).explore(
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

    @Test
    fun aContinuationTellsWhatItReadInAnEarlierStep() {
        val zfl = """
            systems {
                Stock { service StockService { commands: go, slow } }
                Pay { service PayService { commands: finish, getPayment } }
            }
            flow F {
                view V by Reservation.orderId { Reservation Payment.orderId }
                start Go { orderId String }
                when Go do go {
                    service Stock.StockService
                    call getPayment returns Payment
                    on { Payment: none } emits Done
                    call slow
                    emits Done
                }
                do slow { service Stock.StockService }
                do getPayment { service Pay.PayService }
                when Go do finish {
                    service Pay.PayService
                    emits Finished
                }
                end { done: Done, Finished }
            }
        """
        val pay = """
            @aggregate
            @lifecycle(field: status, initial: STARTED)
            entity Payment { orderId String required unique  status PaymentStatus }
            enum PaymentStatus { STARTED, DONE }
            input PayInput { orderId String }
            service PayService for (Payment) {
                @transition(from: STARTED, to: DONE)
                finish(PayInput) Payment
                getPayment(PayInput) Payment?
            }
        """
        val start = ZflFlowExplorer(Semantics(crossContextRead = CrossContextRead.STALE, rowChaining = RowChaining.STEPS), enabled = emptySet())
            .explore(ExplorerFixtures.parse(zfl), mapOf("Stock" to ZdlParser().parseModel(slowZdl), "Pay" to ZdlParser().parseModel(pay))).starts.single()
        assertDistinct(start)
        val read = start.states.filter { it.members["Payment"] == "DONE" && it.members["Reservation"] == "RELEASING" }.flatMap { it.chosen }.map { it.reads.single() }
        assertEquals(setOf<String?>("STARTED", "DONE"), read.map { it.state }.toSet())
    }
}
