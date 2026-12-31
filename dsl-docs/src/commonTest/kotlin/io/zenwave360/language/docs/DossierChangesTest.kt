package io.zenwave360.language.docs

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

/** What changed since another version, spec:flows/dossier#dos-r14 #dos-r15. */
class DossierChangesTest {

    private val docs = DslDocs()

    private val shop = """
        config { title "Shop - Orders" }
        apis { zdl client Billing "./billing.zdl" }
        /** An order. */
        @aggregate
        @lifecycle(field: status, initial: NEW)
        entity Order {
            code String required maxlength(10)
            status OrderStatus
            address Address
        }
        entity Address { street String }
        entity Line { sku String }
        relationship OneToMany { Order{lines} to Line }
        enum OrderStatus { NEW(1) PAID(2) }
        rules (Order) { @invariant paidOnce "An order is paid once" }
        rules { limit "At most ten orders" }
        @rest("/orders")
        service Orders for (Order) {
            /** Creates it. */
            @post
            create(OrderInput) Order withEvents Created
            @transition(from: NEW, to: PAID)
            @calls(zdl: Billing, command: BillingService.charge)
            @rules(paidOnce)
            pay(id) Order withEvents Paid Told
            @get("/summary")
            summary() Summary
        }
        @aggregate entity Draft { text String address Address }
        service Drafts for (Draft) { save(Draft) Draft withEvents Saved }
        input OrderInput { code String node Node }
        input Node { name String }
        output Summary { total Integer status OrderStatus }
        /** It was created. */
        @asyncapi({channel: "orders", topic: "shop.orders", key: code})
        event Created { code String address Address }
        event Paid { code String }
        event Told { code String }
        event Saved { text String }
    """.trimIndent()

    private val buy = """
        systems { @zdl("orders.zdl") Orders { service Orders { commands: create, pay } } }
        /** From the cart to the money. */
        flow BuyFlow {
            rules { @invariant once "Only once" }
            /** The customer buys. */
            @actor(Customer)
            start Buy { code String }
            when Buy do create { service Orders.Orders emits Created }
            /** Takes the money. */
            when Created do pay { service Orders.Orders emits Paid emits Told }
            end { completed: Paid }
        }
    """.trimIndent()

    private val useCase = "# Buy\n\n- **Actor:** Customer\n- **Goal:** get it\n- **Outcomes:**\n  - bought\n  - sold out\n- **Model:** [f](buy.zfl#BuyFlow), [d](orders.zdl#Draft)\n"

    private val zdl = DocsSource(SourceKind.ZDL, "orders.zdl", shop)
    private val zfl = DocsSource(SourceKind.ZFL, "buy.zfl", buy)
    private val md = DocsSource(SourceKind.USE_CASE, "buy.md", useCase)

    private fun input(now: List<DocsSource>, before: List<DocsSource>, label: String = "v1") =
        DossierInput(now, DossierSelection(DossierPreset.ARCHITECTS), since = DossierSince(label, before))

    private fun nodes(outline: DossierOutline): List<DossierNode> {
        fun all(node: DossierNode): List<DossierNode> = listOf(node) + node.children.flatMap(::all)
        return outline.parts.flatMap(::all)
    }

    private fun section(content: String): List<String> {
        val lines = content.lines()
        val start = lines.indexOfFirst { it.startsWith("## Changes") }
        assertTrue(start >= 0, content)
        return lines.drop(start + 1).takeWhile { !it.startsWith("#") && it != "Nothing is selected." }.filter { it.isNotBlank() }
    }

    private fun slug(heading: String) = heading.lowercase().replace(Regex("[^a-z0-9 _-]"), "").replace(" ", "-")

    private fun assertLinks(page: String) {
        var fenced = false
        val prose = page.lines().filter { line -> if (line.startsWith("```")) { fenced = !fenced; false } else !fenced }
        val used = mutableSetOf<String>()
        val counts = mutableMapOf<String, Int>()
        for (line in prose) {
            val base = slug(Regex("^#{1,6} (.+)$").find(line)?.groupValues?.get(1) ?: continue)
            var slug = base
            while (slug in used) { counts[base] = (counts[base] ?: 0) + 1; slug = "$base-${counts[base]}" }
            used += slug
        }
        for (link in Regex("\\]\\(#([^)]*)\\)").findAll(prose.joinToString("\n"))) assertContains(used, link.groupValues[1], "no heading for the link")
    }

    private fun List<String>.withoutLinks() = map { it.replace(Regex("\\[([^\\]]*)\\]\\(#[^)]*\\)"), "$1") }

    /** The lines of the section, without links, once the document has nothing wrong. */
    private fun changes(input: DossierInput): List<String> {
        val dossier = docs.dossier(input)
        assertEquals(emptyList(), dossier.problems.filter { it.severity == DossierSeverity.ERROR || it.kind == DossierProblemKind.UNREADABLE })
        assertLinks(dossier.content)
        return section(dossier.content).withoutLinks()
    }

    /** What a ZDL has changed, as lines of the section. */
    private fun changed(now: String, before: String = shop) = changes(input(listOf(zdl.copy(content = now)), listOf(zdl.copy(content = before))))

    private fun String.with(old: String, new: String): String { assertContains(this, old); return replaceFirst(old, new) }

    private val none = listOf("No changes in the use cases, the flows and the models.")

    // ---- nothing changed ---------------------------------------------------------------------

