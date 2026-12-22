package io.zenwave360.language.zfl.explore

import io.zenwave360.language.eventflow.view.ZflToFlowGraphTransformer
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.arcadiaZdls
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.load
import io.zenwave360.language.zfl.explore.ExplorerFixtures.authorize
import io.zenwave360.language.zfl.explore.ExplorerFixtures.parse
import io.zenwave360.language.zfl.semantic.ZflSemanticModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * spec:dsl-kotlin/flow-explorer#fx-r13, spec:dsl-kotlin/flow-explorer#fx-r17: the nodes and edges of a step are what it did: its trigger, its
 * command, the calls it made, the events it emitted and the `noop` it took.
 */
class ZflStepFlowIdsTest {

    private fun shop(body: String, end: String, semantics: Semantics = Semantics()) =
        ExplorerFixtures.explore(ExplorerFixtures.flow(body, end), semantics).starts.single()

    private fun plain(body: String, end: String, semantics: Semantics = Semantics()): ZflStartExploration {
        val zfl = """
            systems { Shop { service ShopService } }
            flow F {
                start Go { orderId String }
                $body
                end { $end }
            }
        """
        return ZflFlowExplorer(semantics, enabled = emptySet()).explore(parse(zfl), emptyMap()).starts.single()
    }

    private fun ZflExploredStep.nodes(type: String) = flowNodes.filter { it.startsWith("$type:") }.map { it.substringAfter(':') }.toSet()

    /** The edges of a step from a command, as `from>to`. */
    private fun ZflExploredStep.fromCommands() = flowEdges.mapNotNull { Regex("""^from\[command:([^\]]+)\]to\[([^\]]+)\]""").find(it) }.map { "${it.groupValues[1]}>${it.groupValues[2]}" }.toSet()

    @Test
    fun aCommandOutsideItsFromLightsNoEvent() {
        // capturePayment on a payment that is DECLINED
        val start = shop(authorize + "when PaymentDeclined do capturePayment {\nservice Shop.PaymentService\nemits PaymentCaptured\n}", "done: PaymentCaptured")
        val silent = start.steps.single { it.command == "capturePayment" }
        assertEquals(emptyList(), silent.emits)
        assertEquals(setOf("PaymentDeclined"), silent.nodes("event"))
        assertEquals(setOf("capturePayment"), silent.nodes("command"))
        assertEquals(emptySet(), silent.fromCommands())
    }

    @Test
    fun aCommandOutsideItsFromIsOneStepWhateverItWouldHaveEmitted() {
        val start = shop(authorize + "when PaymentDeclined do voidPayment {\nservice Shop.PaymentService\nemits PaymentVoided\nemits PaymentVoidFailed\n}", "done: PaymentVoided, PaymentVoidFailed")
        val silent = start.steps.single { it.command == "voidPayment" }
        assertEquals(setOf("PaymentDeclined"), silent.nodes("event"))
    }

    @Test
    fun aSilentCalleeIsACallMadeThatEmitsNothing() {
        val start = shop(
            authorize + "when PaymentDeclined do cancelOrder {\nservice Shop.OrderService\ncall capturePayment\nemits OrderCancelled\n}\ndo capturePayment {\nservice Shop.PaymentService\nemits PaymentCaptured\n}",
            "cancelled: OrderCancelled\ncaptured: PaymentCaptured",
        )
        val cancel = start.steps.single { it.command == "cancelOrder" }
        assertEquals(setOf("PaymentDeclined", "OrderCancelled"), cancel.nodes("event"))
        assertEquals(setOf("cancelOrder", "capturePayment"), cancel.nodes("command"))
        assertEquals(setOf("cancelOrder>command:capturePayment", "cancelOrder>event:OrderCancelled"), cancel.fromCommands())
    }

