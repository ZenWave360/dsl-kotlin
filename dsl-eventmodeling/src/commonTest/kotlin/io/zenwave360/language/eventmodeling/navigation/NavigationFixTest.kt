package io.zenwave360.language.eventmodeling.navigation

import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.readTestFile
import io.zenwave360.language.zdl.ZdlLookup
import io.zenwave360.language.zdl.ZdlParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** spec:flows/navigation-map#nav-r17 */
class NavigationFixTest {

    /** `placeOrder` goes to the detail by default, and [placeOrder] is what is above it and its name. */
    private fun shop(placeOrder: String, id: String = "id") = """
config { id "urn:acme:shop" }

/** A purchase 😀. */
@aggregate
entity Order { @naturalId sku String, customerId String, total BigDecimal }
@aggregate
entity Customer { name String }
@aggregate
entity Coupon { code String }
output OutOfStock { sku String }
input OrderInput { sku String }

@ui("/orders")
service OrderService for (Order, Coupon) {
    @get listOrders() Order[]
    @get listLateOrders() Order[]
    listCoupons() Coupon[]
    @get("/{id}") getOrder($id) Order
$placeOrder(OrderInput) Order | OutOfStock withEvents OrderPlaced
    /** Takes it back. */
    @post touch($id) withEvents OrderTouched
}
@ui("/customers")
service CustomerService for (Customer) {
    @get listCustomers() Customer[]
    @get("/{id}") getCustomer(id) Customer
}
@ui("/{tenant}/desk")
service DeskService for (Order) {
    @get("/{id}") findOrder(id) Order
}
@ui("/kitchen")
service KitchenService for (Order) {
    @get listOpenOrders() Order[]
    @get("/{id}") showOrder(id) Order
}
event OrderPlaced { sku String }
event OrderTouched { sku String }
"""

    private fun model(command: String, event: String, vararg after: String) =
        EventModelFile("em/orders.mmd", "eventmodeling\ntf 01 rmo Shop.listOrders\ntf 02 ui Client.Orders\nrf 03 rmo Shop.getOrder\ntf 04 ui Client.Order\ntf 05 cmd Shop.$command\ntf 06 evt Shop.$event\n" +
            after.withIndex().joinToString("\n") { (at, frame) -> "tf 0${at + 7} $frame" })

    private val toTheList = model("placeOrder", "OrderPlaced", "rmo Shop.listOrders", "ui Client.Orders")

    private fun conflicts(zdl: String, vararg models: EventModelFile = arrayOf(toTheList)) = NavigationMaps().destinationConflicts(models.toList(), listOf(ZdlFile("models/shop.zdl", zdl)))

    /** The text with the edit, which takes its places as an editor does. */
    private fun applied(fix: NavigationFix, text: String): String {
        val edit = fix.edits.single()
        val starts = listOf(0) + text.indices.filter { text[it] == '\n' }.map { it + 1 }
        fun index(line: Int, column: Int): Int {
            var at = starts[line - 1]
            repeat(column - 1) { at += if (text[at].isHighSurrogate()) 2 else 1 }
            return at
        }
        return text.substring(0, index(edit.line, edit.column)) + edit.newText + text.substring(index(edit.endLine, edit.endColumn))
    }

    /** All that a ZDL says but the `onSuccess` of its commands. */
    private fun rest(zdl: String): String {
        val lookup = ZdlLookup(ZdlParser().parseModel(zdl))
        assertTrue(!lookup.hasSyntaxErrors, "$zdl\n${lookup.model.getProblems().map { it["message"] }}")
        val methods = lookup.methods().map { method ->
            val annotations = (method.definition["optionsList"] as? List<*>).orEmpty().map { it as Map<*, *> }.map { annotation ->
                val value = annotation["value"]
                annotation["name"] to if (annotation["name"] == "ui") (value as? Map<*, *>)?.minus("onSuccess") ?: emptyMap<Any, Any>() else value
            }.filterNot { (name, value) -> name == "ui" && value == emptyMap<Any, Any>() }
            listOf(method.owner, method.name, method.definition["javadoc"], method.returnType, method.withEvents, method.definition["errors"], annotations)
        }
        return "$methods ${lookup.model.getEntities()} ${lookup.model.getInputs()} ${lookup.model.getEvents()}"
    }

    private fun assertCorrected(zdl: String, conflict: DestinationConflict, vararg models: EventModelFile): String {
        val corrected = applied(assertNotNull(conflict.fix, conflict.message), zdl)
        assertEquals(rest(zdl), rest(corrected))
        assertEquals(conflicts(zdl, *models).size - 1, conflicts(corrected, *models).size, corrected)
        assertTrue(conflicts(corrected, *models).none { it.message == conflict.message })
        return corrected
    }

