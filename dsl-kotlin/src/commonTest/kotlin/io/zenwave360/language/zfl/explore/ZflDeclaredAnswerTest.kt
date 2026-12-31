package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.explore.ExplorerFixtures.parse
import io.zenwave360.language.zfl.walk.ZflLifecycleWalker
import io.zenwave360.language.zfl.walk.ZflVariantWalk
import io.zenwave360.language.zfl.walk.ZflWalkCheck
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * spec:dsl-kotlin/command-outcomes#co-r10, spec:dsl-kotlin/flow-explorer#fx-r15: a command called in a state it rejects answers what
 * its ZDL declares for that state, and only when it declares nothing does it return none and emit nothing. The reservation is
 * RELEASED from the start and confirmStock leaves only RESERVED.
 */
class ZflDeclaredAnswerTest {

    private val ordersZdl = """
        @aggregate
        @lifecycle(field: status, initial: CREATED)
        entity Order { orderId String required unique  status OrderStatus }
        enum OrderStatus { CREATED, CONFIRMED, REJECTED, CANCELLED }
        input OrderInput { orderId String }
        service OrderService for (Order) {
            @transition(from: CREATED, to: [CONFIRMED, REJECTED])
            confirmOrder(OrderInput) Order
            @transition(from: [CREATED, CONFIRMED], to: CANCELLED)
            cancelOrder(OrderInput) Order
            shipOrder(OrderInput) Order
        }
    """

    private fun stockZdl(outcomes: String, initial: String) = """
        @aggregate
        @lifecycle(field: status, initial: $initial)
        entity Reservation { orderId String required unique  status ReservationStatus }
        enum ReservationStatus { RESERVED, CONFIRMED, RELEASED }
        input StockInput { orderId String }
        output StockResult { held Boolean }
        event StockConfirmed { orderId String }
        event StockRefused { orderId String }
        service StockService for (Reservation) {
            $outcomes
            @transition(from: RESERVED, to: CONFIRMED)
            confirmStock(StockInput) StockResult | StockNotHeld withEvents [StockConfirmed | StockRefused]
            @transition(from: RESERVED, to: RELEASED)
            releaseStock(StockInput) Reservation
        }
    """

    private fun zdls(outcomes: String, initial: String) =
        mapOf("Orders" to ZdlParser().parseModel(ordersZdl), "Stock" to ZdlParser().parseModel(stockZdl(outcomes, initial)))

    /** confirmOrder with the lines [call], and confirmStock with the lines [stock]. */
    private fun flow(call: String, stock: String, more: String = "", end: String = "") = """
        systems {
            Orders { service OrderService { commands: confirmOrder, cancelOrder, shipOrder } }
            Stock { service StockService { commands: confirmStock, releaseStock } }
        }
        flow F {
            view V by Order.orderId { Order Reservation.orderId }
            start Go { orderId String }
            when Go do confirmOrder {
                service Orders.OrderService
                $call
                emits OrderConfirmed
            }
            ${if (stock.isEmpty()) "" else "do confirmStock {\nservice Stock.StockService\n$stock\n}"}
            $more
            end { ${if (more.isEmpty()) "confirmed: OrderConfirmed" else ""}
                ${if (more.isEmpty()) "rejected: OrderRejected" else ""}
                $end
            }
        }
    """

    /** What confirmOrder emits in each of its steps, and the finding of the call, if any. */
    private fun explored(zfl: String, outcomes: String, initial: String = "RELEASED"): Pair<Set<Set<String>>, List<String>> {
        val start = ZflFlowExplorer(enabled = setOf("E5")).explore(parse(zfl), zdls(outcomes, initial)).starts.single()
        assertEquals(emptyList(), start.incomplete)
        val left = start.steps.map { it.from }.toSet()
        assertEquals(emptyList(), start.states.filter { !it.atRest && it.id !in left }.map { it.id })
        return start.steps.filter { it.command == "confirmOrder" }.map { it.emits.toSet() }.toSet() to start.findings.map { it.check }
    }

    private fun walked(zfl: String, outcomes: String, end: String): List<ZflVariantWalk> =
        ZflLifecycleWalker().walk(parse(zfl), zdls(outcomes, "RELEASED"))!!.variants.filter { it.outcome == end }.also { assertTrue(it.isNotEmpty()) }

    /** The states of Order at rest in the walks of these variants. */
    private fun List<ZflVariantWalk>.orders() = flatMap { it.walks }.flatMap { it.atRest.getValue("Order") }.toSet()

    private val events = flow("call confirmStock\non StockRefused emits OrderRejected", "emits StockConfirmed\nemits response StockRefused")
    private val answers = flow("call confirmStock\non StockNotHeld emits OrderRejected", "emits StockConfirmed\nresponse StockHeld\nresponse StockNotHeld")

    private val rejected = setOf(setOf("OrderRejected"))
    private val confirmed = setOf(setOf("OrderConfirmed"))

