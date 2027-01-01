package io.zenwave360.language.eventmodeling.navigation

import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.lint.ZflFile
import io.zenwave360.language.eventmodeling.navigation.NavigationDatumOrigin.MISSING
import io.zenwave360.language.eventmodeling.navigation.NavigationDatumOrigin.SHOWN
import io.zenwave360.language.eventmodeling.navigation.NavigationDatumOrigin.TYPED
import io.zenwave360.language.eventmodeling.navigation.NavigationEdgeKind.ACTION
import io.zenwave360.language.eventmodeling.navigation.NavigationEdgeKind.FAILURE
import io.zenwave360.language.eventmodeling.navigation.NavigationEdgeKind.NEXT
import io.zenwave360.language.eventmodeling.navigation.NavigationEdgeKind.OPEN
import io.zenwave360.language.eventmodeling.navigation.NavigationEdgeKind.SUCCESS
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A shop with pages, where a client orders, and a module without them. */
private const val SHOP = """
config { id "urn:acme:shop" }

/** A purchase. */
@aggregate
entity Order { @required customerRef String, total BigDecimal required, status OrderStatus }
enum OrderStatus { OPEN(1), PAID(2), CLOSED(3) }

@aggregate
entity Coupon { code String }

input OrderInput {
    /** Where to send it. */
    address String required
    quantity Integer required
    due LocalDate required
    urgent Boolean required
    kind OrderStatus required
    termsVersion Integer required
    couponIds String[] required
    gift Coupon required
    referrerId String
}
output OutOfStock { sku String }
output NotAllowed { reason String }
output Refused { reason String }

/** Orders of a client. */
@ui("/orders")
service OrderService for (Order) {
    @get listOrders() Order[]
    /** One of them. */
    @get("/{id}") getOrder(id) Order
    @ui(onFailure: { OutOfStock: "redirect:ordersList", NotAllowed: "redirect:/help/{id}" })
    @post placeOrder(OrderInput) Order | OutOfStock | NotAllowed | Refused withEvents OrderPlaced
    @ui(onSuccess: "redirect:ordersList")
    @transition(from: [OPEN, PAID], to: CLOSED)
    closeOrder(id) Order withEvents OrderClosed
    @transition(from: OPEN, to: PAID)
    payOrder(id) withEvents [OrderPaid | OrderRefused]
}

@ui("/coupons")
service CouponService for (Coupon) {
    @get listCoupons() Coupon[]
    @ui(onSuccess: "redirect:/orders/{id}")
    takeCoupon(id) Coupon withEvents CouponTaken
    @listener(event: OrderClosed)
    expireCoupon(id) withEvents CouponExpired
}

service StockService for (Order) {
    @get searchStock() Coupon[]
    @get("/{id}") getStock(id) Coupon
    reserveStock(id) Order withEvents StockReserved
}

event OrderPlaced { orderId String }
event OrderClosed { orderId String }
event OrderPaid { orderId String }
event OrderRefused { orderId String }
event CouponTaken { couponId String }
event CouponExpired { couponId String }
event StockReserved { orderId String }
"""

class NavigationMapTest {

    private val shop = ZdlFile("models/shop.zdl", SHOP)

    private fun mermaid(vararg frames: String) = "eventmodeling\n\n" + frames.withIndex().joinToString("\n") { (at, frame) ->
        val (start, rest) = if (frame.startsWith("rf ")) "rf" to frame.drop(3) else "tf" to frame
        "$start ${(at + 1).toString().padStart(2, '0')} $rest"
    }

    private fun map(vararg files: Pair<String, String>, zdls: List<ZdlFile> = listOf(shop)) =
        NavigationMaps().read(files.map { (path, text) -> EventModelFile("em/$path", text) }, zdls)

    private fun graph(vararg frames: String, zdls: List<ZdlFile> = listOf(shop)) = map("a.mmd" to mermaid(*frames), zdls = zdls).graph

    private fun NavigationGraph.screen(id: String) = screens.first { it.id == id }

    private fun NavigationGraph.action(name: String) = actions.single { it.name == name }

    private fun NavigationGraph.edges(kind: NavigationEdgeKind) = edges.filter { it.kind == kind }
        .map { "${it.from.substringAfterLast('/').substringAfterLast('.')} -> ${it.to} ${it.names}" }

    private fun NavigationGraph.found(rule: String) = findings.filter { it.ruleId == "nav.$rule" }.map { it.message }

    private val order = "Shop.OrderService"

    // --- nav-r1

    @Test
    fun theFilesOfOneMap() {
        val maps = NavigationMaps()
        fun isInMap(path: String) = maps.isInMap(path, "docs/em/orders.md")
        assertTrue(listOf("docs/em/orders.md", "docs/em/b.mmd", "docs/em/c.em.yaml", "docs\\em\\d.md", "docs/x/../em/e.md").all(::isInMap))
        assertFalse(listOf("docs/em/emlang/orders.em.yaml", "docs/orders.md", "docs/em/orders.zdl", "docs/em/data.yaml", "docs/em2/orders.md").any(::isInMap))
        assertTrue(maps.isInMap("file:///C:/my%20docs/a.md", "file:///c:/my docs/b.mmd"))
        assertTrue(maps.isInMap("a.md", "b.md"))
    }

    @Test
    fun aFileThatCannotBeReadIsNamedAndSketchesTakeNoPart() {
        val good = mermaid("ui Client.Orders", "cmd Shop.closeOrder", "evt Shop.OrderClosed")
        val reading = map(
            "b-broken.em.yaml" to "slices: [", "a.mmd" to good, "c-sketch.mmd" to mermaid("ui Clerk.Desk", "cmd DoIt", "evt Done"),
            "d-readme.md" to "# Nothing here", "e.md" to "# T\n```mermaid\n$good\n```\n# S\n```mermaid\n${mermaid("ui Client.Later", "cmd Something")}\n```\n",
        )
        assertEquals(listOf("em/a.mmd READ", "em/b-broken.em.yaml FAILED", "em/c-sketch.mmd SKETCH", "em/e.md READ"), reading.graph.files.map { "${it.file} ${it.state}" })
        assertEquals(listOf("em/b-broken.em.yaml"), reading.problems.map { it.file })
        assertTrue(reading.problems.single().message.startsWith("Line 1: "))
        assertEquals(listOf("Client.Orders"), reading.graph.screens.map { it.id })
    }

    @Test
    fun whatCanBeReadOfAFileWithAMistakeIsInTheMap() {
        val reading = map("a.mmd" to mermaid("ui Client.Orders", "cmd Shop.closeOrder") + "\ntf 03 nonsense Shop.X")
        assertEquals(listOf("em/a.mmd"), reading.problems.map { it.file })
        assertEquals("Client.Orders", reading.graph.screens.first().id)
    }

    @Test
    fun aBrokenZdlOrZflOfTheMapIsAProblem() {
        val frames = mermaid("rmo Shop.listOrders", "ui Client.Orders", "cmd Shop.closeOrder", "cmd Shop.payOrder")
        val broken = SHOP.replace("service OrderService", "service {{")
        fun other(path: String) = ZdlFile(path, broken.replace("urn:acme:shop", "urn:acme:${path.substringAfter('/')}"))
        val files = listOf(EventModelFile("em/a.mmd", frames), EventModelFile("em/b.mmd", frames))
        val zfls = listOf(ZflFile("flows/bad.zfl", "flow {{ closeOrder"), ZflFile("flows/good.zfl", "flow F {\n}"), ZflFile("flows/of-others.zfl", "flow {{ bakeBread"))
        val reading = NavigationMaps().read(files, listOf(ZdlFile("models/shop.zdl", broken), other("models/bank.zdl"), other("elsewhere/bakery.zdl")), zfls)
        assertEquals(listOf("models/bank.zdl", "models/shop.zdl", "flows/bad.zfl"), reading.problems.map { it.file })
        val line = broken.lines().indexOfFirst { "service {{" in it } + 1
        assertTrue(reading.problems.take(2).all { it.message.startsWith("Line $line: ") }, reading.problems.toString())
        assertEquals(NavigationMaps().read(files, emptyList()).graph, reading.graph)
        // one that is right is no problem, and what it says is used
        assertEquals(emptyList(), NavigationMaps().read(files, listOf(shop, other("elsewhere/bakery.zdl"))).problems)
    }