    /** What is written of `placeOrder`, and how it is corrected. */
    private val ways = listOf(
        "    placeOrder" to "    @ui(onSuccess: \"redirect:ordersList\")\n    placeOrder",
        "\t/** Doc 😀. */\n\t@post\n\t@rules(a, b)\n\tplaceOrder" to "\t/** Doc 😀. */\n\t@ui(onSuccess: \"redirect:ordersList\")\n\t@post\n\t@rules(a, b)\n\tplaceOrder",
        "    /** 😀 */ @post placeOrder" to "    /** 😀 */ @ui(onSuccess: \"redirect:ordersList\") @post placeOrder",
        "    @post @ui(onFailure: { OutOfStock: \"redirect:ordersList\" }) placeOrder" to "    @post @ui(onSuccess: \"redirect:ordersList\", onFailure: { OutOfStock: \"redirect:ordersList\" }) placeOrder",
        "    @ui(\n        // where it goes\n        onFailure: {\n            OutOfStock: 'ordersList'\n        }\n    )\n    placeOrder" to
            "    @ui(\n        // where it goes\n        onSuccess: \"redirect:ordersList\",\n        onFailure: {\n            OutOfStock: 'ordersList'\n        }\n    )\n    placeOrder",
        "    @ui({ onFailure: { OutOfStock: x } })\n    placeOrder" to "    @ui({ onSuccess: \"redirect:ordersList\", onFailure: { OutOfStock: x } })\n    placeOrder",
        "    @ui({})\n    placeOrder" to "    @ui({onSuccess: \"redirect:ordersList\"})\n    placeOrder",
        "    @ui\n    placeOrder" to "    @ui(onSuccess: \"redirect:ordersList\")\n    placeOrder",
        "    @ui(onSuccess: \"redirect:orderDetails\", onFailure: {}) placeOrder" to "    @ui(onSuccess: \"redirect:ordersList\", onFailure: {}) placeOrder",
        "    @ui(onFailure: {}, 'onSuccess' : /* : */ 'redirect:orderDetails' /* so */) placeOrder" to "    @ui(onFailure: {}, 'onSuccess' : /* : */ 'redirect:ordersList' /* so */) placeOrder",
        "    @ui(onSuccess /* a: b */ : \"redirect:orderDetails\") placeOrder" to "    @ui(onSuccess /* a: b */ : \"redirect:ordersList\") placeOrder",
        "    @ui(\"onSuccess\" // a: b\n        : /* c: d */ \"redirect:orderDetails\")\n    placeOrder" to "    @ui(\"onSuccess\" // a: b\n        : /* c: d */ \"redirect:ordersList\")\n    placeOrder",
        "    @ui(onSuccess:\n        orderDetails)\n    placeOrder" to "    @ui(onSuccess:\n        \"ordersList\")\n    placeOrder",
        "    @ui(onSuccess: \"redirect:/orders/{id}\") placeOrder" to "    @ui(onSuccess: \"redirect:ordersList\") placeOrder",
    )

    @Test
    fun theZdlIsCorrectedAndNothingElseOfItChanges() {
        ways.forEach { (written, expected) ->
            listOf<(String) -> String>({ it }, { it.replace("\n", "\r\n") }, { it.replace("    ", "\t") }, { "\uFEFF$it" }).forEach { text ->
                val zdl = text(shop(written))
                assertEquals(text(shop(expected)), assertCorrected(zdl, conflicts(zdl).single(), toTheList), written)
            }
        }
    }

