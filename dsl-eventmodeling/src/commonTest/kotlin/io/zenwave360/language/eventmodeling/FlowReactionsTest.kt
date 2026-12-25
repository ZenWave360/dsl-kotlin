package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.Fixture.errors
import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.lint.ZflFile
import io.zenwave360.language.zfl.ZflParser
import kotlin.test.Test
import kotlin.test.assertEquals

/** A step may stand for a whole flow (spec:flows/event-modeling#em-r13), and automatic work has its detail in one (spec:flows/event-modeling#em-r10). */
class FlowReactionsTest {

    private fun flow(body: String, shop: String = "@zdl(\"../models/shop.zdl\")\n Shop", bank: String = "@zdl(\"../models/bank.zdl\")\n Bank") = """
        systems {
            $shop { service OrderService { commands: placeOrder, shipOrder, confirmOrder } }
            $bank { service PaymentService { commands: takePayment, refund } }
        }
        flow OrderFlow {
            $body
            end { completed: OrderShipped }
        }
    """

    private val steps = """
        start CheckOut { orderId String }
        when CheckOut do placeOrder { service Shop.OrderService emits OrderPlaced }
        when OrderPlaced do takePayment { service Bank.PaymentService emits PaymentTaken }
        when PaymentTaken do shipOrder { service Shop.OrderService emits OrderShipped }
    """

    private fun zfl(text: String, path: String = "flows/order.zfl") = listOf(ZflFile(path, text))

    private val placedToShipped = arrayOf("c: Shop/OrderService.placeOrder", "e: Shop/OrderShipped")

    private fun ids(vararg elements: String, zfls: List<ZflFile> = emptyList(), zdls: List<ZdlFile> = Fixture.zdls) = errors(*elements, zdls = zdls, zfls = zfls).map { it.ruleId }

    @Test
    fun aCommandLeadsToTheLastEventOfAFlowOfSeveralSteps() {
        assertEquals(emptyList(), ids(*placedToShipped, zfls = zfl(flow(steps))))
        assertEquals(listOf("em.event-not-emitted"), ids(*placedToShipped))
    }

    @Test
    fun theFlowIsNotFollowedBackwards() {
        assertEquals(listOf("em.event-not-emitted"), ids("c: Shop/OrderService.shipOrder", "e: Shop/OrderPlaced", zfls = zfl(flow(steps))))
    }

    @Test
    fun aPathOnlyByListeners() {
        assertEquals(emptyList(), ids("c: Shop/OrderService.placeOrder", "e: Shop/OrderCounted"))
        // of another module, by its zdl api
        assertEquals(emptyList(), ids("c: Bank/PaymentService.takePayment", "e: Shop/OrderConfirmed"))
        assertEquals(listOf("em.event-not-emitted"), ids("c: Bank/PaymentService.refund", "e: Shop/OrderConfirmed"))
    }

    @Test
    fun whatACommandCallsCountsToo() {
        val called = """
            start CheckOut { orderId String }
            when CheckOut do placeOrder { service Shop.OrderService call Bank.PaymentService.refund emits OrderPlaced }
        """
        assertEquals(emptyList(), ids("c: Shop/OrderService.placeOrder", "e: Bank/PaymentRefunded", zfls = zfl(flow(called))))

        val shop = Fixture.SHOP.replace("archiveOrder(id) Order\n", "archiveOrder(id) Order\n            @calls(command: OrderService.cancelOrder)\n            @calls(zdl: BankZdl, command: PaymentService.refund)\n            closeOrder(id)\n")
        val zdls = listOf(ZdlFile("models/shop.zdl", shop), Fixture.zdls[1])
        assertEquals(emptyList(), ids("c: Shop/OrderService.closeOrder", "e: Shop/OrderLost", "e: Bank/PaymentRefunded", zdls = zdls))
    }

    @Test
    fun aCycleEnds() {
        val cycle = """
            start CheckOut { orderId String }
            when CheckOut, PaymentTaken do placeOrder { service Shop.OrderService emits OrderPlaced }
            when OrderPlaced do takePayment { service Bank.PaymentService emits PaymentTaken }
        """
        assertEquals(listOf("em.event-not-emitted"), ids(*placedToShipped, zfls = zfl(flow(cycle))))
    }