    @Test
    fun withoutChangesTheSectionSaysSo() {
        val sources = listOf(md, zfl, zdl)
        assertEquals(none, changes(input(sources, sources)))
        assertTrue(nodes(docs.dossierOutline(input(sources, sources))).all { it.change == null })
        assertEquals(none, changes(input(emptyList(), emptyList())))
    }

    @Test
    fun withoutABaseNothingIsDifferent() {
        val plain = DossierInput(listOf(md, zfl, zdl), DossierSelection(DossierPreset.ARCHITECTS))
        assertFalse("Changes" in docs.dossier(plain).content)
        for (text in listOf(Json.encodeToString(DossierInput.serializer(), plain), Json.encodeToString(DossierResult.serializer(), docs.dossierRequest(plain)))) {
            assertFalse("since" in text)
            assertFalse("\"change\"" in text)
        }
        // With one, only the section, its line in the contents and the marks are more.
        val content = docs.dossier(plain.copy(since = DossierSince("v1", listOf(md, zfl, zdl.copy(content = shop.with("street String", "road String")))))).content
        val start = content.indexOf("## Changes since")
        val rest = content.removeRange(start, content.indexOf("\n## ", start) + 1).replace("- [Changes since `v1`](#changes-since-v1)\n", "").replace("**Changed**\n\n", "")
        assertEquals(docs.dossier(plain).content, rest)
        assertEquals(plain.selection.toJson(), docs.dossierRequest(plain.copy(since = DossierSince("v1", emptyList()))).selection.toJson())
    }

    @Test
    fun theFormOfTheTextIsNotAChange() {
        assertEquals(none, changed(shop.lines().joinToString("\n") { it.trim() }))
        assertEquals(none, changed(shop.with("entity Address {", "\n\n// a comment\n\nentity   Address\n{ /* another */ ")))
        assertEquals(none, changed(shop.with("/** An order. */", "/**\n * An\n * order.\n */")))
        assertEquals(none, changed(shop.with("@transition(from: NEW, to: PAID)", "@transition(to: [PAID], from: [NEW])")))
        assertEquals(none, changed(shop.with("@asyncapi({channel: \"orders\", topic: \"shop.orders\", key: code})", "@asyncapi({key: code, topic: 'shop.orders', channel: \"orders\"})")))
        val flow = "// first\n" + buy.replace("\n    ", "\n\t /* x */ ").with("Takes the money.", "\n * Takes the\n * money.\n ")
        val text = "---\nid: 1\n---\n" + useCase.replace("- **", "* **").replace("  - ", "    * ")
        assertEquals(none, changes(input(listOf(md.copy(content = text), zfl.copy(content = flow), zdl), listOf(md, zfl, zdl))))
    }

    @Test
    fun lineEndingsAreNotAChange() {
        val sources = listOf(md, zfl, zdl)
        val windows = sources.map { it.copy(content = it.content.replace("\n", "\r\n")) }
        assertEquals(none, changes(input(sources, windows)))
        assertEquals(none, changes(input(windows, sources)))
    }

    @Test
    fun theOrderOfTheDeclarationsIsNotAChange() {
        val saved = "event Saved { text String }"
        assertEquals(
            none,
            changed("$saved\n" + shop.with(saved, "").with("NEW(1) PAID(2)", "PAID(2) NEW(1)").with("code String node Node", "node Node code String")
                .with("withEvents Paid Told", "withEvents Told Paid")),
        )
        val first = "    when Buy do create { service Orders.Orders emits Created }\n"
        val end = "    end { completed: Paid }\n"
        val whens = buy.with(first, "").with(end, first + end)
        val ends = useCase.with("  - bought\n  - sold out", "  - sold out\n  - bought")
        assertEquals(none, changes(input(listOf(md.copy(content = ends), zfl.copy(content = whens), zdl), listOf(md, zfl, zdl))))
    }

    // ---- each kind ---------------------------------------------------------------------------

    @Test
    fun aCommandIsNewChangedOrRemoved() {
        assertEquals(listOf("**Commands**", "- New: `cancel`"), changed(shop.with("@get(", "cancel(id) Order\n@get(")))
        assertEquals(listOf("**Commands**", "- Removed: `cancel`"), changed(shop, shop.with("@get(", "cancel(id) Order\n@get(")))
        fun check(command: String, old: String, new: String, told: String) = assertEquals(listOf("**Commands**", "- Changed: `$command` ($told)"), changed(shop.with(old, new)), new)
        check("create", "create(OrderInput)", "create(OrderInput?)", "input: `OrderInput`")
        check("create", "create(OrderInput)", "create(id, OrderInput)", "input: +`id`")
        check("create", "create(OrderInput)", "create(Node)", "input: +`Node`, -`OrderInput`")
        check("summary", "summary() Summary", "summary() Summary[]", "output: `Summary`")
        check("pay", "pay(id) Order ", "pay(id) Order | Summary ", "errors: +`Summary`")
        check("pay", "withEvents Paid Told", "withEvents Paid", "events: -`Told`")
        check("pay", "withEvents Paid Told", "withEvents [Paid | Told]", "events: `Paid`, `Told`")
        check("summary", "@get(\"/summary\")", "@get(\"/total\")", "triggers: +`GET /orders/total`, -`GET /orders/summary`")
        check("summary", "@get(\"/summary\")", "@get({path: \"/summary\", params: {a: String}})", "trigger annotations: `@get`")
        check("summary", "@get(\"/summary\")", "@get(\"/summary\") @paginated", "annotations: +`@paginated`")
        check("pay", "BillingService.charge", "BillingService.hold", "calls: +`BillingService.hold`, -`BillingService.charge`")
        check("pay", "@rules(paidOnce)", "@rules(limit)", "rules: +`limit`, -`paidOnce`")
        check("create", "/** Creates it. */", "/** Makes it. */", "description")
        check("create", "input OrderInput { code String", "input OrderInput { note String code Integer", "input fields: +`note`, `code`")
        check("create", "input Node { name String", "input Node { name String required", "input fields: `Node.name`")
        check("summary", "{ total Integer", "{", "output fields: -`total`")
    }

