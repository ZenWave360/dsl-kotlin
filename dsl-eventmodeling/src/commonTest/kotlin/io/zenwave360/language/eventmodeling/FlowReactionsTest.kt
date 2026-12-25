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
        assertEquals(listOf("em.event-not-emitted", "em.belongs-in-zfl"), ids(*elements))
    }

    @Test
    fun anAutomaticCommandOfAnotherModuleNeedsAZfl() {
        val elements = arrayOf("e: Shop/OrderPlaced", "c: Bank/PaymentService.takePayment")
        val finding = errors(*elements).single()
        assertEquals("WARNING em.belongs-in-zfl emlang flows/a.em.yaml:4:10-41", finding.at)
        assertEquals("Command 'takePayment' reacts to an event of another module, and no ZFL runs it on 'OrderPlaced'.", finding.message)
        assertEquals(emptyList(), ids(*elements, zfls = zfl(flow(steps))))
        // a flow that runs it on another event is not enough
        assertEquals(listOf("em.belongs-in-zfl"), ids("e: Shop/OrderCancelled", "c: Bank/PaymentService.takePayment", zfls = zfl(flow(steps))))
    }

    @Test
    fun severalAutomaticCommandsNeedAZflAndOneInItsModuleDoesNot() {
        assertEquals(emptyList(), ids("e: Shop/OrderPlaced", "v: Shop/OrderService.listOrders", "c: Shop/OrderService.countOrder", "e: Shop/OrderCounted"))
        val two = errors("e: Shop/OrderPlaced", "c: Shop/OrderService.countOrder", "e: Shop/OrderCounted", "c: Shop/OrderService.archiveOrder")
        assertEquals(listOf(4 to "em.belongs-in-zfl", 6 to "em.belongs-in-zfl"), two.map { it.sourceRef.line to it.ruleId })
        assertEquals("Command 'countOrder' is one of 2 automatic commands in a slice, and no ZFL runs it on 'OrderPlaced'.", two.first().message)
        // a person in between
        assertEquals(emptyList(), ids("e: Shop/OrderPlaced", "t: Clerk/Orders", "c: Bank/PaymentService.takePayment"))
    }

    @Test
    fun theDataOfAnAutomaticCommandComeFromItsEvent() {
        assertEquals(emptyList(), Fixture.slice("e: Shop/OrderPlaced", "c: Shop/OrderService.shipOrder").map { it.ruleId })
    }
}