    @Test
    fun aFlowThatStartsWithTheNameOfTheCommandIsRunByIt() {
        val started = """
            start ArchiveOrder { orderId String }
            when ArchiveOrder do takePayment { service Bank.PaymentService emits PaymentTaken }
        """
        assertEquals(emptyList(), ids("c: Shop/OrderService.archiveOrder", "e: Bank/PaymentTaken", zfls = zfl(flow(started))))
    }

    @Test
    fun aTimerIsAStepAndWhatAPersonDoesIsNot() {
        val timer = """
            start CheckOut { orderId String }
            when CheckOut do placeOrder { service Shop.OrderService emits OrderPlaced }
            WAIT when OrderPlaced do shipOrder { service Shop.OrderService emits OrderShipped }
        """
        assertEquals(emptyList(), ids(*placedToShipped, zfls = zfl(flow(timer.replace("WAIT", "@time(\"1 day\")")))))
        assertEquals(listOf("em.event-not-emitted"), ids(*placedToShipped, zfls = zfl(flow(timer.replace("WAIT", "@actor(Clerk)")))))
    }

    @Test
    fun aSystemWithoutAZdlIsFollowedByWhatTheFlowSays() {
        val zfls = zfl(flow(steps, bank = "Gateway").replace("Bank.PaymentService", "Gateway.PaymentService"))
        assertEquals(emptyList(), ids(*placedToShipped, zfls = zfls, zdls = Fixture.zdls.take(1)))
    }

    @Test
    fun aSystemIsTheModuleOfItsZdlOrTheOneWithItsName() {
        // the name says nothing, the file does
        val byFile = flow(steps, shop = "@zdl(\"../models/shop.zdl\")\n Sales").replace("Shop.OrderService", "Sales.OrderService")
        assertEquals(emptyList(), ids(*placedToShipped, zfls = zfl(byFile)))
        assertEquals(emptyList(), ids(*placedToShipped, zfls = zfl(flow(steps, shop = "Shop", bank = "Bank"))))
        assertEquals(emptyList(), ids(*placedToShipped, zfls = zfl(flow(steps, shop = "@zdl(\"nowhere.zdl\")\n Shop"))))
        assertEquals(listOf("em.event-not-emitted"), ids(*placedToShipped, zfls = zfl(byFile.replace("../models/shop.zdl", "nowhere.zdl"))))
    }

    @Test
    fun aFlowThatCannotBeParsedIsLeftOut() {
        assertEquals(listOf("em.event-not-emitted"), ids(*placedToShipped, zfls = zfl(flow(steps) + " flow {{{")))
        assertEquals(emptyList(), ids(*placedToShipped, zfls = zfl("flow {{{", "broken.zfl") + zfl(flow(steps))))
    }

    @Test
    fun aParsedOrALazyFlowIsTheSame() {
        assertEquals(emptyList(), ids(*placedToShipped, zfls = listOf(ZflFile("flows/order.zfl", ZflParser().parseModel(flow(steps))))))
        var reads = 0
        val lazy = ZflFile.lazily("flows/order.zfl") { reads++; flow(steps) }
        assertEquals(emptyList(), ids("c: Shop/OrderService.placeOrder", zfls = listOf(lazy)))
        assertEquals(0, reads)
        repeat(2) { assertEquals(emptyList(), ids(*placedToShipped, zfls = listOf(lazy))) }
        assertEquals(1, reads)
    }

    @Test
    fun anEventBetweenTwoCommandsIsRightWhenAFlowRunsTheSecondOnIt() {
        val elements = arrayOf("t: Someone", "c: Shop/OrderService.cancelOrder", "e: Bank/PaymentTaken", "c: Shop/OrderService.shipOrder")
        assertEquals(emptyList(), ids(*elements, zfls = zfl(flow(steps))))
        assertEquals(listOf("em.event-not-emitted"), ids(*elements))
    }

    @Test
    fun aSingleReactionNeedsNoZfl() {
        assertEquals(emptyList(), ids("e: Shop/OrderPlaced", "c: Shop/OrderService.countOrder", "e: Shop/OrderCounted"))
        assertEquals(emptyList(), ids("e: Shop/OrderPlaced", "c: Bank/PaymentService.takePayment"))
    }