    @Test
    fun anAggregateIsNewChangedOrRemoved() {
        assertEquals(listOf("**Aggregates**", "- New: `Cart`"), changed("$shop\n@aggregate entity Cart { a String }"))
        assertEquals(listOf("**Aggregates**", "- Removed: `Cart`"), changed(shop, "$shop\n@aggregate entity Cart { a String }"))
        fun check(old: String, new: String, told: String) = assertEquals(listOf("**Aggregates**", "- Changed: `Order` ($told)"), changed(shop.with(old, new)), new)
        check("code String required maxlength(10)", "currency String", "fields: +`currency`, -`code`")
        check("maxlength(10)", "maxlength(12)", "fields: `code`")
        check("code String required", "/** Its code. */ code String required", "fields: `code`")
        check("address Address\n", "\n", "fields: -`address`")
        check("sku String", "sku Integer", "fields: `Line.sku`")
        check("Order{lines}", "Order{items}", "relationships: +`items`, -`lines`")
        check("OneToMany", "OneToOne", "relationships: `lines`")
        check("initial: NEW", "initial: PAID", "lifecycle: `initial state`")
        check("An order.", "The order.", "description")
        assertEquals(
            listOf("**Commands**", "- Changed: `pay` (transition)", "**Aggregates**", "- Changed: `Order` (lifecycle: `pay()`)"),
            changed(shop.with("from: NEW, to: PAID", "from: [NEW, PAID], to: PAID")),
        )
    }

    @Test
    fun anEntityWithoutAnAggregateIsAnElementToo() {
        val loose = "$shop\nentity Loose { a String }"
        assertEquals(listOf("**Entities**", "- New: `Loose`"), changed(loose))
        assertEquals(listOf("**Entities**", "- Changed: `Loose` (fields: `a`)"), changed(loose.with("{ a String }", "{ a Integer }"), loose))
        assertContains(docs.dossier(input(listOf(zdl.copy(content = loose)), listOf(zdl))).content, "\n#### Entity `Loose`\n\n**New**\n\n")
        assertEquals(listOf("**Entities**", "- Removed: `Loose`"), changed(shop, loose))
    }

    @Test
    fun anEventIsNewChangedOrRemoved() {
        assertEquals(listOf("**Events**", "- New: `Lost`"), changed("$shop\nevent Lost { a String }"))
        assertEquals(listOf("**Events**", "- Removed: `Lost`"), changed(shop, "$shop\nevent Lost { a String }"))
        fun check(old: String, new: String, told: String) = assertEquals(listOf("**Events**", "- Changed: `Created` ($told)"), changed(shop.with(old, new)), new)
        check("channel: \"orders\"", "channel: \"sales\"", "channel")
        check("topic: \"shop.orders\", ", "", "topic")
        check("key: code}", "key: id}", "key")
        check("key: code}", "key: code, api: Events}", "annotations: +`@asyncapi`")
        check("It was created.", "It is there.", "description")
        check("event Created { code String", "event Created { code String at Instant", "fields: +`at`")
    }

    @Test
    fun aRuleIsNewChangedOrRemoved() {
        assertEquals(listOf("**Rules**", "- New: `most`"), changed(shop.with("rules { limit", "rules { most \"m\"\nlimit")))
        assertEquals(listOf("**Rules**", "- Removed: `limit`"), changed(shop.with("rules { limit \"At most ten orders\" }", "")))
        assertEquals(listOf("**Rules**", "- Changed: `limit` (text)"), changed(shop.with("At most ten", "At most five")))
        assertEquals(listOf("**Rules**", "- Changed: `paidOnce` (annotations: -`@invariant`)"), changed(shop.with("@invariant ", "")))
        // It has no heading of its own: the link goes to the rules of its context, and the mark is in its line.
        val page = docs.dossier(input(listOf(zdl.copy(content = shop.with("At most ten", "At most five"))), listOf(zdl))).content
        assertContains(page, "- Changed: [`limit`](#rules) (text)")
        assertContains(page, "- `limit` (**Changed**): At most five orders\n")
    }

    @Test
    fun aFlowIsNewChangedOrRemoved() {
        fun check(old: String, new: String, told: String) =
            assertEquals(listOf("**Flows**", "- Changed: Buy flow ($told)"), changes(input(listOf(zfl.copy(content = buy.with(old, new)), zdl), listOf(zfl, zdl))), new)
        check("From the cart", "All the way", "description")
        check("Takes the money.", "Asks for the money.", "steps: `pay`")
        check("@actor(Customer)", "@actor(Clerk)", "starts: `Buy`; actors: +`Clerk`, -`Customer`")
        check("when Created do pay", "@actor(Clerk) when Created do pay", "steps: `pay`; actors: +`Clerk`")
        check("when Created do pay", "when Buy do pay", "steps: `pay`")
        check("emits Paid emits Told", "emits Paid", "steps: `pay`; events: -`Told`")
        check("completed: Paid", "completed: Told", "ends: `completed`")
        check("completed: Paid", "completed: Paid\n        told: Told", "ends: +`told`")
        check("Only once", "Once or twice", "rules: `once`")
        check("@invariant once", "@invariant twice", "rules: +`twice`, -`once`")
        check("start Buy { code String }", "start Buy { code String amount Integer }", "starts: `Buy`")
        assertEquals(listOf("**Flows**", "- New: Buy flow"), changes(input(listOf(zfl, zdl), listOf(zdl))))
        assertEquals(listOf("**Flows**", "- Removed: `Buy flow`"), changes(input(listOf(zdl), listOf(zfl, zdl))))
    }