    @Test
    fun aCallARejectedOrSilentCommandDidNotMakeIsNotLit() {
        // cancelOrder finds the order CANCELLED: it does nothing, nor does what it calls
        val cancel = "do cancelOrder {\nservice Shop.OrderService\ncall notifyCustomer\nemits OrderCancelled\n}"
        val body = "when OrderPlaced $cancel\nwhen OrderCancelled $cancel\ndo notifyCustomer {\nservice Shop.NotificationService\nemits CustomerNotified\n}"
        val outside = shop(body, "cancelled: OrderCancelled\nnotified: CustomerNotified").steps.first { it.trigger == "OrderCancelled" }
        assertTrue(outside.assumed.single().startsWith("outsideFrom"), "${outside.assumed}")
        assertEquals(setOf("OrderCancelled"), outside.nodes("event"))
        assertEquals(setOf("cancelOrder"), outside.nodes("command"))
        // the same where the ZDL declares the rejection
        val zdl = ExplorerFixtures.shopZdl.replace("cancelOrder(OrderInput) Order", "@failure(from: CANCELLED, error: AlreadyCancelled)\n            cancelOrder(OrderInput) Order")
        val rejected = ExplorerFixtures.explore(ExplorerFixtures.flow(body, "cancelled: OrderCancelled\nnotified: CustomerNotified"), zdl = zdl).starts.single().steps.first { it.trigger == "OrderCancelled" }
        assertTrue(rejected.assumed.any { it.startsWith("rejected") }, "${rejected.assumed}")
        assertEquals(setOf("OrderCancelled"), rejected.nodes("event"))
        assertEquals(setOf("cancelOrder"), rejected.nodes("command"))
    }

    @Test
    fun onlyTheCallsMadeAreEdges() {
        // open calls first and second; second calls first only from its own `when`, which this step does not run
        val body = """
            when Go do open {
                service Shop.ShopService
                call first
                call second
                emits Opened
            }
            do first { service Shop.ShopService }
            do second { service Shop.ShopService }
            when Opened do first {
                service Shop.ShopService
                call second
                emits Done
            }
        """
        val start = plain(body, "done: Done")
        assertEquals(setOf("open>command:first", "open>command:second", "open>event:Opened"), start.steps.single { it.command == "open" }.fromCommands())
        assertEquals(setOf("first>command:second", "first>event:Done"), start.steps.single { it.command == "first" }.fromCommands())
    }

    @Test
    fun theResponseOfACallIsNotTheEventOfTheSameName() {
        val body = """
            when Go do open {
                service Shop.ShopService
                call check
                emits Opened
            }
            do check {
                service Shop.ShopService
                response Checked
            }
            when Opened do audit {
                service Shop.ShopService
                emits Checked
            }
        """
        val start = plain(body, "checked: Checked")
        val open = start.steps.single { it.command == "open" }
        assertEquals(setOf("Go", "Opened"), open.nodes("event"))
        assertEquals(setOf("Checked"), open.nodes("readModel"))
        val audit = start.steps.single { it.command == "audit" }
        assertEquals(setOf("Opened", "Checked"), audit.nodes("event"))
        assertEquals(emptySet(), audit.nodes("readModel"))
    }

    @Test
    fun theResponseOfAnAsyncCallIsNotLitAsItGoesNowhere() {
        // spec:dsl-kotlin/flow-explorer#fx-b3
        val start = plain("when Go do open {\nservice Shop.ShopService\nasync call notify\n}\ndo notify {\nservice Shop.ShopService\nresponse Notified\n}", "notified: Notified")
        val notify = start.steps.single { it.kind == ZflStepKind.ASYNC_CALL }
        assertEquals(listOf("command:notify"), notify.flowNodes)
        assertEquals(setOf("open>command:notify"), notify.fromCommands())
        // an event it emits is
        val emitting = plain("when Go do open {\nservice Shop.ShopService\nasync call notify\n}\ndo notify {\nservice Shop.ShopService\nemits Notified\n}", "notified: Notified")
        assertEquals(setOf("Notified"), emitting.steps.single { it.kind == ZflStepKind.ASYNC_CALL }.nodes("event"))
    }

    @Test
    fun aHalfDoneJoinLightsTheEventItTookOnly() {
        val start = plain("when Go do open {\nservice Shop.ShopService\nemits A, B\n}\nwhen A and B do close {\nservice Shop.ShopService\nemits Closed\n}", "closed: Closed")
        start.steps.filter { it.join != null }.also { assertEquals(2, it.size) }.forEach { taken ->
            assertEquals(setOf(taken.trigger), taken.nodes("event"))
            assertEquals(emptySet(), taken.nodes("command"))
            assertEquals(emptySet(), taken.fromCommands())
        }
    }