    private val chain = arrayOf("e: Shop/OrderPlaced", "c: Bank/PaymentService.takePayment", "e: Bank/PaymentTaken", "c: Shop/OrderService.shipOrder", "e: Shop/OrderShipped")

    @Test
    fun aChainOfAutomaticCommandsNeedsAZfl() {
        val finding = errors(*chain).single()
        assertEquals("WARNING em.belongs-in-zfl emlang flows/a.em.yaml:6:10-37", finding.at)
        assertEquals("Command 'shipOrder' is automatic and follows another automatic command, and no ZFL runs it on 'PaymentTaken'.", finding.message)
        assertEquals(emptyList(), ids(*chain, zfls = zfl(flow(steps))))
        // a flow that runs it on another event is not enough
        val other = steps.replace("when PaymentTaken do shipOrder", "when OrderPlaced do shipOrder")
        assertEquals(listOf("em.belongs-in-zfl"), ids(*chain, zfls = zfl(flow(other))))
    }

    @Test
    fun aPersonBreaksAChain() {
        assertEquals(emptyList(), ids(*chain.take(3).toTypedArray(), "t: Clerk/Orders", *chain.drop(3).toTypedArray()))
        assertEquals(emptyList(), ids("t: Clerk/Orders", *chain))
    }

    @Test
    fun aChainMayBeCutInSlices() {
        val text = "slices:\n  A:\n    - ${chain[0]}\n    - ${chain[1]}\n    - ${chain[2]}\n  B:\n    - ${chain[2]}\n    - ${chain[3]}\n"
        assertEquals(listOf("WARNING em.belongs-in-zfl emlang a.em.yaml:8:10-37"), check(text, Fixture.zdls).map { it.at })
    }

    @Test
    fun anInferredFlowThatIsNotTrueJoinsNoChain() {
        // countOrder does not emit OrderCancelled: it is what the last one listens to
        val shop = Fixture.SHOP.replace("archiveOrder(id)", "@listener(event: OrderCancelled) archiveOrder(id)")
        val elements = arrayOf("e: Shop/OrderPlaced", "c: Shop/OrderService.countOrder", "e: Shop/OrderCounted", "e: Shop/OrderCancelled", "c: Shop/OrderService.archiveOrder")
        // nor does OrderCounted go to it, which it does not listen to
        assertEquals(emptyList(), ids(*elements, zdls = listOf(ZdlFile("models/shop.zdl", shop))))
        assertEquals(emptyList(), ids(*elements.filter { "OrderCounted" !in it }.toTypedArray(), zdls = listOf(ZdlFile("models/shop.zdl", shop))))
    }

    @Test
    fun theDataOfAnAutomaticCommandComeFromItsEvent() {
        assertEquals(emptyList(), Fixture.slice("e: Shop/OrderPlaced", "c: Shop/OrderService.shipOrder").map { it.ruleId })
    }

    /** spec:flows/event-modeling#em-r8: a path through a ZDL that cannot be read is not known. */
    @Test
    fun aPathThroughAZdlHalfWrittenGivesNoFinding() {
        val bank = Fixture.BANK.replace("config { id \"urn:acme:bank\" }", "config { id \"urn:acme:bank\" }\n apis { zdl client ShopZdl \"./shop.zdl\" }")
            .replace("takePayment(id)", "@listener(zdl: ShopZdl, event: OrderPlaced)\n takePayment(id)")
        fun zdls(bank: String) = listOf(ZdlFile("models/shop.zdl", Fixture.SHOP), ZdlFile("models/bank.zdl", bank))
        val step = arrayOf("c: Shop/OrderService.placeOrder", "e: Shop/OrderConfirmed")
        assertEquals(emptyList(), ids(*step, zdls = zdls(bank)))
        assertEquals(emptyList(), ids(*step, zdls = zdls("$bank entity Half {{{")))
        // one that has nothing to do with the event hides nothing
        assertEquals(listOf("em.event-not-emitted"), ids(*step, zdls = zdls(Fixture.BANK + " entity Half {{{")))
        // nor does a command of the flow in it
        assertEquals(emptyList(), ids(*placedToShipped, zfls = zfl(flow(steps.replace("emits PaymentTaken", ""))), zdls = zdls(Fixture.BANK + " entity Half {{{")))
    }