    @Test
    fun aUseCaseIsNewChangedOrRemoved() {
        fun check(old: String, new: String, told: String, title: String = "Buy") =
            assertEquals(listOf("**Use cases**", "- Changed: $title ($told)"), changes(input(listOf(md.copy(content = useCase.with(old, new)), zfl, zdl), listOf(md, zfl, zdl))), new)
        check("Customer", "Clerk", "actor")
        check("get it", "have it", "goal")
        check("sold out", "gone", "outcomes")
        check(", [d](orders.zdl#Draft)", "", "model")
        check("# Buy", "# Purchase", "title", title = "Purchase")
        assertEquals(listOf("**Use cases**", "- New: Buy"), changes(input(listOf(md, zfl, zdl), listOf(zfl, zdl))))
        assertEquals(listOf("**Use cases**", "- Removed: `Buy`"), changes(input(listOf(zfl, zdl), listOf(md, zfl, zdl))))
    }

    @Test
    fun aBoundedContextHasATitleAndADescription() {
        val described = "/** The shop. */\n$shop"
        assertEquals(listOf("**Bounded contexts**", "- Changed: Sales (title)"), changed(shop.with("Shop - Orders", "Sales")))
        assertEquals(listOf("**Bounded contexts**", "- Changed: Shop - Orders (description)"), changed(described.with("The shop", "Our shop"), described))
        val page = docs.dossier(input(listOf(zdl.copy(content = shop.with("Shop - Orders", "Sales"))), listOf(zdl))).content
        assertContains(page, "- Changed: [Sales](#sales-1) (title)")
        assertContains(page, "\n### Sales\n\n**Changed**\n\n")
        val other = DocsSource(SourceKind.ZDL, "x.zdl", "config { title \"X\" }")
        assertEquals(listOf("**Bounded contexts**", "- New: `X` (left out)"), changes(input(listOf(zdl, other), listOf(zdl))))
        assertEquals(listOf("**Bounded contexts**", "- Removed: `X`"), changes(input(listOf(zdl), listOf(zdl, other))))
    }

    private fun flow(now: String, before: String) = changes(input(listOf(zfl.copy(content = now), zdl), listOf(zfl.copy(content = before), zdl)))

    @Test
    fun theOrderOfAFlowCountsWhereThePageFollowsIt() {
        // The first start is the one of the happy path.
        val again = buy.with("when Buy do", "start Again { code String }\n    when Buy, Again do")
        val start = "    start Again { code String }\n"
        val first = again.with(start, "").with("    /** The customer buys. */", start + "    /** The customer buys. */")
        assertEquals(listOf("**Flows**", "- Changed: Buy flow (starts: `Again`, `Buy`)"), flow(first, again))
        // So is the first outcome of a command.
        assertEquals(listOf("**Flows**", "- Changed: Buy flow (steps: `pay`)"), flow(buy.with("emits Paid emits Told", "emits Told emits Paid"), buy))
        // And the order of what one event runs, but not of what others run.
        val pay = "    when Created do pay { service Orders.Orders emits Paid }\n"
        val summary = "    when Created do summary { service Orders.Orders emits Told }\n"
        val create = "    when Buy do create { service Orders.Orders emits Created }\n"
        fun of(vararg whens: String) = "flow BuyFlow {\n    start Buy { code String }\n${whens.joinToString("")}    end { completed: Paid told: Told }\n}"
        val before = of(create, pay, summary)
        assertEquals(listOf("**Flows**", "- Changed: Buy flow (order of the commands)"), flow(of(create, summary, pay), before))
        assertEquals(none, flow(of(pay, create, summary), before))
        assertEquals(none, flow(of(pay, summary, create), before))
        assertEquals(listOf("**Flows**", "- Changed: Buy flow (steps: -`summary`; events: -`Told`)"), flow(of(create, pay), before))
    }

    @Test
    fun oneWhenForTwoEventsIsTwoWhens() {
        val head = "flow BuyFlow {\n    start Buy { a String }\n    start Again { a String }\n"
        val one = "$head    when Buy, Again do create { service Orders.Orders emits Created }\n    end { completed: Created }\n}"
        val body = "do create { service Orders.Orders emits Created }"
        val two = "$head    when Again $body\n    when Buy $body\n    end { completed: Created }\n}"
        assertEquals(none, flow(two, one))
        assertEquals(none, flow(one, two))
        // A command that several blocks run, in another order.
        assertEquals(none, flow(two.with("    when Again $body\n    when Buy $body\n", "    when Buy $body\n    when Again $body\n"), two))
        assertEquals(listOf("**Flows**", "- Changed: Buy flow (steps: `create`)"), flow(two.with("    when Again $body\n", ""), two))
    }