    @Test
    fun nothingGivesAnEmptyMap() {
        val empty = NavigationMaps().read(emptyList(), listOf(shop)).graph
        assertEquals("""{"screens":[],"sequences":[],"actions":[],"views":[],"commands":[],"events":[],"flows":[],"edges":[],"unused":[],"findings":[],"files":[]}""", empty.toJson())
        assertEquals("flowchart LR\n", empty.toMermaid())
    }

    // --- nav-r2

    @Test
    fun aScreenShowsTheViewsThatGoToItAndThoseInARowWithThem() {
        val screen = graph("evt Shop.OrderPlaced", "rmo Shop.listOrders", "rmo Shop.listCoupons", "ui Client.MyOrders", "cmd Shop.closeOrder", "evt Shop.OrderClosed").screen("Client.MyOrders")
        assertEquals(listOf("$order.listOrders", "Shop.CouponService.listCoupons"), screen.views)
        assertEquals("Client" to "My orders", screen.actorTitle to screen.title)
    }

    @Test
    fun theSameScreenInSeveralFilesIsOne() {
        val first = mermaid("evt Shop.OrderPlaced", "rmo Shop.listOrders", "ui Client.MyOrders", "cmd Shop.closeOrder", "evt Shop.OrderClosed")
        val second = "slices:\n  Take:\n    - v: Shop/CouponService.listCoupons\n    - t: Client/My orders\n    - c: Shop/OrderService.closeOrder\n    - c: Shop/CouponService.takeCoupon\n"
        val graph = map("a.mmd" to first, "b.em.yaml" to second).graph
        val screen = graph.screen("Client.MyOrders")
        assertEquals(listOf("em/a.mmd:5:10-25", "em/b.em.yaml:4:10-26"), screen.sources.map { "${it.file}:${it.line}:${it.column}-${it.endColumn}" })
        assertEquals(listOf("$order.listOrders", "Shop.CouponService.listCoupons"), screen.views)
        assertEquals(listOf("a", "b"), screen.journeys)
        assertEquals(1, graph.actions.count { it.name == "closeOrder" })
    }

    @Test
    fun whatATaskEndsInIsWhereTheNextOneStarts() {
        val listed = "```mermaid\n${mermaid("evt Shop.OrderPlaced", "rmo Shop.listOrders")}\n```\n"
        val closing = "```mermaid\n${mermaid("ui Client.MyOrders", "cmd Shop.closeOrder", "evt Shop.OrderClosed", "rmo Shop.listOrders")}\n```\n"
        val graph = map("a.md" to "# See\n$listed# Close\n$closing").graph
        assertEquals(listOf("$order.listOrders"), graph.screen("Client.MyOrders").views)
        assertEquals(listOf("See", "Close"), graph.screen("Client.MyOrders").journeys)
        assertEquals(emptyList(), graph.found("view-without-screen"))
        // but not when the event models say what the screen shows
        val said = "```mermaid\n${mermaid("rmo Shop.listCoupons", "ui Client.MyOrders", "cmd Shop.closeOrder", "evt Shop.OrderClosed")}\n```\n"
        assertEquals(listOf("Shop.CouponService.listCoupons"), map("a.md" to "# See\n$listed# Close\n$closing# Again\n$said").graph.screen("Client.MyOrders").views)
    }

    @Test
    fun aViewWithoutScreen() {
        val graph = graph("ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced", "rmo Shop.getOrder")
        val screen = graph.screen("Client.?$order.getOrder")
        assertEquals(NavigationScreenOrigin.UNNAMED to "Order", screen.origin to screen.title)
        val finding = graph.findings.single { it.ruleId == "nav.view-without-screen" }
        assertEquals("'getOrder' is seen in 'a', and no screen of Client shows it.", finding.message)
        assertEquals(screen.id to NavigationPlace("em/a.mmd", 6, 11, 24), finding.screen to finding.place)
        // one per view and actor
        val cart = mermaid("ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced", "rmo Shop.getOrder")
        val twice = map("a.mmd" to cart, "b.mmd" to cart, "c.mmd" to cart.replace("Client", "Clerk")).graph
        assertEquals(listOf("Client", "Clerk"), twice.found("view-without-screen").map { it.substringAfter("no screen of ").substringBefore(' ') })
        assertEquals(listOf("em/a.mmd", "em/b.mmd"), twice.screen("Client.?$order.getOrder").sources.map { it.file })
    }

    @Test
    fun aViewForAProcessIsOnNoScreen() {
        val graph = graph("ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced", "rmo Shop.searchStock", "pcr Reserver", "cmd Shop.reserveStock", "evt Shop.StockReserved")
        assertEquals(listOf("Client.Cart"), graph.screens.map { it.id })
        assertEquals(listOf("placeOrder"), graph.actions.map { it.name })
    }

    @Test
    fun theViewsOfAnotherPersonAreNotThoseOfTheNextTask() {
        val seeing = listOf("ui Clerk.Desk", "cmd Shop.closeOrder", "evt Shop.OrderClosed", "rmo Shop.listOrders")
        cut(seeing, listOf("ui Client.MyOrders", "cmd Shop.payOrder")).forEach { (kind, graph) -> assertEquals(emptyList(), graph.screen("Client.MyOrders").views, kind) }
        cut(seeing, listOf("ui Clerk.Orders", "cmd Shop.payOrder")).forEach { (kind, graph) -> assertEquals(listOf("$order.listOrders"), graph.screen("Clerk.Orders").views, kind) }
    }

    @Test
    fun aHalfWrittenNameGivesNoScreen() = listOf("Client/", "", "|", "/", "' - '", "Client/ -").forEach { name ->
        val text = "slices:\n  A:\n    - t: Client/Orders\n    - c: Shop/OrderService.closeOrder\n    - e: Shop/OrderClosed\n    - v: Shop/OrderService.listOrders\n    - t: $name\n    - c: Shop/OrderService.payOrder\n"
        val graph = map("a.em.yaml" to text).graph
        assertEquals(listOf("Client.Orders"), graph.screens.filter { it.origin == NavigationScreenOrigin.MODEL }.map { it.id }, name)
        assertEquals(listOf("closeOrder"), graph.actions.map { it.name }, name)
        assertFalse("\"\"" in graph.toMermaid(), name)
    }

    // --- nav-r3

    @Test
    fun anActionIsACommandOnAScreen() {
        val graph = graph(
            "ui Client.Orders", "cmd Shop.closeOrder", "evt Shop.OrderClosed", "rf ui Client.Orders", "cmd Shop.closeOrder", "evt Shop.OrderClosed",
            "rf ui Clerk.Desk", "cmd Shop.closeOrder", "evt Shop.OrderClosed",
        )
        assertEquals(listOf("Client.Orders/$order.closeOrder", "Clerk.Desk/$order.closeOrder"), graph.actions.map { it.id })
        val action = graph.actions.first()
        assertEquals(listOf(4, 7), action.sources.map { it.line })
        assertEquals(listOf("OPEN", "PAID"), action.states)
        assertEquals(listOf("models/shop.zdl"), listOfNotNull(action.zdl?.file))
        assertEquals("closeOrder(id)", SHOP.lines()[action.zdl!!.line - 1].substring(action.zdl.column - 1).take(14))
        assertEquals(2, graph.edges(ACTION).size)
    }

    @Test
    fun aCommandInNoZdlIsStillAnAction() {
        val graph = graph("ui Client.Orders", "cmd Shop.fooOrder", "evt Shop.OrderClosed", "rmo Shop.listOrders")
        val action = graph.action("fooOrder")
        assertEquals("Client.Orders/Shop.fooOrder", action.id)
        assertFalse(action.isInZdl)
        assertEquals(emptyList(), action.input)
        assertEquals(listOf("OrderClosed"), action.results.map { it.name })
    }

    // --- nav-r4

    @Test
    fun severalEndingsOfOneCommand() {
        val graph = graph(
            "rmo Shop.listCoupons", "ui Client.Pay", "cmd Shop.payOrder", "evt Shop.OrderPaid ->> 03", "rmo Shop.listOrders", "evt Shop.OrderRefused ->> 03", "rmo Shop.listCoupons",
        )
        assertEquals(listOf("OrderPaid" to "Client.?$order.listOrders", "OrderRefused" to "Client.Pay"), graph.action("payOrder").results.map { it.name to it.to })
        assertEquals(listOf("payOrder -> Client.?$order.listOrders [OrderPaid]", "payOrder -> Client.Pay [OrderRefused]"), graph.edges(SUCCESS))
    }