    @Test
    fun aSystemWithoutAZdlIsTheSameInEveryFlow() {
        fun gateway(name: String, body: String, commands: String) = """
            systems {
                Shop { service OrderService { commands: placeOrder, shipOrder } }
                $name { service PaymentService { commands: $commands } }
            }
            flow Part { $body end { completed: PaymentTaken } }
        """
        val first = gateway("PayGateway", "when OrderPlaced do takePayment { service PayGateway.PaymentService emits PaymentTaken }", "takePayment")
        val second = gateway("Pay_gateway", "when PaymentTaken do settle { service Pay_gateway.PaymentService emits PaymentSettled }\n" +
            "when PaymentSettled do shipOrder { service Shop.OrderService emits OrderShipped }", "settle")
        assertEquals(emptyList(), ids(*placedToShipped, zfls = zfl(first, "flows/one.zfl") + zfl(second, "flows/two.zfl"), zdls = Fixture.zdls.take(1)))
    }

    @Test
    fun aCommandOfAFlowWithoutServiceIsOfAnyThatHasIt() {
        val desk = "\n service DeskService for (Order) { shipOrder(ShipInput) Order }\n"
        val shops = listOf(Fixture.SHOP + desk, Fixture.SHOP.replace("service OrderService", "$desk service OrderService"))
        val body = steps.replace("do shipOrder { service Shop.OrderService", "do shipOrder { service Shop")
        shops.forEach { shop ->
            val zdls = listOf(ZdlFile("models/shop.zdl", shop), Fixture.zdls[1])
            listOf("OrderService", "DeskService").forEach { service ->
                val elements = arrayOf("e: Shop/OrderPlaced", "c: Bank/PaymentService.takePayment", "e: Bank/PaymentTaken", "c: Shop/$service.shipOrder")
                assertEquals(emptyList(), ids(*elements, zfls = zfl(flow(body)), zdls = zdls), service)
            }
        }
    }

    @Test
    fun anEventIsOfItsModuleAndNotOfAnotherWithOneOfTheSameName() {
        val bank = ZdlFile("models/bank.zdl", Fixture.BANK.replace("withEvents PaymentRefunded", "withEvents OrderPlaced") + "\n event OrderPlaced { paymentId String }")
        // the flow runs on the OrderPlaced of Shop
        assertEquals(listOf("em.event-not-emitted"), ids("c: Bank/PaymentService.refund", "e: Shop/OrderShipped", zfls = zfl(flow(steps)), zdls = listOf(Fixture.zdls[0], bank)))
    }

    @Test
    fun aStartWithTheNameOfACommandOfAnotherModuleIsNotRunByIt() {
        val started = "start Refund { orderId String }\n when Refund do shipOrder { service Shop.OrderService emits OrderShipped }"
        val shopOnly = flow(started).replace(Regex("@zdl\\(\"../models/bank.zdl\"\\)\\s+Bank \\{.*"), "")
        assertEquals(listOf("em.event-not-emitted"), ids("c: Bank/PaymentService.refund", "e: Shop/OrderShipped", zfls = zfl(shopOnly)))
        assertEquals(emptyList(), ids("c: Bank/PaymentService.refund", "e: Shop/OrderShipped", zfls = zfl(flow(started))))
    }

    @Test
    fun aListenerOfAZdlThatTheHostLacksMayBeOfAnyModule() {
        val shop = ZdlFile("models/shop.zdl", Fixture.SHOP.replace("./bank.zdl", "./elsewhere.zdl"))
        assertEquals(emptyList(), ids("c: Bank/PaymentService.takePayment", "e: Shop/OrderConfirmed", zdls = listOf(shop, Fixture.zdls[1])))
    }

    @Test
    fun aPathIsTheSameWithItsCharactersEncoded() {
        val zdls = listOf(ZdlFile("file:///c%3A/my%20models/shop.zdl", Fixture.SHOP), ZdlFile("file:///c:/my%20models/bank.zdl", Fixture.BANK))
        val body = flow(steps, shop = "@zdl(\"../my models/shop.zdl\")\n Sales", bank = "@zdl(\"../my%20models/bank.zdl\")\n Money")
            .replace("Shop.OrderService", "Sales.OrderService").replace("Bank.PaymentService", "Money.PaymentService")
        assertEquals(emptyList(), ids(*placedToShipped, zfls = zfl(body, "file:///c:/flows/order.zfl"), zdls = zdls))
    }
}