    @Test
    fun theSystemsOfAFlowAreCompared() {
        val more = " @zdl(\"billing.zdl\") Billing { service BillingService { commands: charge } } }"
        fun told(now: String, before: String) = docs.dossier(input(listOf(zfl.copy(content = now), zdl), listOf(zfl.copy(content = before), zdl))).content.let(::section).withoutLinks()
        assertEquals(listOf("**Flows**", "- Changed: Buy flow (systems: `Orders`)"), told(buy.with("orders.zdl", "sales.zdl"), buy))
        val added = buy.with("pay } } }", "pay } }$more")
        assertEquals(listOf("**Flows**", "- Changed: Buy flow (systems: +`Billing`)"), told(added, buy))
        assertEquals(listOf("**Flows**", "- Changed: Buy flow (systems: -`Billing`)"), told(buy, added))
        assertEquals(none, told(buy.with("orders.zdl", "./x/../orders.zdl"), buy))
    }

    @Test
    fun theEndsAndTheViewOfAFlowAreCompared() {
        val view = buy.with("    end { completed: Paid }", "    view Buying by Order.code { Order }\n    end { completed: Paid { Order: PAID } }")
        val states = flow(view.with("Order: PAID", "Order: NEW"), view)
        assertEquals(listOf("**Flows**", "- Changed: Buy flow (ends: `completed`)"), states)
        assertEquals(listOf("**Flows**", "- Changed: Buy flow (view)"), flow(view.with("Order.code {", "Order.status {"), view))
    }

    @Test
    fun whatTheModelSaysOfAFieldIsCompared() {
        val rich = shop.with("event Told { code String }", "event Told { @old(1) code String = \"a\" }")
        for ((old, new) in listOf("@old(1)" to "@old(2)", "= \"a\"" to "= \"b\"")) assertEquals(listOf("**Events**", "- Changed: `Told` (fields: `code`)"), changed(rich.with(old, new), rich), new)
        val timed = shop.with("@rules(paidOnce)", "@timer(\"daily\")\n@rules(paidOnce)")
        assertEquals(listOf("**Commands**", "- Changed: `pay` (triggers: +`timer hourly`, -`timer daily`)"), changed(timed.with("daily", "hourly"), timed))
        assertEquals(listOf("**Aggregates**", "- Changed: `Order` (annotations: +`@audited`)"), changed(shop.with("@lifecycle", "@audited\n@lifecycle")))
        val rule = shop.with("rules { limit", "rules { /** Why. */ limit")
        assertEquals(listOf("**Rules**", "- Changed: `limit` (description)"), changed(rule.with("Why.", "Because."), rule))
        val related = shop.with("relationship OneToMany { Order{lines} to Line }", "relationship OneToMany { /** Its lines. */ Order{lines} to Line }\nrelationship ManyToOne { Order to Draft }")
        assertEquals(listOf("**Aggregates**", "- Changed: `Order` (relationships: `lines`)"), changed(related.with("Its lines.", "The lines."), related))
        assertEquals(listOf("**Aggregates**", "- Changed: `Order` (relationships: -`Order to Draft`)"), changed(related.with("relationship ManyToOne { Order to Draft }", ""), related))
        // Two types down, but not inside another aggregate.
        val deep = shop.with("entity Address { street String }", "entity Address { street String city City }\nentity City { name String }").with("event Told {", "event Told { draft Draft")
        assertEquals(
            listOf("**Aggregates**", "- Changed: `Order` (fields: `City.name`)", "- Changed: `Draft` (fields: `City.name`)", "**Events**", "- Changed: `Created` (fields: `City.name`)"),
            changed(deep.with("entity City { name String", "entity City { name Integer"), deep),
        )
    }

    @Test
    fun aTriggerIsTheSameHoweverItIsWritten() {
        assertEquals(none, changed(shop.with("@get(\"/summary\")", "@get({path: \"/summary\"})")))
        assertEquals(none, changed(shop.with("@rest(\"/orders\")", "").with("@post\n", "@post(\"/orders\")\n").with("@get(\"/summary\")", "@get(\"/orders/summary\")")))
    }

    @Test
    fun aCommandWithARepeatedNameIsToldWithItsService() {
        val two = shop.with("service Drafts for (Draft) {", "service Drafts for (Draft) { pay(id) Draft")
        val page = docs.dossier(input(listOf(zdl.copy(content = two.with("@rules(paidOnce)", ""))), listOf(zdl.copy(content = two)))).content
        assertEquals(listOf("**Commands**", "- Changed: [`Orders.pay`](#orderspay) (rules: -`paidOnce`)"), section(page))
        val rules = shop.with("rules { limit", "rules { paidOnce \"p\"\nlimit")
        assertEquals(listOf("**Rules**", "- Changed: `Order.paidOnce` (text)"), changed(rules.with("An order is paid once", "Once"), rules))
    }

    // ---- shared types, names, files ----------------------------------------------------------

