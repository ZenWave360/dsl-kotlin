package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.walk.ZflLifecycleWalker
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a call does, the same when the flow declares its command and when it names it as `System.Service.command` (spec:dsl-kotlin/zfl-language#zfl-x8), in the explorer and in the walk. */
class ZflCallFormsTest {

    private fun walk(zfl: String, zdl: String) = ZflLifecycleWalker().walk(ExplorerFixtures.parse(zfl), mapOf("Shop" to ZdlParser().parseModel(zdl)))!!

    private fun items(failures: String, method: String = "act(ItemInput) Item | Denied") = """
        @aggregate @lifecycle(field: status, initial: HELD)
        entity Item { orderId String required  status ItemStatus }
        enum ItemStatus { HELD, WAITING, SOLD, LOST, GONE }
        input ItemInput { orderId String }
        output Denied { reason String }
        event Sold { orderId String }
        service ItemService for (Item) {
            @transition(to: HELD) hold(ItemInput) Item
            @transition(to: WAITING) pend(ItemInput) Item
            $failures
            @transition(from: [HELD, WAITING], to: [SOLD, LOST, GONE])
            $method
        }
    """

    /** An item in HELD and one in WAITING, each end with the states of the two; the same in both forms. The walk gives each state of an end once. */
    private fun ends(zdl: String, call: String, declared: String, ends: List<String>): Set<Pair<String, List<String>>> =
        mapOf("Shop.ItemService.act" to "", "act" to "do act { service Shop.ItemService\n$declared }").map { (name, block) ->
            val zfl = """
                systems { Shop { service ItemService { commands: act, hold, pend } } }
                flow ItemsFlow {
                    view ItemsView by Item.orderId { Item[].orderId }
                    start Go { orderId String }
                    when Go do outer {
                        call Shop.ItemService.hold
                        call Shop.ItemService.pend
                        ${call.replace("ACT", name)}
                        emits Finished
                    }
                    $block
                    end { ${ends.joinToString("\n") { "end$it: $it" }} }
                }
            """
            val explored = ExplorerFixtures.explore(zfl, zdl = zdl).starts.single().atRest.map { it.ends.single() to it.memberStates.getValue("Item").sorted() }.toSet()
            val walked = walk(zfl, zdl).variants.filter { it.walks.isNotEmpty() }.groupBy { it.endEvent!! }.mapValues { (_, variants) -> variants.flatMap { it.walks }.flatMap { it.atRest.getValue("Item") }.toSet() }
            assertEquals(explored.groupBy({ it.first }, { it.second }).mapValues { (_, states) -> states.flatten().toSet() }, walked, "walk of $name")
            explored
        }.distinct().also { assertEquals(1, it.size, "$it") }.single()

    private fun denied(failures: String) =
        ends(items("@success(to: SOLD)\n$failures"), "call ACT\non Denied emits Refused", "response Item\nresponse Denied", listOf("Finished", "Refused")).filter { it.first == "Refused" }.map { it.second }.toSet()

    @Test
    fun aFailureWithNoTargetIsAnAlternativeForAllTheInstances() {
        // spec:dsl-kotlin/command-outcomes#co-r9: each `@failure` of an error is an alternative, and one with no `to` leaves every instance as it is
        assertEquals(setOf(listOf("LOST", "LOST"), listOf("HELD", "WAITING")), denied("@failure(to: LOST, error: Denied)\n@failure(error: Denied)"))
        assertEquals(setOf(listOf("LOST", "LOST"), listOf("HELD", "WAITING")), denied("@failure(error: Denied)\n@failure(to: LOST, error: Denied)"))
        // the one with a `to` is only of HELD
        assertEquals(setOf(listOf("LOST", "WAITING"), listOf("HELD", "WAITING")), denied("@failure(from: HELD, to: LOST, error: Denied)\n@failure(error: Denied)"))
        // each is of one of the instances
        assertEquals(setOf(listOf("LOST", "WAITING")), denied("@failure(from: HELD, to: LOST, error: Denied)\n@failure(from: WAITING, error: Denied)"))
        assertEquals(setOf(listOf("GONE", "LOST")), denied("@failure(from: HELD, to: LOST, error: Denied)\n@failure(from: WAITING, to: GONE, error: Denied)"))
    }

    @Test
    fun aSuccessWithNoTargetIsAnAlternativeForAllTheInstances() {
        val zdl = items("@success(to: SOLD, events: Sold)\n@success(events: Sold)", "act(ItemInput) Item withEvents Sold")
        assertEquals(setOf("Good" to listOf("SOLD", "SOLD"), "Good" to listOf("HELD", "WAITING")), ends(zdl, "call ACT\non Sold emits Good", "response Sold", listOf("Good")))
    }

    @Test
    fun aSuccessThatStaysIsNotTheOneThatLeadsToTheSameState() {
        // spec:dsl-kotlin/command-outcomes#co-r9: for the item in HELD, staying and going to HELD are the same state, and for the one in WAITING they are not
        val outcomes = listOf("@success(to: LOST, events: Sold)", "@success(events: Sold)", "@success(to: HELD, events: Sold)")
        val orders = outcomes.flatMap { first -> (outcomes - first).flatMap { second -> (outcomes - first - second).map { listOf(first, second, it) } } }
        assertEquals(6, orders.size)
        orders.forEach { order ->
            val zdl = items(order.joinToString("\n"), "act(ItemInput) Item withEvents Sold").replace("[SOLD, LOST, GONE]", "[SOLD, LOST, GONE, HELD]")
            assertEquals(
                setOf("Good" to listOf("HELD", "HELD"), "Good" to listOf("HELD", "WAITING"), "Good" to listOf("LOST", "LOST")),
                ends(zdl, "call ACT\non Sold emits Good", "response Sold", listOf("Good")), "$order",
            )
        }
    }

    private fun shop(billRow: String = "@transition(from: OPEN, to: PAID)") = """
        @aggregate @lifecycle(field: status, initial: HELD)
        entity Item { orderId String required unique  status ItemStatus }
        enum ItemStatus { HELD, SOLD }
        @aggregate @lifecycle(field: status, initial: OPEN)
        entity Bill { orderId String required unique  status BillStatus }
        enum BillStatus { OPEN, PAID }
        input ShopInput { orderId String }
        service ItemService for (Item) {
            @transition(from: HELD, to: SOLD)
            act(ShopInput) Item
        }
        service BillService for (Bill) {
            $billRow
            act(ShopInput) Bill
        }
    """

    @Test
    fun aCommandIsTheOneOfItsServiceWhenTwoHaveItsName() {
        fun flow(name: String, block: String) = """
            systems { Shop {
                service ItemService { commands: act }
                service BillService { commands: act }
            } }
            flow NamesFlow {
                view NamesView by Item.orderId { Item Bill.orderId }
                start Go { orderId String }
                when Go do outer { call $name
                    emits Finished }
                $block
                end { finished: Finished }
            }
        """
        fun check(service: String, type: String, zdl: String, expected: Map<String, List<String>>, unused: List<String> = emptyList()) =
            mapOf("Shop.$service.act" to "", "act" to "do act { service Shop.$service\nresponse $type }").forEach { (name, block) ->
                val explored = ExplorerFixtures.explore(flow(name, block), zdl = zdl, enabled = setOf("E6"))
                assertEquals(listOf(expected), explored.starts.single().atRest.map { it.memberStates }, "$service $name")
                assertEquals(listOf(expected), walk(flow(name, block), zdl).variants.flatMap { variant -> variant.walks.map { it.atRest } }, "walk of $service $name")
                // the rows of the other service are not of this flow
                assertEquals(unused, (explored.findings + explored.starts.flatMap { it.findings }).map { it.message }.filter { "@transition" in it }, "$service $name")
            }
        check("ItemService", "Item", shop(), mapOf("Item" to listOf("SOLD"), "Bill" to listOf("OPEN")))
        check("BillService", "Bill", shop(), mapOf("Item" to listOf("HELD"), "Bill" to listOf("PAID")))
        // a method with no row changes nothing, whatever the one of the other service does
        check("BillService", "Bill", shop(""), mapOf("Item" to listOf("HELD"), "Bill" to listOf("OPEN")))
    }

    private fun orders(initial: String) = """
        @aggregate @lifecycle(field: status, initial: $initial)
        entity Order { orderId String required unique  status OrderStatus }
        enum OrderStatus { A, B, XDONE, YDONE }
        input OrderInput { orderId String }
        output Err { reason String }
        service OrderService for (Order) {
            @success(from: A, to: XDONE)
            @failure(from: A, to: YDONE, error: Err)
            @transition(from: [A, B], to: [XDONE, YDONE])
            act(OrderInput) Order | Err
        }
    """

    @Test
    fun theMemberThatACallReturnsIsAnAnswerByItsType() {
        // spec:dsl-kotlin/command-outcomes#co-r9: also when the command that the flow declares does not list it
        fun flow(name: String, block: String) = """
            systems { Shop { service OrderService { commands: act } } }
            flow ReturnsFlow {
                view ReturnsView by Order.orderId { Order }
                start Go { orderId String }
                when Go do sup { call $name returns Order
                    on Err emits Failed
                    emits Finished }
                $block
                end { failed: Failed
                    finished: Finished }
            }
        """
        // the lint wants the `on` of a declared command among its answers: with none, nobody hears Err
        val unlisted = flow("act", "do act { service Shop.OrderService }").replace("on Err emits Failed", "").replace("failed: Failed", "")
        val forms = mapOf("qualified" to flow("Shop.OrderService.act", "")) +
            listOf("response Order\nresponse Err", "response Err").associateWith { flow("act", "do act { service Shop.OrderService\n$it }") } + ("nothing" to unlisted)
        forms.forEach { (form, zfl) ->
            // it can give neither answer in B: the message names the one that the command lists
            val answer = if (form == "response Err") "Err" else "Order"
            val refused = ExplorerFixtures.explore(zfl, zdl = orders("B"), enabled = setOf("E5")).starts.single()
            assertEquals(setOf("Finished" to "B"), refused.atRest.map { it.ends.single() to it.members.getValue("Order") }.toSet(), form)
            assertEquals(listOf("act reached while Order is B, where it cannot answer $answer: only from A"), refused.findings.map { it.message.replace("Shop.OrderService.", "") }, form)
            val expectedInA = setOf("Finished" to "XDONE") + if (form == "nothing") emptySet() else setOf("Failed" to "YDONE")
            assertEquals(expectedInA, ExplorerFixtures.explore(zfl, zdl = orders("A")).starts.single().atRest.map { it.ends.single() to it.members.getValue("Order") }.toSet(), form)

            // the variant of a command that lists no answer does not have its call: its walk says nothing of it
            if (form == "nothing") return@forEach
            // with Err alone there is no variant where the member comes back
            val end = if (form == "response Err") "Failed" else "Finished"
            val walked = walk(zfl, orders("B")).variants.filter { it.endEvent == end }
            assertEquals(setOf(listOf("B")), walked.flatMap { it.walks }.map { it.atRest.getValue("Order") }.toSet(), "walk of $form")
            assertEquals(listOf("act runs on Order in B; it can answer $answer only from A"), walked.flatMap { it.findings }.map { it.message.replace("Shop.OrderService.", "").substringBefore(" (in ") }.distinct(), "walk of $form")
            val drawn = expectedInA.filter { form != "response Err" || it.first == end }.toSet()
            assertEquals(drawn, walk(zfl, orders("A")).variants.flatMap { variant -> variant.walks.flatMap { walk -> walk.atRest.getValue("Order").map { variant.endEvent!! to it } } }.toSet(), "walk of $form")
        }
    }
}