    @Test
    fun aCallANoopUndoesIsLitWithoutItsEvent() {
        val body = """
            when OrderPlaced do confirmOrder {
                service Shop.OrderService
                call notifyCustomer
                on { Notification: SENT } noop("told")
                emits OrderConfirmed
            }
            do notifyCustomer {
                service Shop.OrderService
                emits CustomerNotified
            }
        """
        val noop = shop(body, "confirmed: OrderConfirmed\nnotified: CustomerNotified").steps.first { it.noop != null }
        assertEquals(emptyList(), noop.emits)
        assertEquals(setOf("OrderPlaced"), noop.nodes("event"))
        assertEquals(setOf("confirmOrder", "notifyCustomer"), noop.nodes("command"))
        assertEquals(setOf("confirmOrder>command:notifyCustomer", "confirmOrder>noop:confirmOrder:1"), noop.fromCommands())
    }

    // ---- over the fixtures

    /** What a step says it did and what it lights are the same: its events, one way and the other, and nothing it takes from a silent command. */
    private fun assertLitIsDone(name: String, loaded: AcceptanceFixtures.Loaded, exploration: ZflExploration) {
        val graph = ZflToFlowGraphTransformer().transform(ZflSemanticModel(listOf(loaded.flow), emptyMap(), emptyMap()))
        val known = graph.nodes.map { it.id }.toSet()
        exploration.starts.forEach { start ->
            start.steps.forEach { step ->
                val done = (step.emits + listOfNotNull(step.trigger)).toSet()
                assertEquals(done.filter { "event:$it" in known }.toSet(), step.nodes("event"), "$name ${start.start} ${step.from}→${step.to} ${step.command}")
            }
        }
    }

    @Test
    fun everyEventAnArcadiaStepLightsIsItsTriggerOrOneItEmits() = arcadia.forEach { (name, explored) -> assertLitIsDone(name, explored.first, explored.second) }

    @Test
    fun everyEventAPistaAbertaStepLightsIsItsTriggerOrOneItEmits() = AcceptanceFixtures.pistaFlows.forEach { name ->
        val loaded = load("pista-aberta", "$name.zfl")
        assertLitIsDone(name, loaded, AcceptanceFixtures.explore(loaded))
    }

    @Test
    fun cancelFulfillmentOnAFulfillmentThatDoesNotExistCancelsNone() {
        val found = arcadia.getValue("today/place-order-flow.experimental.zfl").second.starts.flatMap { it.steps }
            .filter { step -> step.command == "cancelFulfillment" && step.found.any { it.check == ZflExplorationChecks.E8 } }
        assertTrue(found.isNotEmpty())
        found.forEach { assertTrue("event:FulfillmentCancelled" !in it.flowNodes && it.emits.isEmpty(), "${it.flowNodes}") }
    }

    /** spec:dsl-kotlin/flow-explorer#fx-ac8 */
    @Test
    fun noTwoNodesOfAnArcadiaGraphLookTheSame() = arcadia.values.forEach { (_, exploration) ->
        exploration.starts.forEach { ZflStateGraphJsonTest.assertDistinct(it, exploration.flow) }
    }

    companion object {
        /** Every Arcadia flow of the fixtures, explored once for all the tests. */
        private val arcadia: Map<String, Pair<AcceptanceFixtures.Loaded, ZflExploration>> by lazy {
            listOf(
                "today" to "place-order-flow.experimental.zfl", "today" to "place-order-flow.zfl", "noop" to "place-order-flow.experimental.zfl",
                "report-rev" to "place-order-flow.zfl", "report-rev" to "place-order-flow.explorable.zfl", "report-rev" to "place-order-flow.repaired.zfl",
            ).associate { (dir, file) -> "$dir/$file" to load("arcadia/$dir", file, arcadiaZdls).let { it to AcceptanceFixtures.explore(it) } }
        }
    }
}