    @Test
    fun aScreenOfTheSameJourneyGoesFirst() {
        fun task(name: String, screen: String) =
            "# $name\n```mermaid\n${mermaid("rmo Shop.listOrders", "ui Client.$screen", "cmd Shop.closeOrder", "evt Shop.OrderClosed", "rmo Shop.listOrders")}\n```\n"
        val graph = map("a.md" to task("One", "First") + task("Two", "Second")).graph
        assertEquals(listOf("closeOrder -> Client.First [OrderClosed]", "closeOrder -> Client.Second [OrderClosed]"), graph.edges(SUCCESS))
        // and then any of the same actor, but of no other
        val other = mermaid("ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced", "rmo Shop.listOrders", "rf rmo Shop.listCoupons", "ui Clerk.Desk", "cmd Shop.closeOrder", "evt Shop.OrderClosed")
        assertEquals("Client.First", map("a.md" to task("One", "First"), "b.mmd" to other).graph.action("placeOrder").results.first().to)
    }

    @Test
    fun anEventLeadsWhereTheFirstJourneySays() {
        val list = mermaid("ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced", "rmo Shop.listOrders")
        val detail = list.replace("listOrders", "getOrder")
        fun destination(first: String, second: String) = map("b.mmd" to second, "a.mmd" to first).graph.edges(SUCCESS)
        assertEquals(listOf("placeOrder -> Client.?$order.listOrders [OrderPlaced]"), destination(list, detail))
        assertEquals(listOf("placeOrder -> Client.?$order.getOrder [OrderPlaced]"), destination(detail, list))
    }

    @Test
    fun whatAnotherPersonSeesLeadsNowhereAndIsNoFinding() {
        val graph = graph("ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced", "rmo Shop.listOrders", "ui Clerk.Desk", "cmd Shop.closeOrder", "evt Shop.OrderClosed", "rmo Shop.listOrders")
        assertNull(graph.action("placeOrder").results.first().to)
        assertEquals(emptyList(), graph.found("nothing-after") + graph.found("view-without-screen"))
        assertEquals(emptyList(), graph.edges(NEXT))
    }

    @Test
    fun whatAProcessDoesAfterwardsIsAfterTheCommandToo() {
        val graph = graph("ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced", "pcr Reserver", "cmd Shop.reserveStock", "evt Shop.StockReserved", "rmo Shop.getOrder")
        assertEquals("Client.?$order.getOrder", graph.action("placeOrder").results.first().to)
    }

    @Test
    fun anErrorLeadsToThePageOfItsUiOrStaysOnTheForm() {
        val graph = graph("ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced", "rmo Shop.listOrders", "ui Client.MyOrders", "cmd Shop.closeOrder", "evt Shop.OrderClosed", "rmo Shop.listOrders")
        val errors = graph.action("placeOrder").results.filter { it.kind == NavigationResultKind.ERROR }
        assertEquals(
            listOf("OutOfStock Client.MyOrders false redirect:ordersList", "NotAllowed null false redirect:/help/{id}", "Refused null true null"),
            errors.map { "${it.name} ${it.to} ${it.staysOnForm} ${it.page}" },
        )
        assertEquals(listOf("placeOrder -> Client.MyOrders [OutOfStock]"), graph.edges(FAILURE))
    }

    @Test
    fun theOrderOfAJourney() {
        val slices = { separator: String -> "slices:\n  A:\n    - t: Client/One\n    - c: Shop/OrderService.closeOrder\n    - e: Shop/OrderClosed\n$separator    - t: Client/Two\n    - c: Shop/OrderService.payOrder\n" }
        // no flow joins the event of the first screen and the second
        val apart = map("a.em.yaml" to slices("")).graph
        assertEquals(listOf("One -> Client.Two [a]"), apart.edges(NEXT))
        assertEquals(emptyList(), apart.edges(SUCCESS))
        val seen = slices("    - v: Shop/OrderService.listOrders\n  B:\n    - e: Shop/OrderPlaced\n    - v: Shop/CouponService.listCoupons\n") + "timelines:\n  Buy:\n    - A\n    - B\n"
        val graph = map("a.em.yaml" to seen).graph
        assertEquals(listOf("One -> Client.Two [Buy]"), graph.edges(NEXT))
        assertEquals(listOf("Client.One"), graph.screens.filter { it.isEntry }.map { it.id })
    }

    private val orderAndOrders = listOf(
        listOf("rmo Shop.getOrder", "ui Client.Order", "cmd Shop.placeOrder", "evt Shop.OrderPlaced", "rmo Shop.getOrder"),
        listOf("rmo Shop.listOrders", "ui Client.Orders", "cmd Shop.closeOrder"),
    )

    /** The same tasks one after the other, cut as each format does. */
    private fun cut(vararg tasks: List<String>): Map<String, NavigationGraph> {
        fun fence(task: List<String>) = "```mermaid\n${mermaid(*task.toTypedArray())}\n```\n"
        val kinds = mapOf("ui" to "t", "cmd" to "c", "evt" to "e", "rmo" to "v")
        val services = mapOf("listCoupons" to "CouponService.", "takeCoupon" to "CouponService.")
        fun element(frame: String) = frame.split(" ").let { (kind, name) ->
            val own = name.substringAfter('.')
            "    - ${kinds[kind]}: ${name.substringBefore('.')}/${if (kind == "cmd" || kind == "rmo") services[own] ?: "OrderService." else ""}$own"
        }
        return mapOf(
            "rf" to graph(*tasks.flatMapIndexed { at, task -> if (at == 0) task else listOf("rf ${task.first()}") + task.drop(1) }.toTypedArray()),
            "fences" to map("a.md" to tasks.joinToString("\n", transform = ::fence)).graph,
            "one heading" to map("a.md" to tasks.joinToString("\n", prefix = "# All\n", transform = ::fence)).graph,
            "headings" to map("a.md" to tasks.withIndex().joinToString("\n") { (at, task) -> "# Task $at\n${fence(task)}" }).graph,
            "slices" to map("a.em.yaml" to "slices:\n" + tasks.withIndex().joinToString("\n") { (at, task) -> "  S$at:\n${task.joinToString("\n", transform = ::element)}" }).graph,
        )
    }

    @Test
    fun nothingIsJoinedAcrossACut() = cut(*orderAndOrders.toTypedArray()).forEach { (kind, graph) ->
        assertEquals(listOf("placeOrder -> Client.Order [OrderPlaced]"), graph.edges(SUCCESS), kind)
        assertEquals(listOf("$order.listOrders"), graph.screen("Client.Orders").views, kind)
        assertEquals(listOf("$order.getOrder"), graph.screen("Client.Order").views, kind)
        assertEquals(listOf("Orders -> Client.Order [$order.listOrders]"), graph.edges(OPEN), kind)
    }

    @Test
    fun aTaskWithNothingAfterDoesNotLeadToTheNextOne() {
        val pay = listOf("rmo Shop.listOrders", "ui Client.Pay", "cmd Shop.payOrder", "evt Shop.OrderPaid")
        cut(pay, listOf("ui Client.Coupons", "cmd Shop.takeCoupon")).forEach { (kind, graph) ->
            assertNull(graph.action("payOrder").results.first().to, kind)
            assertEquals(emptyList(), graph.edges(SUCCESS) + graph.found("destination-conflict"), kind)
            assertEquals(1, graph.found("nothing-after").size, kind)
        }
        // nor when the next one begins with a view
        cut(pay, listOf("rmo Shop.listCoupons", "ui Client.Coupons", "cmd Shop.takeCoupon")).forEach { (kind, graph) -> assertNull(graph.action("payOrder").results.first().to, kind) }
    }