    @Test
    fun theConflictIsAtTheCommandInTheZdlAndSaysBothWaysOut() {
        val zdl = shop("    @post placeOrder")
        val conflict = conflicts(zdl).single()
        assertEquals(
            "After 'placeOrder' the event model goes to 'Orders', and the ZDL to 'Order' (by default, as it has no @ui(onSuccess)). " +
                "Write onSuccess: \"redirect:ordersList\" in the ZDL or, if the ZDL is right, change the event model at orders.mmd:6.",
            conflict.message,
        )
        val line = zdl.lines().indexOfFirst { "placeOrder" in it } + 1
        assertEquals(NavigationPlace("models/shop.zdl", line, 11, 21) to NavigationPlace("em/orders.mmd", 6, 11, 26), conflict.place to conflict.eventModel)
        val fix = NavigationFix("Write @ui(onSuccess: \"redirect:ordersList\") in 'placeOrder'", "models/shop.zdl", listOf(NavigationEdit(line, 5, line, 5, "@ui(onSuccess: \"redirect:ordersList\")\n    ")))
        assertEquals(fix, conflict.fix)
        val graph = NavigationMaps().read(listOf(toTheList), listOf(ZdlFile("models/shop.zdl", zdl))).graph
        val finding = graph.findings.single { it.ruleId == "nav.destination-conflict" }
        assertEquals(listOf(conflict.message, conflict.place, conflict.eventModel, conflict.fix), listOf(finding.message, finding.zdl, finding.place, finding.fix))
        assertTrue(
            """"zdl":{"file":"models/shop.zdl","line":$line,"column":11,"endColumn":21},"fix":{"title":"Write @ui(onSuccess: \"redirect:ordersList\") in 'placeOrder'","file":"models/shop.zdl",""" +
                """"edits":[{"line":$line,"column":5,"endLine":$line,"endColumn":5,"newText":"@ui(onSuccess: \"redirect:ordersList\")\n    "}]}}""" in graph.toJson(),
        )
    }

    /** spec:roadmap/ui-navigation#un-r2, spec:roadmap/ui-navigation#un-r6: any other page fails the generation. */
    @Test
    fun onlyThePagesOfTheGeneratorAreWritten() {
        fun written(command: String, event: String, view: String, zdl: String = shop("    @ui(onSuccess: \"redirect:ordersList\") placeOrder")): String? {
            val model = model(command, event, "rmo Shop.$view", "ui Client.Target")
            val conflict = conflicts(zdl, model).single()
            conflict.fix?.let { assertCorrected(zdl, conflict, model) }
            return conflict.fix?.edits?.single()?.newText?.substringAfter('"')?.substringBefore('"') ?: conflict.message.substringAfter("). ")
        }
        assertEquals("redirect:/customers", written("placeOrder", "OrderPlaced", "listCustomers"))
        assertEquals("redirect:/customers/{customerId}", written("placeOrder", "OrderPlaced", "getCustomer"))
        assertEquals("redirect:/kitchen", written("placeOrder", "OrderPlaced", "listOpenOrders"))
        assertEquals("redirect:/kitchen/{id}", written("placeOrder", "OrderPlaced", "showOrder"))
        assertEquals("redirect:/kitchen/{id}", written("touch", "OrderTouched", "showOrder"))
        val none = "The ZDL cannot say it, as no page that is generated for OrderService is that screen: see the event model at orders.mmd:6."
        // the second list of a service, that of its second aggregate, a path with what the order has not, and an id that nothing gives
        assertEquals(none, written("placeOrder", "OrderPlaced", "listLateOrders", shop("    placeOrder")))
        assertEquals(none, written("placeOrder", "OrderPlaced", "listCoupons"))
        assertEquals(none, written("placeOrder", "OrderPlaced", "findOrder"))
        assertEquals(none, written("touch", "OrderTouched", "getCustomer"))
    }

    @Test
    fun aCommandWithIdGoesToItsDetailAndOneWithNaturalIdToo() {
        val model = model("touch", "OrderTouched", "rmo Shop.getOrder", "ui Client.Order")
        listOf("id", "@natural id").forEach { id ->
            val zdl = shop("    placeOrder", id)
            assertTrue("@ui(onSuccess: \"redirect:orderDetails\")\n    @post touch" in assertCorrected(zdl, conflicts(zdl, model).single(), model))
        }
    }

