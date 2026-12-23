package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.walk.ZflLifecycleWalker
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a call does, the same when the flow declares its command and when it names it as `System.Service.command` (spec:dsl-kotlin/zfl-language#zfl-x8), in the explorer and in the walk. */
class ZflCallFormsTest {

    private fun walk(zfl: String, zdl: String) = ZflLifecycleWalker().walk(ExplorerFixtures.parse(zfl), mapOf("Shop" to ZdlParser().parseModel(zdl)))!!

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
}