    @Test
    fun aResetStartsAgainAndTheOtherCutsGoOn() {
        val list = listOf("rmo Shop.listOrders", "ui Client.Orders", "cmd Shop.closeOrder", "evt Shop.OrderClosed")
        val coupons = listOf("rmo Shop.listCoupons", "ui Client.Coupons", "cmd Shop.takeCoupon")
        val next = cut(list, coupons).mapValues { (_, graph) -> graph.edges(NEXT).size }
        assertEquals(mapOf("rf" to 0, "fences" to 1, "one heading" to 1, "headings" to 0, "slices" to 1), next)
        // what goes on after the reset does so from there
        val both = graph(*list.toTypedArray(), "rf ${coupons[0]}", *coupons.drop(1).toTypedArray(), "ui Client.Help", "cmd Shop.payOrder")
        assertEquals(listOf("Coupons -> Client.Help [a]"), both.edges(NEXT))
        // the first frame of a fence is no reset of the one before
        val fences = listOf(list, coupons).joinToString("\n") { "```mermaid\n${mermaid("rf ${it[0]}", *it.drop(1).toTypedArray())}\n```\n" }
        assertEquals(1, map("a.md" to fences).graph.edges(NEXT).size)
    }

    @Test
    fun aChangeAndItsViewInTwoSlicesOfATimeline() {
        fun graph(view: String, timelines: String = "timelines:\n  Buy:\n    - A\n    - B\n", after: String = "") = map(
            "a.em.yaml" to "slices:\n  A:\n    - t: Client/Pay\n    - c: Shop/OrderService.payOrder\n    - e: Shop/OrderPaid\n    - e: Shop/OrderRefused\n$after  B:\n$view$timelines",
        ).graph
        val list = "    - v: Shop/OrderService.listOrders\n"
        assertEquals(listOf("payOrder -> Client.?$order.listOrders [OrderPaid, OrderRefused]"), graph(list).edges(SUCCESS))
        assertEquals(emptyList(), graph("    - e: Shop/OrderPlaced\n$list").edges(SUCCESS))
        assertEquals(emptyList(), graph(list, timelines = "").edges(SUCCESS))
        val seen = graph(list, after = "    - v: Shop/CouponService.listCoupons\n")
        assertEquals(listOf("payOrder -> Client.?Shop.CouponService.listCoupons [OrderPaid, OrderRefused]"), seen.edges(SUCCESS))
    }

    @Test
    fun onlyTheEndingsWithAnArrowToTheViewLeadToIt() {
        fun ends(view: String) = graph("rmo Shop.listCoupons", "ui Client.Pay", "cmd Shop.payOrder", "evt Shop.OrderPaid ->> 03", "evt Shop.OrderRefused ->> 03", view)
        assertEquals(listOf(null, "Client.?$order.listOrders"), ends("rmo Shop.listOrders").action("payOrder").results.map { it.to })
        assertEquals(2, ends("rmo Shop.listOrders ->> 04 ->> 05").action("payOrder").results.mapNotNull { it.to }.size)
    }

    // --- nav-r5

    @Test
    fun aMethodThatLooksLikeACommandIsNoDetail() {
        val frames = arrayOf("rmo Shop.listOrders", "ui Client.MyOrders", "cmd Shop.payOrder")
        fun detail(replacement: String) = graph(*frames, zdls = listOf(ZdlFile("models/shop.zdl", SHOP.replace("@get(\"/{id}\") getOrder(id) Order\n", replacement + "\n")))).edges(OPEN)
        assertEquals(listOf("MyOrders -> Client.#$order.getOrder [$order.listOrders]"), detail("approveOrder(id) Order\n    findOrder(id) Order\n    @get(\"/{id}\") getOrder(id) Order"))
        assertEquals(listOf("MyOrders -> Client.#$order.findOrder [$order.listOrders]"), detail("approveOrder(id) Order\n    findOrder(id) Order"))
        assertEquals(emptyList(), detail("approveOrder(id) Order"))
    }

    @Test
    fun aListOpensItsDetail() {
        val close = arrayOf("rmo Shop.listOrders", "ui Client.MyOrders", "cmd Shop.closeOrder", "evt Shop.OrderClosed")
        val graph = graph(*close, "rmo Shop.listOrders")
        val detail = graph.screen("Client.#$order.getOrder")
        assertEquals(NavigationScreenOrigin.ZDL to "Order", detail.origin to detail.title)
        assertEquals(listOf("MyOrders -> Client.#$order.getOrder [$order.listOrders]"), graph.edges(OPEN))
        assertEquals("One of them.", graph.views.single { it.name == "getOrder" }.description)
        // a screen that shows it is the detail
        val named = graph(*close, "rmo Shop.getOrder", "ui Client.Detail", "cmd Shop.payOrder", "evt Shop.OrderPaid")
        assertEquals(listOf("MyOrders -> Client.Detail [$order.listOrders]"), named.edges(OPEN))
        assertTrue(named.screens.none { it.origin == NavigationScreenOrigin.ZDL })
        // no query with an id, and no @ui
        assertEquals(emptyList(), graph("rmo Shop.listCoupons", "ui Client.Coupons", "cmd Shop.takeCoupon").edges(OPEN))
        assertEquals(emptyList(), graph("rmo Shop.searchStock", "ui Clerk.Stock", "cmd Shop.reserveStock").edges(OPEN))
    }

    // --- nav-r6

    private fun conflicts(command: String, event: String, vararg after: String) =
        graph("rmo Shop.listOrders", "ui Client.MyOrders", "cmd Shop.$command", "evt Shop.$event", *after).found("destination-conflict").map { it.substringBefore(" Write ") }

    @Test
    fun theEventModelAndTheUiLeadToDifferentScreens() {
        // by default a command that returns its aggregate goes to the detail
        assertEquals(
            listOf("After 'placeOrder' the event model goes to 'My orders', and the ZDL to 'Order' (by default, as it has no @ui(onSuccess))."),
            conflicts("placeOrder", "OrderPlaced", "rmo Shop.listOrders"),
        )
        assertEquals(emptyList(), conflicts("placeOrder", "OrderPlaced", "rmo Shop.getOrder"))
        // and one that does not, to the list
        assertEquals(emptyList(), conflicts("payOrder", "OrderPaid", "rmo Shop.listOrders"))
        assertEquals(1, conflicts("payOrder", "OrderPaid", "rmo Shop.listCoupons").size)
        // what the ZDL states
        assertEquals(emptyList(), conflicts("closeOrder", "OrderClosed", "rmo Shop.listOrders"))
        assertEquals(
            listOf("After 'closeOrder' the event model goes to 'Order', and the ZDL to 'My orders' (@ui(onSuccess: \"redirect:ordersList\"))."),
            conflicts("closeOrder", "OrderClosed", "rmo Shop.getOrder"),
        )
        // a path is the page of another service
        assertEquals(emptyList(), conflicts("takeCoupon", "CouponTaken", "rmo Shop.getOrder"))
        assertEquals(1, conflicts("takeCoupon", "CouponTaken", "rmo Shop.listOrders").size)
        // nothing to compare
        assertEquals(emptyList(), conflicts("placeOrder", "OrderPlaced"))
    }

    @Test
    fun aPageThatFitsNoAggregateOfTheServiceIsNotCompared() {
        val zdl = ZdlFile("models/shop.zdl", SHOP.replace("OutOfStock: \"redirect:ordersList\"", "OutOfStock: \"redirect:couponsList\"").replace("@ui(onSuccess: \"redirect:ordersList\")", "@ui(onSuccess: \"redirect:couponsList\")"))
        val frames = arrayOf("rmo Shop.listOrders", "ui Client.MyOrders", "cmd Shop.placeOrder", "evt Shop.OrderPlaced", "rmo Shop.getOrder", "rf ui Client.MyOrders", "cmd Shop.closeOrder", "evt Shop.OrderClosed", "rmo Shop.getOrder")
        val graph = graph(*frames, zdls = listOf(zdl))
        assertEquals(emptyList(), graph.edges(FAILURE) + graph.found("destination-conflict"))
        assertEquals("redirect:couponsList" to null, graph.action("placeOrder").results.first { it.name == "OutOfStock" }.let { it.page to it.to })
    }

    @Test
    fun theScreensOfAConflictWithTheSameNameSayWhatTheyShow() {
        val message = graph("rmo Shop.listOrders", "ui Client.Order", "cmd Shop.placeOrder", "evt Shop.OrderPlaced", "rmo Shop.listOrders").found("destination-conflict").single().substringBefore(" Write ")
        assertEquals("After 'placeOrder' the event model goes to 'Order' (listOrders), and the ZDL to 'Order' (getOrder) (by default, as it has no @ui(onSuccess)).", message)
    }