    @Test
    fun aSharedTypeChangesEverythingThatShowsIt() {
        assertEquals(
            listOf("**Aggregates**", "- Changed: `Order` (fields: `Address.street`)", "- Changed: `Draft` (fields: `Address.street`)", "**Events**", "- Changed: `Created` (fields: `Address.street`)"),
            changed(shop.with("street String", "street Integer")),
        )
        assertEquals(
            listOf("**Commands**", "- Changed: `summary` (output fields: +`OrderStatus.LOST`)", "**Aggregates**", "- Changed: `Order` (fields: +`OrderStatus.LOST`)"),
            changed(shop.with("PAID(2)", "PAID(2) LOST(3)")),
        )
        // Of a new type inside, the field that brings it is enough.
        assertEquals(listOf("**Events**", "- Changed: `Paid` (fields: +`line`)"), changed(shop.with("event Paid { code String", "event Paid { code String line Line")))
        // A type that contains itself.
        val cycle = shop.with("input Node { name String", "input Node { child Node name String")
        assertEquals(listOf("**Commands**", "- Changed: `create` (input fields: `Node.name`)"), changed(cycle.with("child Node name String", "child Node name Integer"), cycle))
    }

    @Test
    fun aCopiedFieldIsTheOneItCopies() {
        val copy = "$shop\n@copy(Node)\nevent Copied { own String }"
        assertEquals(
            listOf("**Commands**", "- Changed: `create` (input fields: `Node.name`)", "**Events**", "- Changed: `Copied` (fields: `name`)"),
            changed(copy.with("input Node { name String", "input Node { name String maxlength(3)"), copy),
        )
    }

    @Test
    fun aRenameIsOneRemovedAndOneNew() {
        assertEquals(
            listOf("**Commands**", "- Changed: `pay` (events: +`Payed`, -`Paid`)", "**Events**", "- New: `Payed`", "- Removed: `Paid`"),
            changed(shop.with("event Paid {", "event Payed {").with("withEvents Paid", "withEvents Payed")),
        )
        // The names are the same, so their services tell them apart.
        assertEquals(listOf("**Commands**", "- New: `Papers.save`", "- Removed: `Drafts.save`"), changed(shop.with("service Drafts", "service Papers")))
        val file = changes(input(listOf(md.copy(path = "purchase.md")), listOf(md)))
        assertEquals(listOf("**Use cases**", "- New: Buy, in `purchase.md`", "- Removed: `Buy`, in `buy.md`"), file)
    }

    @Test
    fun eachElementHasItsContextWhenThereAreSeveral() {
        val billing = DocsSource(SourceKind.ZDL, "billing.zdl", "config { title \"Shop - Billing\" }\n@aggregate entity Order { a String }")
        val page = docs.dossier(input(listOf(zdl.copy(content = shop.with("code String required", "code Integer required")), billing), listOf(zdl))).content
        assertLinks(page)
        assertEquals(listOf("**Bounded contexts**", "- New: [Billing](#billing)", "**Aggregates**", "- New: [`Order`](#aggregate-order-1), in [Billing](#billing)", "- Changed: [`Order`](#aggregate-order), in [Orders](#orders) (fields: `code`)"), section(page))
        assertEquals(listOf("**Bounded contexts**", "- Removed: `Shop - Billing`", "**Aggregates**", "- Removed: `Order`, in Shop - Billing"), changes(input(listOf(zdl), listOf(zdl, billing))))
    }

    @Test
    fun aRepositoryThatWasNotThereIsNew() {
        val other = listOf("../api/a.zdl", "../api/b.zdl").map { DocsSource(SourceKind.ZDL, it, "event E { a String }") }
        val outline = docs.dossierOutline(input(listOf(zdl) + other, listOf(zdl)))
        assertEquals(listOf("../api/a.zdl", "../api/a.zdl#events.E", "../api/b.zdl", "../api/b.zdl#events.E"), nodes(outline).filter { it.change == DossierChange.NEW }.map { it.id })
        assertEquals(emptyList(), outline.problems.filter { it.kind == DossierProblemKind.UNREADABLE })
    }

    @Test
    fun onlyTheFlowThatChangedIsMarked() {
        val two = buy + "\n" + buy.substringAfter("*/\n").with("flow BuyFlow", "flow SellFlow")
        val input = input(listOf(zfl.copy(content = two.with("Only once", "Twice")), zdl), listOf(zfl.copy(content = two), zdl))
        assertEquals(listOf("**Flows**", "- Changed: Buy flow (rules: `once`)"), changes(input))
        assertEquals(listOf("buy.zfl#BuyFlow"), nodes(docs.dossierOutline(input)).filter { it.change != null }.map { it.id })
        assertEquals(listOf("**Flows**", "- New: Sell flow"), changes(input(listOf(zfl.copy(content = two), zdl), listOf(zfl, zdl))))
    }

    @Test
    fun thePathsAreTheOnesOfTheBaseFolder() {
        assertEquals(none, changes(input(listOf(zdl), listOf(zdl.copy(path = "../docs/./orders.zdl"))).copy(base = "/repo/docs")))
    }

    // ---- in the document ---------------------------------------------------------------------

    @Test
    fun whatIsLeftOutIsToldWithoutALink() {
        val start = input(listOf(zdl.copy(content = shop.with("street String", "road String"))), listOf(zdl))
        val input = start.copy(selection = docs.dossierCheck(start, "orders.zdl#events.Created", false))
        val page = docs.dossier(input).content
        assertLinks(page)
        assertEquals(
            listOf(
                "**Aggregates**", "- Changed: [`Order`](#aggregate-order) (fields: +`Address.road`, -`Address.street`)", "- Changed: [`Draft`](#aggregate-draft) (fields: +`Address.road`, -`Address.street`)",
                "**Events**", "- Changed: `Created` (left out; fields: +`Address.road`, -`Address.street`)",
            ),
            section(page),
        )
        assertContains(page, "#### Aggregate `Order`\n\n**Changed**\n\nAn order.")
        assertEquals(DossierChange.CHANGED, nodes(docs.dossierOutline(input)).first { it.id == "orders.zdl#events.Created" }.change)
        // Nothing selected still tells the changes.
        val nothing = DossierSelection(DossierPreset.ARCHITECTS, items = listOf("useCases", "flows", "blueprints", "adrs", "glossary", "lifecycles").map { DossierItem(it, false) })
        assertContains(docs.dossier(input.copy(selection = nothing)).content, "- Changed: `Order` (left out; fields: ")
    }