    @Test
    fun aDeclaredRejectionEmitsItsEventsAndNoOtherBranchIsExplored() {
        val outcomes = "@success(to: CONFIRMED, events: StockConfirmed)\n@failure(from: RELEASED, events: StockRefused)"
        assertEquals(setOf(setOf("StockRefused", "OrderRejected")) to emptyList(), explored(events, outcomes))
        // where the row applies nothing changes
        assertTrue(setOf("StockConfirmed", "OrderConfirmed") in explored(events, outcomes, initial = "RESERVED").first)
        // the walk: only the variant of the rejection can happen
        assertEquals(emptySet(), walked(events, outcomes, "confirmed").orders())
        assertEquals(setOf("REJECTED"), walked(events, outcomes, "rejected").orders())
        assertEquals(emptyList(), walked(events, outcomes, "rejected").flatMap { it.findings })
    }

    @Test
    fun aDeclaredFailureIsTheAnswerOfTheCallAndItsOnFires() {
        // by the name of the error, or by the only failure the caller handles when the result has no name in the flow
        listOf("error: StockNotHeld", "returns: StockResult").forEach { answer ->
            val outcomes = "@success(to: CONFIRMED, events: StockConfirmed)\n@failure(from: RELEASED, $answer)"
            assertEquals(rejected to emptyList(), explored(answers, outcomes), answer)
            assertEquals(emptySet(), walked(answers, outcomes, "confirmed").orders(), answer)
            assertEquals(setOf("REJECTED"), walked(answers, outcomes, "rejected").orders(), answer)
        }
        // a command the flow does not declare, too
        val qualified = flow("call Stock.StockService.confirmStock\non StockNotHeld emits OrderRejected", "")
        assertEquals(rejected to emptyList(), explored(qualified, "@failure(from: RELEASED, error: StockNotHeld)"))
        assertEquals(confirmed to listOf("E5"), explored(qualified, ""))
    }

    @Test
    fun whenNothingIsDeclaredTheCalleeAnswersNothingAndTheCallerGoesOn() {
        assertEquals(confirmed to listOf("E5"), explored(events, ""))
        assertEquals(confirmed to listOf("E5"), explored(answers, ""))
        val walk = walked(answers, "", "confirmed")
        assertEquals(setOf("CONFIRMED"), walk.orders())
        assertEquals(setOf(ZflWalkCheck.COMMAND_IN_WRONG_STATE), walk.flatMap { it.findings }.map { it.check }.toSet())
        // a rejection that declares no event, error or result is declared, so not E5, and answers nothing either
        assertEquals(confirmed to emptyList(), explored(answers, "@failure(from: RELEASED)"))
    }

    @Test
    fun aRejectionThatReturnsTheMemberOfTheCallBringsItAsItIs() {
        val zfl = flow(
            "call confirmStock returns Reservation\non { Reservation: RELEASED } emits OrderRejected\non { Reservation: none } emits OrderCancelled", "emits StockConfirmed",
            end = "cancelled: OrderCancelled",
        )
        assertEquals(rejected to emptyList(), explored(zfl, "@failure(from: RELEASED, returns: Reservation)"))
        assertEquals(setOf(setOf("OrderCancelled")) to listOf("E5"), explored(zfl, ""))
        assertEquals(setOf("REJECTED"), walked(zfl, "@failure(from: RELEASED, returns: Reservation)", "rejected").orders())
    }

    @Test
    fun inTheWalkATimerThatDoesNothingRunsNothing() {
        val zfl = flow(
            "", "", more = """
            when OrderConfirmed do shipOrder {
                service Orders.OrderService
                emits Shipped
            }
            timer after OrderConfirmed "5 minutes" do releaseStock {
                service Stock.StockService
                emits StockReleased
            }
            when StockReleased do cancelOrder {
                service Orders.OrderService
                emits OrderCancelled
            }
            """, end = "shipped: Shipped\ncancelled: OrderCancelled",
        )
        fun fired(initial: String) = ZflLifecycleWalker().walk(parse(zfl), zdls("", initial))!!.variants.single { it.outcome == "shipped" }.walks.single { it.timer != null }
        assertEquals(listOf("confirmOrder", "releaseStock", "cancelOrder", "shipOrder"), fired("RESERVED").steps.map { it.command })
        assertEquals(listOf("confirmOrder", "releaseStock", "shipOrder"), fired("RELEASED").steps.map { it.command })
        assertEquals(listOf("CONFIRMED"), fired("RELEASED").atRest["Order"])
    }

    @Test
    fun everyRejectionDeclaredForAStateIsExplored() {
        val zfl = flow("call confirmStock\non StockNotHeld emits OrderRejected\non StockClosed emits OrderCancelled", "emits StockConfirmed\nresponse StockNotHeld\nresponse StockClosed", end = "cancelled: OrderCancelled")
        val both = listOf("@failure(from: RELEASED, error: StockNotHeld)", "@failure(from: RELEASED, error: StockClosed)")
        listOf(both, both.reversed()).forEach { outcomes ->
            assertEquals(setOf(setOf("OrderRejected"), setOf("OrderCancelled")) to emptyList(), explored(zfl, outcomes.joinToString("\n")))
            assertEquals(setOf("REJECTED"), walked(zfl, outcomes.joinToString("\n"), "rejected").orders())
            assertEquals(1, walked(zfl, outcomes.joinToString("\n"), "cancelled").sumOf { it.walks.size })
        }
        // one the flow has no branch for answers nothing, and is a branch too
        assertEquals(setOf(setOf("OrderRejected"), setOf("OrderConfirmed")) to emptyList(), explored(zfl, "@failure(from: RELEASED, error: StockNotHeld)\n@failure(from: RELEASED, error: Unknown)"))
    }
}