    @Test
    fun aPageOnNoScreenIsNotCompared() {
        val graph = graph("rmo Shop.listCoupons", "ui Client.Coupons", "cmd Shop.closeOrder", "evt Shop.OrderClosed", "rmo Shop.listCoupons")
        assertEquals(emptyList(), graph.found("destination-conflict"))
    }

    @Test
    fun withoutUiThereIsAMapToo() {
        val plain = ZdlFile("models/shop.zdl", SHOP.replace(Regex("@ui\\([^\\n]*\\)\\n"), "\n"))
        val graph = graph("rmo Shop.listOrders", "ui Client.MyOrders", "cmd Shop.placeOrder", "evt Shop.OrderPlaced", "rmo Shop.listOrders", zdls = listOf(plain))
        assertEquals("Client.MyOrders", graph.action("placeOrder").results.first().to)
        assertEquals(listOf(true, true, true), graph.action("placeOrder").results.drop(1).map { it.staysOnForm })
        assertEquals(listOf("nav.input-missing"), graph.findings.map { it.ruleId })
        assertEquals(emptyList(), graph.edges(OPEN))
    }

    // --- nav-r7

    private fun NavigationAction.origins() = input.associate { it.field.name to it.origin }

    @Test
    fun whereEachDatumComesFrom() {
        val graph = graph("ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced")
        val expected = mapOf(
            "address" to TYPED, "quantity" to TYPED, "due" to TYPED, "urgent" to TYPED, "kind" to TYPED, "termsVersion" to MISSING, "couponIds" to MISSING, "gift" to MISSING, "referrerId" to TYPED,
        )
        assertEquals<Map<String, NavigationDatumOrigin?>>(expected, graph.action("placeOrder").origins())
        val finding = graph.findings.single { it.ruleId == "nav.input-missing" }
        assertEquals("'placeOrder' needs termsVersion, couponIds, gift, which no screen shows before and nobody knows by heart.", finding.message)
        assertEquals(Triple("Client.Cart", "Client.Cart/$order.placeOrder", 4), Triple(finding.screen, finding.action, finding.place.line))
        // a list of coupons has their ids
        val seen = graph("rmo Shop.listCoupons", "ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced")
        assertEquals(SHOWN, seen.action("placeOrder").origins()["couponIds"])
        assertEquals(listOf(SHOWN), graph("rmo Shop.listOrders", "ui Client.Orders", "cmd Shop.closeOrder").action("closeOrder").origins().values.toList())
    }

    @Test
    fun whatIsInsideANestedInputIsNotLookedAt() {
        val nested = ZdlFile("models/shop.zdl", SHOP.replace("input OrderInput {", "input Line { productId String required }\ninput OrderInput {\n    lines Line[] required"))
        assertEquals(TYPED, graph("ui Client.Cart", "cmd Shop.placeOrder", zdls = listOf(nested)).action("placeOrder").origins()["lines"])
    }

    @Test
    fun aChoiceIsNeverMissingWhateverItsName() {
        val named = ZdlFile("models/shop.zdl", SHOP.replace("urgent Boolean", "isLastVersion Boolean").replace("kind OrderStatus", "statusId OrderStatus"))
        val origins = graph("ui Client.Cart", "cmd Shop.placeOrder", zdls = listOf(named)).action("placeOrder").origins()
        assertEquals(listOf(TYPED, TYPED), listOf(origins["isLastVersion"], origins["statusId"]))
    }

    @Test
    fun whatAnotherScreenShowsHasToBeEarlierInTheSameFile() {
        val listing = arrayOf("rmo Shop.listOrders", "ui Client.Orders", "cmd Shop.payOrder", "evt Shop.OrderPaid")
        val closing = arrayOf("ui Client.Close", "cmd Shop.closeOrder", "evt Shop.OrderClosed")
        assertEquals(emptyList(), graph(*listing, "rf ${closing[0]}", *closing.drop(1).toTypedArray()).found("input-missing"))
        assertEquals(1, graph(*closing, "rf ${listing[0]}", *listing.drop(1).toTypedArray()).found("input-missing").size)
        assertEquals(1, map("a.mmd" to mermaid(*listing), "b.mmd" to mermaid(*closing)).graph.found("input-missing").size)
    }

    @Test
    fun theFindingIsWhereTheDatumIsMissing() {
        fun task(name: String, vararg frames: String) = "  $name:\n" + frames.joinToString("") { "    - $it\n" }
        val slices = "slices:\n" + task("See", "v: Shop/OrderService.listOrders", "t: Client/List", "c: Shop/OrderService.payOrder") +
            task("Close", "t: Client/Close", "c: Shop/OrderService.closeOrder") + task("Again", "t: Client/Close", "c: Shop/OrderService.closeOrder")
        val graph = map("a.em.yaml" to "${slices}timelines:\n  One:\n    - See\n    - Close\n  Two:\n    - Again\n").graph
        assertEquals(listOf(11), graph.findings.filter { it.ruleId == "nav.input-missing" }.map { it.place.line })
    }

    @Test
    fun whatTheScreenShowsInAnotherFileIsShownToo() {
        val closing = mermaid("ui Client.MyOrders", "cmd Shop.closeOrder", "evt Shop.OrderClosed")
        assertEquals(1, map("a.mmd" to closing).graph.found("input-missing").size)
        val paying = mermaid("rmo Shop.listOrders", "ui Client.MyOrders", "cmd Shop.payOrder", "evt Shop.OrderPaid")
        assertEquals(emptyList(), map("a.mmd" to closing, "b.mmd" to paying).graph.found("input-missing"))
    }

    /** The command of Pista Aberta that is the example of the rule. */
    @Test
    fun openingAnAccount() {
        val accounts = ZdlFile("models/accounts.zdl", """
            config { id "urn:acme:accounts" }
            @aggregate entity Citizen { email String }
            enum PreferredLanguage { ES(1), EN(2) }
            input RegisterCitizenInput {
                subject String required
                email String required
                displayName String required
                phone String
                preferredLanguage PreferredLanguage required
                registeredMunicipalityId String
                minimumAgeDeclared Boolean required
                privacyPolicyVersion String required
            }
            service AccountService for (Citizen) { registerCitizen(RegisterCitizenInput) Citizen withEvents CitizenRegistered }
            event CitizenRegistered { citizenId String }
        """)
        val action = graph("ui Citizen.SignUp", "cmd Accounts.registerCitizen", "evt Accounts.CitizenRegistered", zdls = listOf(accounts)).action("registerCitizen")
        assertEquals(listOf("privacyPolicyVersion"), action.input.filter { it.origin == MISSING }.map { it.field.name })
        assertEquals(7, action.input.count { it.origin == TYPED })
    }

    // --- nav-r8

    @Test
    fun nothingAfter() {
        val graph = graph("rmo Shop.listOrders", "ui Client.MyOrders", "cmd Shop.closeOrder", "evt Shop.OrderClosed")
        val finding = graph.findings.single { it.ruleId == "nav.nothing-after" }
        assertEquals("Nobody sees anything after 'OrderClosed' of 'closeOrder'.", finding.message)
        assertEquals(6, finding.place.line)
        assertNull(graph.action("closeOrder").results.first().to)
        // another of its events is seen, or it is seen in another file
        val two = arrayOf("rmo Shop.listOrders", "ui Client.MyOrders", "cmd Shop.payOrder", "evt Shop.OrderPaid ->> 03", "rmo Shop.listOrders", "evt Shop.OrderRefused ->> 03")
        assertEquals(emptyList(), graph(*two).found("nothing-after"))
        val closing = mermaid("rmo Shop.listOrders", "ui Client.MyOrders", "cmd Shop.closeOrder", "evt Shop.OrderClosed")
        val desk = mermaid("evt Shop.OrderClosed", "rmo Shop.listOrders", "ui Clerk.Desk", "cmd Shop.closeOrder", "evt Shop.OrderClosed", "rmo Shop.listOrders")
        assertEquals(emptyList(), map("a.mmd" to closing, "b.mmd" to desk).graph.found("nothing-after"))
        // the event model does not say what happens
        assertEquals(emptyList(), graph("rmo Shop.listOrders", "ui Client.MyOrders", "cmd Shop.closeOrder").found("nothing-after"))
    }

