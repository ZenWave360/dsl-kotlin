package io.zenwave360.language.zfl.explore

import io.zenwave360.language.eventflow.view.ZflToFlowGraphTransformer
import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.editing.ZflEditor
import io.zenwave360.language.zfl.formatter.ZflFormatter
import io.zenwave360.language.zfl.lint.ZflLinter
import io.zenwave360.language.zfl.lint.ZflZdlLinter
import io.zenwave360.language.zfl.semantic.Severity
import io.zenwave360.language.zfl.semantic.ZflCallStep
import io.zenwave360.language.zfl.semantic.ZflCallTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * spec:dsl-kotlin/zfl-language#zfl-x8: a call names a command of the flow, or `System.Service.command`, a command of a system's
 * ZDL whose effect is its `@transition` rows (spec:dsl-kotlin/flow-explorer#fx-r15).
 */
class ZflQualifiedCallTest {

    private val ordersZdl = """
        @aggregate
        @lifecycle(field: status, initial: PLACED)
        entity Order { orderId String required unique  status OrderStatus }
        enum OrderStatus { PLACED, CLOSED }
        input OrderInput { orderId String }
        service OrderService for (Order) {
            @transition(to: PLACED)
            place(OrderInput) Order
            @transition(from: PLACED, to: CLOSED)
            close(OrderInput) Order
        }
    """

    private val stockZdl = """
        @aggregate
        @lifecycle(field: status, initial: RESERVED)
        entity Reservation { orderId String required unique  status ReservationStatus }
        enum ReservationStatus { RESERVED, RELEASED, LOST }
        output StockLost { reason String }
        input StockInput { orderId String }
        service StockService for (Reservation) {
            @transition(to: RESERVED)
            reserve(StockInput) Reservation
            @transition(from: RESERVED, to: [RELEASED, LOST])
            @success(to: RELEASED)
            @failure(to: LOST, error: StockLost)
            release(StockInput) Reservation | StockLost
        }
        service AuditService for (Reservation) {
            @transition(from: RESERVED, to: LOST)
            reserve(StockInput) Reservation
        }
    """

    private val zdls = mapOf("Orders" to ZdlParser().parseModel(ordersZdl), "Stock" to ZdlParser().parseModel(stockZdl))

    private fun flow(place: String, close: String = "") = """
        systems {
            Orders { service OrderService }
            Stock { service StockService }
        }
        flow F {
            view V by Order.orderId { Order Reservation.orderId }
            start Go { orderId String }
            when Go do place {
                service Orders.OrderService
                $place
                emits Placed
            }
            when Placed do close {
                service Orders.OrderService
                $close
                emits Closed
            }
            end { completed: Closed }
        }
    """

    private fun lint(zfl: String) = ZflLinter().lint(zfl, "flow.zfl")
    private fun errors(zfl: String) = lint(zfl).diagnostics.filter { it.severity == Severity.ERROR }.map { it.message }
    private fun explore(zfl: String) = ZflFlowExplorer(enabled = setOf("E5", "E6", "E8")).explore(ExplorerFixtures.parse(zfl), zdls)

    private val qualified = flow("call Stock.StockService.reserve", "call Stock.StockService.release returns Reservation\non { Reservation: not RELEASED } noop")

    @Test
    fun aQualifiedCallKeepsItsSystemServiceAndCommandInEveryForm() {
        val calls = lint(flow("async call Stock.StockService.reserve", "call Stock.StockService.release returns Reservation\non StockLost call Stock.StockService.reserve\non { Reservation: LOST } call Stock.StockService.release"))
            .model.flows.single().commands.associate { it.name to it.steps.filterIsInstance<ZflCallStep>() }
        val reserve = ZflCallTarget("Stock", "StockService", "reserve")
        val release = ZflCallTarget("Stock", "StockService", "release")
        val async = calls.getValue("place").single()
        assertEquals(listOf("Stock.StockService.reserve", true, reserve), listOf(async.action, async.async, async.target))
        val (first, guarded) = calls.getValue("close")
        assertEquals(listOf(release, "Reservation"), listOf(first.target, first.returns))
        assertEquals(reserve, first.handlers.single().chainedCall!!.target)
        assertEquals(listOf(release, "Reservation: LOST"), listOf(guarded.target, guarded.condition!!.text))
    }

    @Test
    fun anUnqualifiedNameTheFlowDoesNotDeclareIsAnErrorForCallAndAsyncCall() {
        assertEquals(emptyList(), errors(qualified))
        assertEquals(listOf("Action 'place' calls unknown action 'reserve'."), errors(flow("call reserve")))
        assertEquals(listOf("Action 'place' calls unknown action 'reserve'."), errors(flow("async call reserve")))
        val declared = lint(flow("call Orders.OrderService.close")).diagnostics.single { it.severity == Severity.WARNING && "declares" in it.message }
        assertEquals("Action 'place' calls 'Orders.OrderService.close', which the flow declares: write 'call close'.", declared.message)
    }

    @Test
    fun theCrossFileLinterChecksThatTheMethodExistsAndWhatItReturns() {
        fun found(zfl: String) = ZflZdlLinter().lint(lint(zfl).model, zdls).map { it.message }
        // the method is there and returns what the call says; that it may fail is an information
        assertEquals(
            listOf("'close' calls 'Stock.StockService.release', which may fail: StockLost, and no 'on' of the call handles it."),
            found(qualified).filter { "calls" in it || "returns" in it },
        )
        assertTrue("'place' calls 'Stock.StockService.hold', but the ZDL of 'Stock' has no service 'StockService' with a method 'hold'." in found(flow("call Stock.StockService.hold")))
        assertTrue("'place' calls 'Stock.AuditService.release', but the ZDL of 'Stock' has no service 'AuditService' with a method 'release'." in found(flow("async call Stock.AuditService.release")))
        assertTrue(found(flow("call Stocks.StockService.reserve")).any { it.startsWith("System 'Stocks' has no ZDL") })
        assertTrue("Call 'Orders.OrderService.close' returns 'Reservation', but its ZDL method returns 'Order'." in found(flow("call Orders.OrderService.close returns Reservation")))
    }

    @Test
    fun aQualifiedCallTakesItsEffectFromTheRowsOfItsServiceAndTheCallerGoesOn() {
        // Go; place; close, which releases or loses the reservation
        val exploration = explore(qualified)
        val start = exploration.starts.single()
        assertEquals(emptyList(), start.incomplete)
        val place = start.steps.single { it.command == "place" }
        assertEquals(mapOf("Order" to "none→PLACED", "Reservation" to "none→RESERVED"), place.diff)
        assertEquals(listOf("Placed"), place.emits)
        assertTrue("command:Stock.StockService.reserve" in place.flowNodes, "${place.flowNodes}")
        assertTrue(start.steps.any { it.command == "close" && it.diff["Reservation"] == "RESERVED→RELEASED" && it.emits == listOf("Closed") }, "${start.steps}")
        // the rows of another service of the system are not the ones of the call, nor the flow's to reach
        assertTrue(exploration.findings.none { "AuditService" in it.message || "from RESERVED to LOST" in it.message }, "${exploration.findings.map { it.message }}")
    }

    @Test
    fun anAsyncQualifiedCallIsAStepOfItsOwnWithTheRowsOfItsZdl() {
        val zfl = flow("emits Placed").replace("emits Placed\n                emits Placed", "async call Stock.StockService.reserve\n                emits Placed")
        val start = ZflFlowExplorer(Semantics(afterAsyncCall = AfterAsyncCall.SAME_STEP), enabled = emptySet()).explore(ExplorerFixtures.parse(zfl), zdls).starts.single()
        // Go; Placed and the call, each pending or done: 1 + 2 * 2 states, 1 + 4 steps
        assertEquals(5 to 5, start.states.size to start.steps.size)
        val calls = start.steps.filter { it.kind == ZflStepKind.ASYNC_CALL }
        assertEquals(setOf(mapOf("Reservation" to "none→RESERVED")), calls.map { it.diff }.toSet())
        assertEquals(setOf<Int?>(ExplorerFixtures.lineOf(zfl, "async call")), calls.map { it.line }.toSet())
    }

    @Test
    fun aFailureOfAQualifiedCallThatAnOnHandlesIsABranchWithTheStateItDeclares() {
        val start = explore(flow("call Stock.StockService.reserve", "call Stock.StockService.release\non StockLost emits Closed")).starts.single()
        val closed = start.steps.filter { it.command == "close" }
        assertTrue(closed.any { it.diff["Reservation"] == "RESERVED→LOST" && "Stock.StockService.release failure (StockLost)" in it.outcomes }, "$closed")
        assertTrue(closed.any { it.diff["Reservation"] == "RESERVED→RELEASED" }, "$closed")
    }

    @Test
    fun theGraphTheFormatterAndTheEditorKnowTheQualifiedName() {
        val node = ZflToFlowGraphTransformer().transform(lint(qualified).model).nodes.single { it.id == "command:Stock.StockService.reserve" }
        assertEquals(listOf<String?>("reserve", "Stock", "StockService"), listOf(node.label, node.system, node.service))
        assertTrue("call Stock.StockService.release returns Reservation" in ZflFormatter().format(qualified))
        // renaming a command of the flow does not touch a command of another system with its name
        val renamed = ZflEditor().renameCommand(flow("call Orders.OrderService.close"), "F", "close", "finish")
        assertTrue(renamed.accepted, "$renamed")
        assertTrue(renamed.edits.size == 1, "${renamed.edits}")
        assertNull(lint(qualified).model.flows.single().commands.firstOrNull { it.name.contains("reserve") })
    }

    private val auditZdl = """
        @aggregate
        @lifecycle(field: status, initial: RESERVED)
        entity Reservation { orderId String required unique  status ReservationStatus }
        enum ReservationStatus { RESERVED, RELEASED, LOST }
        output LookupFailed { reason String }
        output ReleaseFailed { reason String }
        event StockReleased { orderId String }
        input StockInput { orderId String }
        service StockService for (Reservation) {
            @transition(from: RESERVED, to: RELEASED)
            release(StockInput) Reservation | ReleaseFailed withEvents StockReleased
            getReservation(StockInput) Reservation? | LookupFailed
        }
    """

    private fun closing(lines: String, end: String = "completed: Closed", enabled: Set<String> = setOf("E1", "E3")) =
        ZflFlowExplorer(enabled = enabled).explore(ExplorerFixtures.parse(flow("", lines).replace("end { completed: Closed }", "end { $end }")),
            mapOf("Orders" to ZdlParser().parseModel(ordersZdl), "Stock" to ZdlParser().parseModel(auditZdl))).starts.single()

    @Test
    fun anOnOfAnEventTheZdlDeclaresIsASuccessAndTheRowIsTaken() {
        // spec:dsl-kotlin/zfl-language#zfl-x8: the effect is the @transition row; only a declared error is a failure
        val start = closing("call Stock.StockService.release\non StockReleased emits Paid\non ReleaseFailed emits Late", "paid: Paid { Reservation: RELEASED }\nlate: Late { Reservation: RESERVED }\ncompleted: Closed")
        assertEquals(emptyList(), start.findings.map { it.message })
        assertEquals(setOf("Paid" to "RESERVED→RELEASED", "Late" to null), start.steps.filter { it.command == "close" }.map { it.emits.single() to it.diff["Reservation"] }.toSet())
    }

    @Test
    fun aDeclaredFailureThatNoOnHandlesIsABranchWithoutTheStateRead() {
        // spec:dsl-kotlin/flow-explorer#fx-r15: with the state read the noop takes it, without it the command goes on
        val start = closing("call Stock.StockService.getReservation returns Reservation\non { Reservation: not none } noop(\"there\")", enabled = emptySet())
        val closes = start.steps.filter { it.command == "close" }
        assertEquals(setOf(emptyList(), listOf("Closed")), closes.map { it.emits }.toSet())
        assertEquals(listOf("there"), closes.mapNotNull { it.noop?.reason })
    }

    private val rowsZdl = """
        @aggregate
        @lifecycle(field: status, initial: RESERVED)
        entity Reservation { orderId String required unique  status ReservationStatus }
        enum ReservationStatus { RESERVED, RELEASING, RELEASED, LOST }
        output ReleaseFailed { reason String }
        event StockReleased { orderId String }
        event StockLost { orderId String }
        event StockTaken { orderId String }
        input StockInput { orderId String }
        service StockService for (Reservation) {
            ROWS
        }
    """

    /** What each event of close, but the one it always may emit, finds the reservation in, at rest. */
    private fun explored(rows: String, lines: String, semantics: Semantics = Semantics()): ZflStartExploration {
        val zfl = flow("", lines).replace("end { completed: Closed }", "end { ${if ("Paid" in lines) "paid: Paid" else ""}\nlate: Late\ncompleted: Closed }")
        val start = ZflFlowExplorer(semantics, enabled = setOf("E5")).explore(ExplorerFixtures.parse(zfl), mapOf("Orders" to ZdlParser().parseModel(ordersZdl), "Stock" to ZdlParser().parseModel(rowsZdl.replace("ROWS", rows)))).starts.single()
        assertEquals(emptyList(), start.incomplete)
        val left = start.steps.map { it.from }.toSet()
        assertEquals(emptyList(), start.states.filter { !it.atRest && it.id !in left }.map { it.id })
        return start
    }

    private fun reached(rows: String, lines: String, semantics: Semantics = Semantics()): Set<Pair<String, String>> =
        explored(rows, lines, semantics).atRest.flatMap { state -> (state.ends - "Closed").map { it to state.members.getValue("Reservation") } }.toSet()

    private val chained = "@transition(from: RESERVED, to: RELEASING)\n@transition(from: RELEASING, to: [RELEASED, LOST])\n"
    private val method = "release(StockInput) Reservation | ReleaseFailed withEvents StockReleased"
    private val eachAnswer = "call Stock.StockService.release\non StockReleased emits Paid\non ReleaseFailed emits Late"

    @Test
    fun eachAnswerOfAQualifiedCallWhoseRowsChainEndsWhereItsOutcomeSays() {
        val outcomes = "@success(to: RELEASED, events: StockReleased)\n@failure(from: RELEASING, to: LOST, error: ReleaseFailed)\n"
        listOf(RowChaining.STEPS, RowChaining.CHAINED).forEach { chaining ->
            assertEquals(setOf("Paid" to "RELEASED", "Late" to "LOST"), reached(outcomes + chained + method, eachAnswer, Semantics(rowChaining = chaining)), "$chaining")
        }
        // a call takes one row, which leads to neither outcome: nothing is left to answer (spec:dsl-kotlin/command-outcomes#co-r9)
        val refused = explored(outcomes + chained + method, eachAnswer)
        assertEquals(setOf(listOf("Closed") to "RESERVED"), refused.atRest.map { it.ends to it.members.getValue("Reservation") }.toSet())
        assertEquals(listOf("E5"), refused.findings.map { it.check })
        assertTrue("Reservation is RESERVED" in refused.findings.single().message, refused.findings.single().message)
        val steps = Semantics(rowChaining = RowChaining.STEPS)
        // a failure with no `from` is of the row that has its `to`
        assertEquals(setOf("Paid" to "RELEASED", "Late" to "LOST"), reached(outcomes.replace("from: RELEASING, ", "") + chained + method, eachAnswer, steps))
        // and one with no `to` leaves the state where it happens
        assertEquals(setOf("Paid" to "RELEASED", "Late" to "RELEASING"), reached(outcomes.replace("to: LOST, ", "") + chained + method, eachAnswer, steps))
        assertEquals(setOf("Paid" to "RELEASED", "Late" to "RESERVED"), reached(outcomes.replace("from: RELEASING, to: LOST, ", "from: RESERVED, ") + chained + method, eachAnswer, steps))
    }

    @Test
    fun aSuccessEventThatNoOnHandlesStillSaysWhereItsRowGoes() {
        val row = "@transition(from: RESERVED, to: [RELEASED, LOST])\nrelease(StockInput) Reservation withEvents "
        // StockReleased fires the on, so the command only goes on with StockLost
        assertEquals(setOf("Paid" to "RELEASED", "Late" to "LOST"), reached(row + "[StockReleased | StockLost]", "call Stock.StockService.release\non StockReleased emits Paid\nemits Late"))
        assertEquals(setOf("Late" to "RELEASED"), reached(row + "StockReleased", "call Stock.StockService.release\nemits Late"))
        // an event that names no state of the rows says nothing
        assertEquals(setOf("Late" to "RELEASED", "Late" to "LOST"), reached(row + "StockTaken", "call Stock.StockService.release\nemits Late"))
    }
}