    @Test
    fun aLongListOfNamesIsCut() {
        val many = changed(shop.with("event Told { code String", "event Told { code String " + (1..10).joinToString(" ") { "f$it String" }))
        assertEquals(listOf("**Events**", "- Changed: `Told` (fields: ${(1..8).joinToString(", ") { "+`f$it`" }}, 2 more)"), many)
    }

    @Test
    fun everyMarkIsUnderItsHeading() {
        val page = docs.dossier(input(listOf(md, zfl, zdl), emptyList())).content
        assertLinks(page)
        for (heading in listOf("### Buy", "## Buy flow", "### Shop - Orders", "#### Aggregate `Order`", "##### `create`", "##### `Created`")) assertContains(page, "\n$heading\n\n**New**\n\n")
        val places = listOf("\n## Contents\n", "\n## Changes since `v1`\n", "\n## Use cases\n").map { page.indexOf(it) }
        assertEquals(places.sorted(), places)
        assertTrue(places.first() > 0)
    }

    @Test
    fun aRequestTellsTheSame() {
        val input = input(listOf(md, zfl, zdl.copy(content = shop.with("street String", "road String"))), listOf(md, zfl, zdl))
        val result = docs.dossierRequest(input, DossierAction.Check("orders.zdl#events.Created", false))
        val after = input.copy(selection = result.selection)
        assertEquals(docs.dossier(after), result.document)
        assertEquals(docs.dossierOutline(after), result.outline)
        assertEquals(input, Json.decodeFromString(DossierInput.serializer(), Json.encodeToString(DossierInput.serializer(), input)))
        assertEquals(result, Json.decodeFromString(DossierResult.serializer(), Json.encodeToString(DossierResult.serializer(), result)))
    }

    @Test
    fun aHostileLabelIsText() {
        val now = listOf(zdl.copy(content = shop.with("street String", "road String")))
        for (label in listOf("<img src=x>", "a`b", "x\n# y", "[a](javascript:b)", "https://host.test/x", "a #", "<b> ##", "")) {
            val page = docs.dossier(input(now, listOf(zdl), label)).content
            assertLinks(page)
            val heading = page.lines().single { it.startsWith("## Changes") }.removePrefix("## ")
            assertFalse(Regex("<(img|b)\\b").containsMatchIn(page), label)
            assertFalse(Regex("(?<!\\\\)\\]\\(javascript").containsMatchIn(page) || "\n# y" in page, label)
            assertFalse(Regex("(^|[^\\\\#])#+$").containsMatchIn(heading), heading)
            assertContains(page, "](#${slug(heading)})")
        }
    }

    @Test
    fun hostileNamesOfTheBaseAreText() {
        val before = md.copy(content = useCase.with("# Buy", "# <script> [x](y) | `z`"))
        val page = docs.dossier(input(listOf(zdl), listOf(before, zdl))).content
        assertLinks(page)
        assertFalse("<script>" in page || "[x](y)" in page, page)
    }

    // ---- what cannot be read -----------------------------------------------------------------

    @Test
    fun aFileThatCannotBeReadIsNotCompared() {
        val good = listOf(md, zfl, zdl)
        for ((path, cut) in listOf("orders.zdl" to shop.take(400), "buy.zfl" to buy.take(300))) for (nowIsBroken in listOf(false, true)) {
            val bad = good.map { if (it.path == path) it.copy(content = cut) else it }
            val input = if (nowIsBroken) input(bad, good) else input(good, bad)
            val dossier = docs.dossier(input)
            assertLinks(dossier.content)
            assertEquals(listOf("No changes in the other files.", "Not compared, one of the two versions cannot be read: `$path`."), section(dossier.content))
            val problem = dossier.problems.single { it.kind == DossierProblemKind.UNREADABLE && it.source == path && "v1" in it.message }
            assertEquals(DossierSeverity.WARNING, problem.severity)
            assertTrue(nodes(docs.dossierOutline(input)).all { it.change == null })
        }
        // The same broken text in both is the same.
        val same = listOf(zdl.copy(content = shop.take(400)))
        assertEquals(none, section(docs.dossier(input(same, same)).content))
        // A model with problems that is read whole is compared.
        val wrong = docs.dossier(input(listOf(zdl.copy(content = shop.with("event Paid { code String", "event Paid { code Nothing"))), listOf(zdl)))
        assertTrue(wrong.problems.any { it.kind == DossierProblemKind.MODEL })
        assertEquals(listOf("**Events**", "- Changed: `Paid` (fields: `code`)"), section(wrong.content).withoutLinks())
    }