    @Test
    fun notInAJourney() {
        val graph = graph("rmo Shop.listOrders", "ui Client.MyOrders", "cmd Shop.closeOrder", "evt Shop.OrderClosed")
        assertEquals(
            listOf(
                "No event model uses placeOrder, payOrder of OrderService, which has @ui.",
                "No event model uses listCoupons, takeCoupon of CouponService, which has @ui.",
            ),
            graph.found("not-in-a-journey"),
        )
        assertEquals(listOf("Shop.OrderService", "Shop.CouponService"), graph.unused.map { it.id })
        assertEquals(graph.unused.map { it.id }, graph.findings.mapNotNull { it.unused })
        assertTrue(graph.findings.all { (it.unused != null) == (it.ruleId == "nav.not-in-a-journey") })
        assertEquals(1, Regex("\"unused\":\"Shop.OrderService\"").findAll(graph.toJson()).count())
        val place = graph.findings.first { it.ruleId == "nav.not-in-a-journey" }.place
        assertEquals("models/shop.zdl" to "OrderService", place.file to SHOP.lines()[place.line - 1].substring(place.column - 1, place.endColumn - 1))
        assertEquals("Orders of a client.", graph.unused.first().description)
        assertEquals(
            listOf("listCoupons" to true, "takeCoupon" to false),
            graph.unused.last().operations.map { it.name to it.isQuery },
        )
        // the detail of a list that no screen shows is not on the map
        assertTrue("getOrder" in graph("ui Client.Orders", "cmd Shop.closeOrder").found("not-in-a-journey").first())
    }

    @Test
    fun whatRunsByItselfIsNotUnused() {
        val frames = mermaid("rmo Shop.listCoupons", "ui Client.Coupons", "cmd Shop.closeOrder", "evt Shop.OrderClosed", "rmo Shop.listOrders", "ui Client.Orders", "cmd Shop.placeOrder")
        fun unused(command: String, service: String) = NavigationMaps().read(
            listOf(EventModelFile("em/a.mmd", frames)), listOf(shop),
            listOf(ZflFile("flows/a.zfl", "systems { Shop { service OrderService { commands: payOrder } service CouponService { commands: takeCoupon } } }\nflow F {\n when OrderClosed do $command { service Shop.$service }\n}")),
        ).graph.unused.flatMap { service -> service.operations.map { it.name } }
        assertEquals(listOf("takeCoupon"), unused("payOrder", "OrderService"))
        assertEquals(listOf("payOrder"), unused("takeCoupon", "CouponService"))
        // a service with nothing else gives no finding
        val taking = arrayOf("rmo Shop.listCoupons", "ui Client.Coupons", "cmd Shop.takeCoupon")
        assertEquals(listOf("OrderService"), graph(*taking).unused.map { it.service })
        assertEquals(1, graph(*taking).found("not-in-a-journey").size)
    }

    @Test
    fun theZdlsOfOtherSystemsAreNotOfTheMap() {
        val others = listOf("models/bank.zdl", "elsewhere/bakery.zdl").map { ZdlFile(it, SHOP.replace("urn:acme:shop", "urn:acme:${it.substringAfter('/')}")) }
        val graph = graph("ui Client.MyOrders", "cmd Shop.closeOrder", zdls = listOf(shop) + others)
        assertEquals(setOf("models/shop.zdl", "models/bank.zdl"), graph.unused.mapNotNull { it.zdl?.file }.toSet())
    }

    /** spec:flows/event-modeling#em-r8 */
    @Test
    fun whatIsNotKnownGivesNoFinding() {
        val frames = arrayOf("rmo Bank.listAccounts", "ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced", "rmo Shop.listOrders", "ui Client.MyOrders", "cmd Shop.closeOrder", "evt Shop.OrderClosed", "rmo Shop.listOrders")
        // the view of a module that is missing may show the versions of the terms
        val missing = graph(*frames)
        assertEquals(emptyList(), missing.found("input-missing"))
        assertEquals(mapOf("address" to TYPED, "termsVersion" to null), missing.action("placeOrder").origins().filterKeys { it == "address" || it == "termsVersion" })
        assertEquals(NavigationViewKind.LIST to null, missing.views.first().let { it.kind to it.fieldsFrom })
        // without the ZDL, or with it broken
        listOf(emptyList(), listOf(ZdlFile("models/shop.zdl", SHOP.replace("service OrderService", "service {{")))).forEach { zdls ->
            val graph = graph(*frames, zdls = zdls)
            assertEquals(emptyList(), graph.findings)
            assertEquals(listOf("Client.Cart", "Client.MyOrders"), graph.screens.map { it.id })
            assertEquals(listOf("placeOrder -> Client.MyOrders [OrderPlaced]", "closeOrder -> Client.MyOrders [OrderClosed]"), graph.edges(SUCCESS))
        }
    }

    // --- nav-r9

    @Test
    fun theFieldsThatThePageDraws() {
        val graph = graph("rmo Shop.listOrders", "ui Client.Cart", "cmd Shop.placeOrder")
        val address = graph.action("placeOrder").input.first().field
        assertEquals(NavigationField("address", "Address", "String", isList = false, required = true, values = emptyList(), description = "Where to send it."), address)
        assertEquals(listOf("OPEN", "PAID", "CLOSED"), assertNotNull(graph.action("placeOrder").input.single { it.field.name == "kind" }).field.values)
        val view = graph.views.first()
        assertEquals(Triple(NavigationViewKind.LIST, "Order", listOf("customerRef", "total", "status")), Triple(view.kind, view.type, view.output.map { it.name }))
    }

    @Test
    fun theOrderOfTheFilesMeansNothing() {
        val files = listOf(
            "b.mmd" to mermaid("rmo Shop.listOrders", "ui Client.MyOrders", "cmd Shop.closeOrder", "evt Shop.OrderClosed"),
            "a.mmd" to mermaid("rmo Shop.listCoupons", "ui Client.Coupons", "cmd Shop.takeCoupon", "evt Shop.CouponTaken"), "c.em.yaml" to "slices: [",
        )
        val zdls = listOf(shop, ZdlFile("models/other.zdl", SHOP.replace("acme:shop", "acme:other")))
        val expected = map(*files.toTypedArray(), zdls = zdls)
        val other = map(*files.reversed().toTypedArray(), zdls = zdls.reversed())
        assertEquals(expected.graph.toJson(pretty = true), other.graph.toJson(pretty = true))
        assertEquals(expected.graph.toMermaid() to expected.problems, other.graph.toMermaid() to other.problems)
        assertEquals("Client.Coupons", expected.graph.screens.first().id)
    }