    @Test
    fun aCommandThatLeadsToSeveralScreensHasNoFix() {
        fun reason(zdl: String, vararg models: EventModelFile) = conflicts(zdl, *models).also { assertTrue(it.isNotEmpty()) }.map { conflict ->
            assertNull(conflict.fix)
            conflict.message.substringAfter("). ")
        }
        val events = EventModelFile("em/a.mmd", """
            eventmodeling
            tf 01 rmo Shop.getOrder
            tf 02 ui Client.Order
            tf 03 cmd Shop.placeOrder
            tf 04 evt Shop.OrderPlaced
            tf 05 rmo Shop.listOrders
            tf 06 ui Client.Orders
            rf 07 evt Shop.OrderTouched ->> 03
            tf 08 rmo Shop.listCustomers ->> 07
            tf 09 ui Client.Customers
        """.trimIndent())
        val zdl = shop("    placeOrder").replace("withEvents OrderPlaced", "withEvents OrderPlaced OrderTouched")
        assertEquals(listOf("The ZDL cannot say it, as its events lead to different screens: see the event model at a.mmd:4."), reason(zdl, events))

        // two people do it, and each one goes on in another place
        val clerk = EventModelFile("em/b.mmd", "eventmodeling\ntf 01 rmo Shop.getOrder\ntf 02 ui Clerk.Order\ntf 03 cmd Shop.placeOrder\ntf 04 evt Shop.OrderPlaced\ntf 05 rmo Shop.getOrder\ntf 06 ui Clerk.Order\nrf 07 rmo Shop.listOrders\ntf 08 ui Clerk.Orders\n")
        assertEquals(
            listOf("One page cannot be both: the event model goes there at orders.mmd:6, and to 'Order' at b.mmd:4."),
            reason(shop("    placeOrder"), toTheList, clerk),
        )
        assertEquals(
            listOf("Write onSuccess: \"redirect:ordersList\" in the ZDL by hand, as its @ui cannot be corrected here or, if the ZDL is right, change the event model at orders.mmd:6."),
            reason(shop("    @ui(onFailure: {}) @ui placeOrder"), toTheList),
        )
        val parsed = NavigationMaps().destinationConflicts(listOf(toTheList), listOf(ZdlFile("models/shop.zdl", ZdlParser().parseModel(shop("    placeOrder")))))
        assertTrue(parsed.single().fix == null && "by hand" in parsed.single().message)
    }

    @Test
    fun theTitleAndTheMessageSayWhatIsWritten() {
        fun said(onSuccess: String) = conflicts(shop("    @ui(onSuccess: $onSuccess) placeOrder")).single().let { conflict ->
            listOf(conflict.fix!!.edits.single().newText, conflict.fix.title.substringAfter("onSuccess: ").substringBefore(")"), conflict.message.substringAfter("Write onSuccess: ").substringBefore(" in the ZDL"))
        }
        assertEquals(List(3) { "\"ordersList\"" }, said("orderDetails"))
        assertEquals(List(3) { "\"redirect:ordersList\"" }, said("\"redirect:orderDetails\""))
    }

    /** The page of the list is the first list method, as the generator takes it, whatever the others are. */
    @Test
    fun theListOfAServiceIsItsFirstOne() {
        fun zdl(onSuccess: String) = """
            config { id "urn:acme:shop" }
            @aggregate entity Order { total Long }
            @aggregate entity Coupon { code String }
            input Crit { text String }
            @ui("/orders")
            service OrderService for (Order) {
                @paginated searchOrders(Crit) Order
                @get("/{id}") getOrders(id) Order
                @get listOrders() Order[]
                $onSuccess run(id) Coupon withEvents OrderPlaced
            }
            event OrderPlaced { total Long }
        """.trimIndent()
        fun model(view: String) = EventModelFile("em/a.mmd", "eventmodeling\ntf 01 rmo Shop.searchOrders\ntf 02 ui Client.Search\nrf 03 rmo Shop.listOrders\ntf 04 ui Client.All\nrf 05 rmo Shop.getOrders\ntf 06 ui Client.Order\ntf 07 cmd Shop.run\ntf 08 evt Shop.OrderPlaced\ntf 09 rmo Shop.$view\n")
        listOf("", "@ui(onSuccess: \"redirect:/orders\")").forEach { assertEquals(emptyList(), conflicts(zdl(it), model("searchOrders")), it) }
        val details = zdl("@ui(onSuccess: \"redirect:orderDetails\")")
        assertTrue("redirect:ordersList" in assertCorrected(details, conflicts(details, model("searchOrders")).single(), model("searchOrders")))
        val other = conflicts(zdl(""), model("listOrders")).single()
        assertTrue(other.fix == null && "the ZDL to 'Search'" in other.message && "no page that is generated for OrderService is that screen" in other.message, other.message)
    }

    @Test
    fun theFourConflictsOfPistaAberta() {
        val path = "pista-aberta/models/bookings-domain-model.zdl"
        val zdl = readTestFile(path)
        val models = listOf("citizen-booking", "staff-desk").map { "pista-aberta/eventmodeling/mermaid/$it.md" }.map { EventModelFile(it, readTestFile(it)) }
        val others = listOf("accounts", "facilities", "notifications").map { "pista-aberta/models/$it-domain-model.zdl" }.map { ZdlFile(it, readTestFile(it)) }
        fun conflicts(text: String) = NavigationMaps().destinationConflicts(models, others + ZdlFile(path, text))
        var text = zdl
        val commands = listOf("bookSlot", "modifyBooking", "bookAssistedSlot", "modifyAssistedBooking")
        assertEquals(commands, conflicts(zdl).map { it.message.substringAfter('\'').substringBefore('\'') })
        repeat(commands.size) { done ->
            val conflict = conflicts(text).also { assertEquals(commands.size - done, it.size) }.first()
            assertTrue("onSuccess: \"redirect:bookingsList\"" in conflict.fix!!.edits.single().newText)
            text = applied(conflict.fix, text)
        }
        assertEquals(emptyList(), conflicts(text))
        assertEquals(rest(zdl), rest(text))
    }