    @Test
    fun aFileWithoutABaseIsNotCompared() {
        val other = listOf("../api/a.zdl", "../api/b.zdl").map { DocsSource(SourceKind.ZDL, it, "event E { a String }") }
        val all = listOf(md, zfl, zdl) + other
        fun told(input: DossierInput): Pair<List<String>, List<String>> {
            val dossier = docs.dossier(input)
            assertLinks(dossier.content)
            val warnings = dossier.problems.filter { "v1" in it.message }
            assertTrue(warnings.all { it.severity == DossierSeverity.WARNING && it.kind == DossierProblemKind.SOURCE })
            return section(dossier.content).withoutLinks() to warnings.map { it.message }
        }
        fun since(before: List<DocsSource>, missing: List<String>, now: List<DocsSource> = all) = DossierInput(now, DossierSelection(DossierPreset.ARCHITECTS), since = DossierSince("v1", before, missing))

        // A whole repository without the tag.
        val paths = other.map { it.path }
        val repository = since(listOf(md, zfl, zdl), paths)
        assertEquals(
            listOf("No changes in the other files.", "Not compared, there is no `v1` for: `../api/` (2 files).") to listOf("there is no v1, so the changes are not known, for: ../api/ (2 files)"),
            told(repository),
        )
        assertTrue(nodes(docs.dossierOutline(repository)).all { it.change == null })
        // Only a part of the folder, beside a change, and what is not a file of the dossier is not told.
        val changed = listOf(md, zfl, zdl.copy(content = shop.with("At most ten", "At most five")), other[1])
        assertEquals(
            listOf("**Rules**", "- Changed: `limit`, in Shop - Orders (text)", "Not compared, there is no `v1` for: `../api/a.zdl`."),
            told(since(changed, listOf("../api/./a.zdl", "../api/none.zdl"))).first,
        )
        // In both, also when it is gone now: nothing is told of it.
        val both = other.map { it.copy(content = "event F { a String }") }
        assertEquals(told(repository), told(since(listOf(md, zfl, zdl) + both, paths)))
        assertEquals(told(repository), told(since(listOf(md, zfl, zdl) + both, paths, now = listOf(md, zfl, zdl))))
        // Without any base there is nothing to say of the others.
        assertEquals(listOf("Not compared, there is no `v1` for: `buy.md`, `buy.zfl`, `orders.zdl`, `../api/` (2 files)."), told(since(emptyList(), all.map { it.path })).first)
        // It goes to JSON, and is not there when it is empty.
        assertEquals(repository, Json.decodeFromString(DossierInput.serializer(), Json.encodeToString(DossierInput.serializer(), repository)))
        assertFalse("missing" in Json.encodeToString(DossierInput.serializer(), input(all, all)))
        // A file that cannot be read is not one of the others either.
        val broken = docs.dossier(input(listOf(zdl), listOf(zdl.copy(content = shop.take(400))))).content
        assertEquals(listOf("Not compared, one of the two versions cannot be read: `orders.zdl`."), section(broken))
    }

    @Test
    fun noCutOfTheBaseBreaksTheDocument() {
        val sources = listOf(md, zfl, zdl)
        for (source in sources) for (length in 0..source.content.length step 41) {
            val dossier = docs.dossier(input(sources, sources.map { if (it.path == source.path) it.copy(content = source.content.take(length)) else it }))
            assertLinks(dossier.content)
            assertContains(dossier.content, "## Changes since `v1`")
        }
    }

    // ---- Arcadia -----------------------------------------------------------------------------

    /** The committed models are the present, and the base is them with a few words of the past. */
    @Test
    fun arcadiaSinceASmallChange() {
        val api = "arcadia-editions-modulith-api"
        val architecture = "arcadia-editions-architecture"
        val now = (listOf(
            SourceKind.USE_CASE to "$architecture/use-cases/place-an-order.md", SourceKind.USE_CASE to "$architecture/use-cases/put-a-product-on-sale.md",
            SourceKind.ZFL to "$architecture/business-flows/place-order-flow.zfl",
        ) + arcadiaModulithFiles.map { SourceKind.ZDL to "$api/$it" }).map { (kind, path) -> DocsSource(kind, path, readTestFile("arcadia-dossier/$path")) }
        val before = now.filter { "put-a-product" !in it.path }.map {
            when {
                "place-an-order" in it.path -> it.copy(content = it.content.with("the edition is sold out", "there is no stock"))
                "orders-checkout" in it.path -> it.copy(
                    content = it.content.with("    currency String required maxlength(3)\n    createdAt Instant", "    amount String\n    createdAt Instant").with("    singleCancellation \"", "    oldRule \"Gone\"\n    singleCancellation \""),
                )
                else -> it
            }
        }
        for (preset in DossierPreset.entries) {
            val dossier = docs.dossier(DossierInput(now, DossierSelection(preset), date = "2026-12-24", since = DossierSince("website-docs/2026-11", before)))
            assertEquals(emptyList(), dossier.problems.filter { it.kind != DossierProblemKind.UNREACHED })
            assertLinks(dossier.content)
            val architects = preset == DossierPreset.ARCHITECTS
            assertEquals(
                listOf(
                    "**Use cases**", "- New: [Put a product on sale](#put-a-product-on-sale)", "- Changed: [Place an order](#place-an-order) (outcomes)",
                    "**Aggregates**", "- Changed: " + (if (architects) "[`Order`](#aggregate-order), in [Orders Checkout](#orders-checkout)" else "`Order`, in Orders Checkout") + (if (architects) " (" else " (left out; ") + "fields: +`currency`, -`amount`)",
                    "**Rules**", "- Removed: `oldRule`, in " + if (architects) "[Orders Checkout](#orders-checkout)" else "Orders Checkout",
                ),
                section(dossier.content),
            )
        }
    }
}