    @Test
    fun theJson() {
        val zdl = ZdlFile("s.zdl", "config { id \"shop\" }\nentity Order { total Long }\nservice S for (Order) {\n  close(id) Order | Late withEvents Closed\n}\noutput Late { why String }\nevent Closed { x String }")
        val json = NavigationMaps().read(listOf(EventModelFile("a.mmd", "eventmodeling\n\ntf 01 ui Client.Order\ntf 02 cmd Shop.close\ntf 03 evt Shop.Closed")), listOf(zdl)).graph.withoutDiagrams().toJson()
        val expected = """
            {"screens":[{"id":"Client.Order","actor":"Client","actorTitle":"Client","title":"Order","origin":"model","isEntry":true,"views":[],"actions":["Client.Order/Shop.S.close"],"journeys":["a"],
            "sources":[{"file":"a.mmd","line":3,"column":10,"endColumn":22}]}],
            "sequences":[{"name":"a","file":"a.mmd","actor":"Client","steps":["Client.Order","Client.Order/Shop.S.close"]}],
            "actions":[{"id":"Client.Order/Shop.S.close","screen":"Client.Order","command":"Shop.S.close","module":"Shop","service":"S","aggregate":"Order","name":"close","label":"Shop.close","title":"Close","description":null,"isInZdl":true,"fieldsFrom":"zdl","states":[],
            "input":[{"name":"id","title":"Id","type":null,"isList":false,"required":true,"values":[],"description":null,"fields":[],"origin":"missing"}],
            "results":[{"kind":"event","name":"Closed","title":"Closed","description":null,"to":null,"staysOnForm":false,"page":null,"arrival":null,"isFailure":false},
            {"kind":"error","name":"Late","title":"Late","description":null,"to":null,"staysOnForm":true,"page":null,"arrival":null,"isFailure":true}],
            "journeys":["a"],"sources":[{"file":"a.mmd","line":4,"column":11,"endColumn":21}],"zdl":{"file":"s.zdl","line":4,"column":3,"endColumn":8}}],
            "views":[],
            "commands":[{"id":"Shop.S.close","module":"Shop","service":"S","aggregate":"Order","name":"close","title":"Close","description":null,"isInZdl":true,"fieldsFrom":"zdl",
            "input":[{"name":"id","title":"Id","type":null,"isList":false,"required":true,"values":[],"description":null,"fields":[]}],"actions":["Client.Order/Shop.S.close"],
            "sources":[{"file":"a.mmd","line":4,"column":11,"endColumn":21}],"zdl":{"file":"s.zdl","line":4,"column":3,"endColumn":8},"diagram":null}],
            "events":[{"id":"Shop.Closed","module":"Shop","name":"Closed","title":"Closed","description":null,"isInZdl":true,"fieldsFrom":"zdl",
            "fields":[{"name":"x","title":"X","type":"String","isList":false,"required":false,"values":[],"description":null,"fields":[]}],
            "isFailure":false,"reactions":[],"sources":[{"file":"a.mmd","line":5,"column":11,"endColumn":22}],"zdl":{"file":"s.zdl","line":7,"column":7,"endColumn":13},"diagram":null}],
            "flows":[{"from":"Shop.S.close","to":"Shop.Closed","kind":"publishes"}],
            "edges":[{"from":"Client.Order","to":"Client.Order/Shop.S.close","kind":"action","names":[]}],
            "unused":[],
            "findings":[{"ruleId":"nav.input-missing","severity":"warning","message":"'close' needs id, which no screen shows before and nobody knows by heart.","screen":"Client.Order","action":"Client.Order/Shop.S.close","unused":null,"file":"a.mmd","line":4,"column":11,"endColumn":21,"zdl":null,"fix":null},
            {"ruleId":"nav.nothing-after","severity":"info","message":"Nobody sees anything after 'Closed' of 'close'.","screen":"Client.Order","action":"Client.Order/Shop.S.close","unused":null,"file":"a.mmd","line":5,"column":11,"endColumn":22,"zdl":null,"fix":null}],
            "files":[{"file":"a.mmd","state":"read"}]}
        """.trimIndent().replace("\n", "")
        assertEquals(expected, json)
    }

    @Test
    fun theFlowchartWithOddNames() {
        val text = "slices:\n  A:\n    - t: 'end/The \"best\" [list] | {a} <b> `c` #1; \\'\n    - c: Shop/OrderService.closeOrder\n    - t: subgraph\n    - c: Shop/OrderService.payOrder\n"
        val flowchart = map("a.em.yaml" to text).graph.toMermaid()
        val expected = """
            flowchart LR
              subgraph g1["End"]
                n1["The #34;best#34; [list] | {a} #60;b#62; #96;c#96; #35;1; #92;"]
                n3(["Close order"])
              end
              n2["Subgraph"]
              n4(["Pay order"])
              n1 --> n3
              n2 --> n4
        """.trimIndent() + "\n"
        assertEquals(expected, flowchart)
    }

    @Test
    fun aMapFromEachFormat() {
        val same = map("a.mmd" to mermaid("rmo Shop.listOrders", "ui WebClient.MyOrders", "cmd Shop.closeOrder", "evt Shop.OrderClosed", "rmo Shop.listOrders")).graph
        val emlang = "slices:\n  See:\n    - v: Shop/OrderService.listOrders\n  Close:\n    - t: Web client/My orders\n    - c: shop/OrderService.closeOrder\n    - e: Shop/OrderClosed\n    - v: Shop/OrderService.listOrders\n"
        assertEquals(same.withoutPlaces(), map("a.em.yaml" to emlang).graph.withoutPlaces())
    }

    // --- nav-r21, nav-r22

    private fun NavigationGraph.told() = sequences.map { "${it.actor} ${it.name}: ${it.steps.joinToString(" ") { step -> step.substringAfterLast('.').substringAfterLast('/') }}" }

    @Test
    fun eachJourneyIsASequenceOfEachPerson() {
        val book = "# Shop\n## Buy\n```mermaid\n${mermaid("rmo Shop.listOrders", "ui Client.Orders", "rmo Shop.searchStock", "ui Client.New", "cmd Order.placeOrder", "evt Shop.OrderPlaced", "rmo Shop.listOrders", "ui Client.Orders", "ui Clerk.Desk")}\n```\n" +
            "## Close\n```mermaid\n${mermaid("ui Client.Orders", "cmd Shop.closeOrder", "evt Shop.OrderClosed", "rmo Shop.listOrders")}\n```\n"
        val graph = map("a.md" to book).graph
        assertEquals(listOf("Client Buy: Orders New placeOrder Orders", "Clerk Buy: Desk", "Client Close: Orders closeOrder Orders"), graph.told())
        assertEquals(listOf("Order.placeOrder", "Shop.closeOrder"), graph.actions.map { it.label })
        assertEquals("Shop.searchStock", graph.views.single { it.name == "searchStock" }.label)
        // a view that no screen has is a step too, and one that goes on to its screen is not another
        assertEquals(listOf("Client a: Cart placeOrder getOrder"), graph("ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced", "rmo Shop.getOrder").told())
    }

    @Test
    fun aViewBetweenTwoScreensIsOnlyOfTheSecond() {
        fun views(vararg frames: String) = graph(*frames, zdls = emptyList()).let { graph -> graph.screens.map { "${it.id} ${it.views.map { view -> view.substringAfterLast('.') }}" } to graph.edges.map { "${it.from} ${it.kind} ${it.to}" } }
        assertEquals(
            listOf("Client.Orders [listOrders]", "Client.New [searchStock]") to listOf("Client.Orders NEXT Client.New"),
            views("rmo Shop.listOrders", "ui Client.Orders", "rmo Shop.searchStock", "ui Client.New"),
        )
        assertEquals(
            listOf("Client.Orders [listOrders]", "Client.New [listCoupons, searchStock]"),
            views("rmo Shop.listOrders", "ui Client.Orders", "rmo Shop.listCoupons", "rmo Shop.searchStock", "ui Client.New").first,
        )
        assertEquals(listOf("Client.Orders [listOrders]"), views("ui Client.Orders", "rmo Shop.listOrders").first)
    }

    @Test
    fun theMapOfOneFileSaysWhereItLeads() {
        val files = listOf(
            "buy.mmd" to mermaid("ui Client.Cart", "cmd Shop.placeOrder", "evt Shop.OrderPlaced", "rmo Shop.listOrders"),
            "orders.mmd" to mermaid("rmo Shop.listOrders", "ui Client.Orders", "cmd Shop.closeOrder", "evt Shop.OrderClosed"),
        ).map { (path, text) -> EventModelFile("em/$path", text) }
        val whole = NavigationMaps().read(files, listOf(shop)).graph
        val one = NavigationMaps().read(files, listOf(shop), only = "EM\\buy.mmd").graph
        assertEquals(listOf("em/buy.mmd"), one.files.map { it.file })
        assertEquals(listOf("placeOrder"), one.actions.map { it.name })
        assertEquals(listOf("Client.Cart", "Client.Orders"), one.screens.map { it.id }.take(2))
        assertEquals(emptyList(), one.screen("Client.Orders").actions)
        assertEquals(whole.action("placeOrder").results, one.action("placeOrder").results)
        assertEquals(listOf("em/buy.mmd"), (one.findings.map { it.place.file } + "em/buy.mmd").distinct())
        assertTrue(one.unused.isEmpty() && whole.unused.isNotEmpty())
        val cards = one.screens.map { it.id } + one.actions.map { it.id }
        assertTrue(one.edges.all { it.from in cards && it.to in cards } && one.sequences.all { it.steps.all(cards::contains) })
        assertTrue(one.commands.map { it.name } == listOf("placeOrder") && one.events.map { it.name } == listOf("OrderPlaced"))
    }

    // --- nav-r15

    private val unknown = emptyList<ZdlFile>()

    private fun NavigationView.shown() = "$name $kind $fieldsFrom " + output.map { field -> "${field.name}:${field.type}${if (field.isList) "[]" else ""}${field.fields.map { it.name }.ifEmpty { "" }}" }