    private fun DestinationConflict.places() = eventModels.map { "${it.file} ${it.line}" }

    /** One diagnostic, which every file that has the command can find. */
    @Test
    fun aConflictSaysAllThePlacesWithTheSameFix() {
        val zdl = shop("    placeOrder")
        val clerk = EventModelFile("em/clerk.mmd", toTheList.text.replace("Client", "Clerk"))
        val again = EventModelFile("em/a-again.mmd", toTheList.text)
        val twice = EventModelFile("em/twice.mmd", toTheList.text + "\nrf 11 ui Client.Order\ntf 12 cmd Shop.placeOrder\ntf 13 evt Shop.OrderPlaced\ntf 14 rmo Shop.listOrders\ntf 15 ui Client.Orders")
        mapOf(
            listOf(toTheList, again) to listOf("em/a-again.mmd 6", "em/orders.mmd 6"),
            listOf(toTheList, clerk) to listOf("em/clerk.mmd 6", "em/orders.mmd 6"),
            listOf(twice) to listOf("em/twice.mmd 6", "em/twice.mmd 11"),
            listOf(twice, clerk, again) to listOf("em/a-again.mmd 6", "em/clerk.mmd 6", "em/twice.mmd 6", "em/twice.mmd 11"),
        ).forEach { (models, places) ->
            listOf(models, models.reversed()).forEach { given ->
                val conflict = conflicts(zdl, *given.toTypedArray()).single()
                assertEquals(places, conflict.places())
                assertEquals(conflict.eventModels.first(), conflict.eventModel)
                assertEquals(emptyList(), conflicts(applied(conflict.fix!!, zdl), *given.toTypedArray()))
            }
        }
        assertTrue(conflicts(zdl, twice).single().message.endsWith("change the event model at twice.mmd:6, twice.mmd:11."))
    }

    @Test
    fun modelsThatDoNotAgreeHaveNoFixThatContradictsTheOther() {
        fun to(file: String, view: String, screen: String, actor: String = "Client") =
            EventModelFile("em/$file", model("placeOrder", "OrderPlaced", "rmo Shop.$view", "ui Client.$screen").text.replace("Client", actor))
        val customers = to("b.mmd", "listCustomers", "Customers")
        val details = to("b.mmd", "getOrder", "Order")
        val zdl = shop("    placeOrder")
        listOf("Client", "Clerk").forEach { actor ->
            // both are other screens than the one of the ZDL
            val both = conflicts(zdl, to("a.mmd", "listOrders", "Orders", actor), customers)
            assertEquals(listOf(listOf("em/a.mmd 6"), listOf("em/b.mmd 6")), both.map { it.places() }, actor)
            assertEquals(listOf(null, null), both.map { it.fix })
            assertEquals("One page cannot be both: the event model goes there at a.mmd:6, and to 'Customers' at b.mmd:6.", both.first().message.substringAfter("). "))
            // the second agrees with the ZDL, so what the first asks for would break it
            val one = conflicts(zdl, to("a.mmd", "listOrders", "Orders", actor), details).single()
            assertEquals(listOf("em/a.mmd 6") to null, one.places() to one.fix)
        }
        // whichever is read first
        assertEquals(listOf("em/c.mmd 6"), conflicts(zdl, details, to("c.mmd", "listOrders", "Orders")).single().places())
    }

    /** Two endings of a command in two diagrams are not two opinions. */
    @Test
    fun theOtherEndingOfACommandIsNoConflict() {
        val zdl = shop("    placeOrder").replace("withEvents OrderPlaced", "withEvents OrderPlaced OrderTouched")
        assertEquals(emptyList(), conflicts(zdl, model("placeOrder", "OrderPlaced", "rmo Shop.getOrder", "ui Client.Order"), model("placeOrder", "OrderTouched", "rmo Shop.listOrders", "ui Client.Orders").copy(path = "em/b.mmd")))
    }
}