    @Test
    fun aModelWithoutZdlsHasTheFieldsThatItWrites() {
        val frames = arrayOf(
            "ui Client.Clubs", "rmo Bookings.listClubs { name: String, slug: String }", "cmd Bookings.book { slug: String, startsAt: LocalDateTime, termsVersion: Integer }",
            "evt Bookings.Booked", "rmo Bookings.listMyBookings { total: Integer, bookings: [{ startsAt: LocalDateTime }] }", "ui Client.Mine", "rmo Bookings.listClubs { city: String }",
            "rmo Bookings.getHelp", "rmo Bookings.listNews", "rmo Bookings.getClub { name: String }",
        )
        val graph = graph(*frames, zdls = unknown)
        assertEquals(
            listOf(
                "listClubs LIST MODEL [name:String, slug:String, city:String]", "listMyBookings DETAIL MODEL [total:Integer, bookings:null[][startsAt]]",
                "getHelp null null []", "listNews LIST null []", "getClub DETAIL MODEL [name:String]",
            ),
            graph.views.map { it.shown() },
        )
        assertTrue(graph.views.all { view -> view.zdl == null && view.type == null && view.output.all { it.required && it.values.isEmpty() && it.description == null } })
        val book = graph.action("book")
        assertEquals(listOf("slug" to SHOWN, "startsAt" to TYPED, "termsVersion" to MISSING), book.input.map { it.field.name to it.origin })
        assertEquals(listOf(NavigationFieldsFrom.MODEL, false), listOf(book.fieldsFrom, book.isInZdl))
        assertEquals(listOf("'book' needs termsVersion, which no screen shows before and nobody knows by heart."), graph.found("input-missing"))
        assertEquals(listOf("book -> Client.Mine [Booked]"), graph.edges(SUCCESS))
        // one that does not write its fields may show anything
        val blind = graph(*frames.also { it[1] = "rmo Bookings.other" }, zdls = unknown).action("book")
        assertEquals(listOf(TYPED, TYPED, null), blind.input.map { it.origin })
        assertNull(graph("ui Client.A", "cmd Bookings.book", zdls = unknown).action("book").fieldsFrom)
    }

    @Test
    fun withoutAZdlNobodyKnowsWhatAnIdIsOf() {
        fun origin(view: String, input: String) = graph("ui Client.A", "rmo B.see { $view }", "cmd B.take { $input: String }", zdls = unknown).action("take").input.single().origin
        assertEquals(listOf(SHOWN, null, null, MISSING), listOf(origin("id: UUID", "id"), origin("id: UUID", "bookingId"), origin("bookingId: UUID", "id"), origin("name: String", "id")))
        assertEquals(listOf(null, SHOWN, MISSING), listOf(origin("bookings: Booking[]", "id"), origin("bookings: [{ id: UUID }]", "id"), origin("tags: String[]", "id")))
    }

    /** What is inside a type that no ZDL has is not known, so nothing is missing because of it. */
    @Test
    fun aFieldOfAnUnknownTypeMayHaveAnythingInside() {
        listOf("order: Order", "lines: [{ product: Product }]", "order:", "lines: [{ product: }]").forEach { view ->
            val graph = graph("ui Client.A", "rmo Shop.getOrder { $view }", "cmd Shop.ship { id: String, customerId: String, orderVersion: Integer }", zdls = unknown)
            assertEquals(listOf(null, null, null), graph.action("ship").input.map { it.origin }, view)
            assertEquals(emptyList(), graph.found("input-missing"))
        }
        assertEquals(1, graph("ui Client.A", "rmo Shop.getOrder { name: String }", "cmd Shop.ship { orderVersion: Integer }", zdls = unknown).found("input-missing").size)
    }

    @Test
    fun theZdlGoesBeforeWhatTheModelWrites() {
        val graph = graph("ui Client.Orders", "rmo Shop.listOrders { nothing: String }", "cmd Shop.closeOrder { nothing: String }")
        assertEquals("listOrders LIST ZDL [customerRef:String, total:BigDecimal, status:OrderStatus]", graph.views.first().shown())
        assertEquals(listOf("id"), graph.action("closeOrder").input.map { it.field.name })
        assertEquals(NavigationFieldsFrom.ZDL, graph.action("closeOrder").fieldsFrom)
    }

    @Test
    fun sketchesHaveAMapOnlyWhenThereIsNothingElse() {
        val sketch = mermaid("ui Client.Orders", "rmo ListOrders { sku: String }", "cmd Close { id: UUID }", "evt Closed", "rmo ListOrders")
        val emlang = "slices:\n  A:\n    - t: Clerk/Desk\n    - c: pack\n    - e: Packed\n"
        val both = map("a.mmd" to sketch, "b.em.yaml" to emlang, "c.md" to "# T\n```mermaid\n$sketch\n```\n")
        assertEquals(listOf("Client.Orders", "Clerk.Desk"), both.graph.screens.map { it.id })
        assertEquals(listOf("Client.Orders/Close", "Clerk.Desk/pack"), both.graph.actions.map { it.id })
        assertEquals("ListOrders LIST MODEL [sku:String]", both.graph.views.single().shown())
        assertEquals(setOf(NavigationFileState.SKETCH), both.graph.files.map { it.state }.toSet())
        assertEquals(listOf("Client.Real"), map("a.mmd" to sketch, "b.em.yaml" to emlang, "c.mmd" to mermaid("ui Client.Real", "cmd Shop.closeOrder")).graph.screens.map { it.id })
    }

    // --- nav-r16

    @Test
    fun anArrayInsideIsATableThatOpensItsDetail() {
        val zdl = """
            config { id "urn:acme:desk" }
            @aggregate entity Booking { @required startsAt LocalDateTime, players Player[] }
            entity Player { name String, tags Tag[] }
            @aggregate entity Club { name String }
            entity Tag { word String }
            output Day { total Integer, bookings Booking[], clubs Club[], notes String[], first Booking }
            input DayInput { days Booking[] }
            @ui("/desk")
            service Desk for (Booking, Club) {
                @get("/day") getDay() Day
                @get("/{id}") getBooking(id) Booking
                openDay(DayInput) Day withEvents DayOpened
            }
            event DayOpened { id String }
        """
        val graph = graph("ui Clerk.Day", "rmo Desk.getDay", "cmd Desk.openDay", zdls = listOf(ZdlFile("desk.zdl", zdl)))
        assertEquals(
            listOf("getDay DETAIL ZDL [total:Integer, bookings:Booking[][startsAt, players], clubs:Club[][name], notes:String[], first:Booking]", "getBooking DETAIL ZDL [startsAt:LocalDateTime, players:Player[][name, tags]]"),
            graph.views.map { it.shown() },
        )
        assertEquals(listOf("Day -> Clerk.#Desk.Desk.getBooking [Desk.Desk.getDay]"), graph.edges(OPEN))
        val columns = graph.action("openDay").input.single().field.fields
        assertEquals(listOf(emptyList(), emptyList()), columns.map { it.fields })
        assertTrue(""""name":"players","title":"Players","type":"Player","isList":true,"required":false,"values":[],"description":null,"fields":[]}""" in graph.toJson())
        assertTrue(""""kind":"detail","fieldsFrom":"zdl",""" in graph.toJson() && """"isInZdl":true,"fieldsFrom":"zdl",""" in graph.toJson())
    }
}

/** The graph without what depends on the text that it was read from. */
internal fun NavigationGraph.withoutPlaces(journeys: Boolean = true) = copy(
    screens = screens.map { it.copy(sources = emptyList(), journeys = if (journeys) it.journeys else emptyList()) },
    actions = actions.map { it.copy(label = it.label.lowercase(), sources = emptyList(), journeys = if (journeys) it.journeys else emptyList()) },
    sequences = if (journeys) sequences.map { it.copy(file = "") } else emptyList(),
    views = views.map { it.copy(label = it.label.lowercase(), sources = emptyList()) },
    commands = commands.map { it.copy(sources = emptyList()) },
    events = events.map { it.copy(sources = emptyList()) },
    findings = findings.map { it.copy(place = NavigationPlace("", 0, 0, 0)) }.sortedBy { it.ruleId + it.message },
    files = emptyList(),
)

/** The diagrams have tests of their own, in dsl-views. */
internal fun NavigationGraph.withoutDiagrams() = copy(
    views = views.map { it.copy(diagram = null) }, commands = commands.map { it.copy(diagram = null) }, events = events.map { it.copy(diagram = null) },
)
