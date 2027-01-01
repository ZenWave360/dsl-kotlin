package io.zenwave360.language.docs

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.serialization.json.Json

/** The dossier, spec:flows/dossier. The two presets are also compared with src/commonTest/resources/snapshots/dossier. */
class DossierTest {
    private val docs = DslDocs()

    // ---- Arcadia -----------------------------------------------------------------------------

    private val architecture = "arcadia-editions-architecture"
    private val api = "arcadia-editions-modulith-api"
    private val placeOrder = "$architecture/use-cases/place-an-order.md"
    private val putOnSale = "$architecture/use-cases/put-a-product-on-sale.md"
    private val flow = "$architecture/business-flows/place-order-flow.zfl"
    private val products = "$api/catalog-products-domain-model.zdl"

    private fun arcadia(preset: DossierPreset) = DossierInput(
        listOf(SourceKind.USE_CASE to placeOrder, SourceKind.USE_CASE to putOnSale, SourceKind.ZFL to flow)
            .plus(arcadiaModulithFiles.map { SourceKind.ZDL to "$api/$it" })
            .map { (kind, path) -> DocsSource(kind, path, readTestFile("arcadia-dossier/$path")) },
        DossierSelection(preset),
        date = "2026-12-24",
        versions = listOf(DossierVersion(architecture, "website-docs/2026-12", "28b8c6d"), DossierVersion(api, "website-docs/2026-12", "e9ed953")),
    )

    @Test
    fun presetsMatchTheSnapshots() {
        for (preset in DossierPreset.entries) {
            val dossier = docs.dossier(arcadia(preset))
            assertEquals(emptyList(), dossier.messages)
            assertLinks(dossier.content)
            val snapshot = "snapshots/dossier/arcadia-${preset.title.lowercase()}.md"
            if (updateSnapshot(snapshot, dossier.content)) continue
            val expected = try {
                readTestFile(snapshot)
            } catch (e: Throwable) {
                fail("Missing snapshot $snapshot. Run the JVM tests with DSL_DOCS_UPDATE_SNAPSHOTS=true to create it.")
            }
            assertEquals(expected, dossier.content, "the dossier differs from $snapshot")
        }
    }

    /** Without the commands that no use case reaches, which are in DossierEventModelsTest. */
    private val Dossier.messages: List<String> get() = problems.filter { it.kind != DossierProblemKind.UNREACHED }.map { "${it.item ?: it.source}: ${it.message}" }

    // ---- a small shop ------------------------------------------------------------------------

    private val orders = """
        config { title "Shop - Orders" }
        apis { zdl client Billing "./billing.zdl" }
        /** An order | with a pipe. */
        @aggregate
        @lifecycle(field: status, initial: NEW)
        entity Order {
            code String required
            status OrderStatus required
            line Line
        }
        entity Line { product Product }
        entity Product { name String line Line }
        enum OrderStatus { NEW(1) PAID(2) }
        rules (Order) { @invariant paidOnce "An order is paid once" }
        rules { limit "At most ten orders a day" }
        @rest("/orders")
        service OrdersService for (Order) {
            /** Creates it. */
            @post
            createOrder(OrderInput) Order withEvents OrderCreated
            @transition(from: NEW, to: PAID)
            @calls(zdl: Billing, command: BillingService.charge)
            payOrder(id) Order withEvents OrderPaid
            @get("/summary")
            summary() Summary
        }
        @aggregate entity Draft { text String }
        service DraftService for (Draft) { saveDraft(Draft) Draft withEvents DraftSaved }
        input OrderInput { code String node Node }
        input Node { child Node name String }
        output Summary { total Integer }
        /** It was created. */
        @asyncapi({channel: "orders", topic: "shop.orders", key: orderId})
        event OrderCreated { orderId String }
        @asyncapi({channel: "paid", topic: "shop.paid"})
        event OrderPaid { orderId String status OrderStatus }
        event DraftSaved { text String }
    """.trimIndent()

    private val billing = """
        config { title "Shop - Billing" }
        @aggregate entity Order { total Integer }
        service BillingService for (Order) { charge(id) Order withEvents OrderPaid }
        event OrderPaid { total Integer }
    """.trimIndent()

    private val shopFlow = """
        systems {
            @zdl("../models/orders.zdl") Orders { service OrdersService for (Order) { commands: createOrder, payOrder } }
            @zdl("../models/billing.zdl") Billing { service BillingService for (Order) { commands: charge } }
        }
        /** From the cart to the money. */
        flow BuyFlow {
            /** The customer buys. */
            @actor(Customer)
            start Buy { code String }
            when Buy do createOrder { service Orders.OrdersService emits OrderCreated }
            /** Takes the money. */
            when OrderCreated do charge { service Billing.BillingService emits OrderPaid }
            end { completed: OrderPaid }
        }
    """.trimIndent()

    private fun useCase(links: String, title: String = "Buy") =
        "# $title\n\n- **Actor:** Customer\n- **Goal:** get it\n- **Outcomes:**\n  - it is bought\n- **Model:** $links\n"

    private val ordersPath = "models/orders.zdl"
    private val billingPath = "models/billing.zdl"
    private val zdls = listOf(DocsSource(SourceKind.ZDL, ordersPath, orders), DocsSource(SourceKind.ZDL, billingPath, billing))
    private val zfl = DocsSource(SourceKind.ZFL, "flows/buy.zfl", shopFlow)

    private fun shop(vararg links: String, preset: DossierPreset = DossierPreset.ARCHITECTS, extra: List<DocsSource> = emptyList()) =
        DossierInput(links.mapIndexed { i, l -> DocsSource(SourceKind.USE_CASE, "use-cases/u$i.md", useCase(l, "Use $i")) } + zfl + zdls + extra, DossierSelection(preset))

    private fun architects(vararg sources: DocsSource) = DossierInput(sources.toList(), DossierSelection(DossierPreset.ARCHITECTS))

    private fun nodes(input: DossierInput): List<DossierNode> {
        fun all(node: DossierNode): List<DossierNode> = listOf(node) + node.children.flatMap(::all)
        return docs.dossierOutline(input).parts.flatMap(::all)
    }

    private fun checked(input: DossierInput, vararg kinds: DossierNodeKind) = nodes(input).filter { it.kind in kinds && it.checked && !it.id.startsWith("lifecycle:") }.map { it.title }

    private val elements = arrayOf(DossierNodeKind.COMMAND, DossierNodeKind.AGGREGATE, DossierNodeKind.EVENT, DossierNodeKind.RULE)

    // ---- the links of the document -----------------------------------------------------------

    private fun prose(page: String): List<String> {
        var fenced = false
        return page.lines().filter { line -> if (line.startsWith("```")) { fenced = !fenced; false } else !fenced }
    }

    /** Every link to a heading lands on one, by the rule of `anchorSlugs` in the VS Code client; written again here on purpose. */
    private fun assertLinks(page: String) {
        val used = mutableSetOf<String>()
        val counts = mutableMapOf<String, Int>()
        for (line in prose(page)) {
            val text = Regex("^#{1,6} (.+)$").find(line)?.groupValues?.get(1) ?: continue
            val base = text.lowercase().replace(Regex("[^a-z0-9 _-]"), "").replace(" ", "-")
            var slug = base
            while (slug in used) { counts[base] = (counts[base] ?: 0) + 1; slug = "$base-${counts[base]}" }
            used += slug
        }
        for (link in Regex("\\]\\(#([^)]*)\\)").findAll(prose(page).joinToString("\n"))) assertContains(used, link.groupValues[1], "no heading for the link")
    }

    /** The part of [page] under the heading [title], up to the next heading of its level or above. */
    private fun section(page: String, title: String): String {
        val lines = page.lines()
        val start = lines.indexOf(title)
        assertTrue(start >= 0, "no heading $title in:\n$page")
        val level = title.takeWhile { it == '#' }.length
        val rest = lines.drop(start + 1)
        val end = rest.indexOfFirst { l -> l.startsWith("#") && l.takeWhile { it == '#' }.length <= level }
        return (if (end < 0) rest else rest.take(end)).joinToString("\n")
    }

    // ---- use cases, dos-r2, dos-r3 -----------------------------------------------------------

    @Test
    fun aUseCaseLinksToWhatImplementsItAndBack() {
        val dossier = docs.dossier(shop("[BuyFlow](../flows/buy.zfl#BuyFlow)", "[pay](../models/orders.zdl#OrdersService.payOrder)"))
        assertEquals(emptyList(), dossier.messages)
        assertLinks(dossier.content)
        assertContains(section(dossier.content, "### Use 0"), "- **Model:** [Buy flow](#buy-flow). Contexts: [Orders](#orders), [Billing](#billing)")
        assertContains(section(dossier.content, "### Use 1"), "- **Model:** [`payOrder`](#payorder), in [Orders](#orders)")
        assertContains(section(dossier.content, "### Orders"), "Used by [Use 0](#use-0), [Use 1](#use-1).")
        assertContains(section(dossier.content, "### Billing"), "Used by [Use 0](#use-0).")
    }

    @Test
    fun shortNamesFindTheirElements() {
        fun reached(name: String) = checked(shop("[x](../models/orders.zdl#$name)"), *elements)
        assertEquals(listOf("OrderCreated"), reached("OrderCreated"))
        assertEquals(listOf("Order", "Order.paidOnce"), reached("Order"))
        assertEquals(listOf("Order", "Order.paidOnce"), reached("Order.status"))
        // An entity inside an aggregate is shown with it.
        assertEquals(listOf("Order", "Order.paidOnce"), reached("Line"))
        assertEquals(listOf("Order", "OrdersService.payOrder", "OrderPaid", "Order.paidOnce", "limit"), reached("OrdersService.payOrder"))
        assertEquals(listOf("Draft", "DraftService.saveDraft", "DraftSaved", "limit"), reached("DraftService"))
    }

    @Test
    fun aLinkThatFindsNothingOrSeveralIsAWarning() {
        val twice = DocsSource(SourceKind.ZDL, "models/twice.zdl", "@aggregate entity Same { a String }\nservice Same for (Same) { run() }")
        val input = shop(
            "[a](../models/orders.zdl#OrdersService.nope), [b](../models/none.zdl#X), [c](../flows/buy.zfl#OtherFlow), [d](../models/orders.zdl#Order.nope)",
            "[e](../models/twice.zdl#Same)",
            extra = listOf(twice),
        )
        val dossier = docs.dossier(input)
        assertEquals(
            listOf(
                "use-cases/u0.md: the link models/orders.zdl#OrdersService.nope finds nothing",
                "use-cases/u0.md: the file of the link models/none.zdl#X is not among the files",
                "use-cases/u0.md: the link flows/buy.zfl#OtherFlow finds nothing",
                "use-cases/u0.md: the link models/orders.zdl#Order.nope finds nothing",
                "use-cases/u1.md: the link models/twice.zdl#Same finds 2 elements, all of them are taken",
            ),
            dossier.messages,
        )
        assertFalse("finds" in dossier.content, "a warning is not written in the document")
        assertLinks(dossier.content)
    }

    @Test
    fun aUseCaseWithoutItsFormIsAWarningAndIsShown() {
        val dossier = docs.dossier(architects(DocsSource(SourceKind.USE_CASE, "use-cases/half.md", "Some text\n\n- **Actor:** Ann\n")))
        assertEquals(
            listOf("title", "goal", "outcomes", "link to a model").map { "use-cases/half.md: it has no $it" } +
                "use-cases/half.md: it has text outside title, actor, goal, outcomes and model, which is not shown",
            dossier.messages,
        )
        assertContains(dossier.content, "### half\n\n- **Actor:** Ann\n")
        assertFalse("Some text" in dossier.content)
    }

    @Test
    fun aLinkCanGoToAnotherRepository() {
        val dossier = docs.dossier(
            architects(
                DocsSource(SourceKind.USE_CASE, "architecture/use-cases/buy.md", useCase("[pay](../../orders-api/orders.zdl#OrdersService.payOrder)")),
                DocsSource(SourceKind.ZDL, "orders-api/orders.zdl", orders),
            ),
        )
        assertEquals(emptyList(), dossier.messages)
        assertContains(dossier.content, "[`payOrder`](#payorder)")
    }

    @Test
    fun withoutUseCasesTheDossierStartsAtTheFlows() {
        val input = shop()
        val content = docs.dossier(input).content
        assertFalse("## Use cases" in content)
        assertContains(content, "## Buy flow")
        assertEquals(listOf("OrdersService.createOrder", "BillingService.charge"), checked(input, DossierNodeKind.COMMAND))
    }

    // ---- presets and order, dos-r6 to dos-r9 -------------------------------------------------

    @Test
    fun eachPresetHasItsOrderAndItsFirstChecks() {
        fun parts(input: DossierInput) = docs.dossierOutline(input).parts.map { it.id to it.checked }
        fun blocks(input: DossierInput) = nodes(input).filter { it.kind == DossierNodeKind.BLOCK && it.checked && it.id.startsWith("flows/") }.map { it.id.substringAfterLast('#') }
        val adr = DocsSource(SourceKind.ADR, "adr/1.md", "# Use one database\n")
        val stakeholders = shop("[f](../flows/buy.zfl)", preset = DossierPreset.STAKEHOLDERS, extra = listOf(adr))
        val architects = shop("[f](../flows/buy.zfl)", extra = listOf(adr))
        assertEquals(listOf("useCases" to true, "glossary" to true, "flows" to true, "lifecycles" to true, "blueprints" to true, "adrs" to false), parts(stakeholders))
        assertEquals(listOf("useCases" to true, "flows" to true, "blueprints" to true, "adrs" to true, "glossary" to true), parts(architects))
        assertEquals(listOf("steps", "ends", "rules"), blocks(stakeholders))
        assertEquals(listOf("happyPath", "alternativePaths", "ends", "systems", "rules"), blocks(architects))
        assertEquals(emptyList(), checked(stakeholders, DossierNodeKind.BLUEPRINT))
        assertEquals(listOf("Shop - Orders", "Shop - Billing"), checked(architects, DossierNodeKind.BLUEPRINT))
        // It hides nothing: the same elements in both. For architects the lifecycles are in their aggregates.
        assertEquals(nodes(architects).map { it.id }.toSet(), nodes(stakeholders).map { it.id }.filterNot { it.startsWith("lifecycle") }.toSet())
        assertContains(docs.dossier(architects).content, "## Architecture decisions\n\n- Use one database: [`adr/1.md`](adr/1.md)")
        assertFalse("Architecture decisions" in docs.dossier(stakeholders).content)
    }

    @Test
    fun theOrderIsTheOneOfTheStory() {
        val outline = nodes(arcadia(DossierPreset.ARCHITECTS))
        assertEquals(
            listOf("Orders Checkout", "Catalog Inventory", "Payments Processing", "Fulfillment Shipping", "Notifications Consumer", "Product Catalog"),
            outline.filter { it.kind == DossierNodeKind.BLUEPRINT }.map { it.title.substringAfter(" - ") },
        )
        val orders = "$api/orders-checkout-domain-model.zdl"
        val commands = outline.filter { it.kind == DossierNodeKind.COMMAND && it.id.startsWith(orders) }.map { it.title.substringAfter('.') }
        assertEquals(listOf("startOrderCheckout", "confirmOrder", "cancelOrder"), commands.take(3))
    }

    @Test
    fun theHappyPathIsShownAsSteps() {
        val content = docs.dossier(shop(preset = DossierPreset.STAKEHOLDERS)).content
        assertContains(
            section(content, "### Happy path"),
            "1. **Customer**: `createOrder`. The customer buys.\n2. `charge`. Takes the money.\n\nEnds with `completed`.",
        )
    }

    @Test
    fun everyAlternativeOfTheFlowIsToldOnce() {
        val rows = section(docs.dossier(arcadia(DossierPreset.ARCHITECTS)).content, "### Alternative paths").lines().filter { it.startsWith("| [") }
        assertEquals(rows.distinct(), rows)
        assertEquals(14, rows.size)
        assertContains(rows, "| [`authorizePayment`](#authorizepayment) | `PaymentFailed` → `retryPayment` → `PaymentRetried` → `reauthorizePayment` → `PaymentAuthorized` | back to `confirmOrder` |")
        assertTrue(rows.any { it.startsWith("| [`expireReservation`](#expirereservation), 10 minutes after `OrderCreated` | `StockReleased` → ") })
    }

    // ---- choosing, dos-r7 --------------------------------------------------------------------

    @Test
    fun aUseCaseBringsAndTakesOnlyWhatItReaches() {
        val both = shop("[p](../models/orders.zdl#OrdersService.payOrder)", "[d](../models/orders.zdl#DraftService)")
        val one = both.copy(selection = docs.dossierCheck(both, "use-cases/u1.md", false))
        assertEquals(listOf("Order", "OrdersService.payOrder", "OrderPaid", "Order.paidOnce", "limit"), checked(one, *elements))
        assertEquals(checked(both, *elements), checked(one.copy(selection = docs.dossierCheck(one, "use-cases/u1.md", true)), *elements))
    }

    @Test
    fun whatWasCheckedByHandSurvivesAUseCase() {
        val input = shop("[p](../models/orders.zdl#OrdersService.payOrder)", "[d](../models/orders.zdl#DraftService)")
        val byHand = input.copy(selection = docs.dossierCheck(input, "$ordersPath#events.OrderCreated", true))
        val after = byHand.copy(selection = docs.dossierCheck(byHand, "use-cases/u1.md", false))
        assertContains(checked(after, DossierNodeKind.EVENT), "OrderCreated")
    }

    @Test
    fun checkingAnElementChecksWhatIsAboveIt() {
        val input = shop("[p](../models/orders.zdl#OrdersService.payOrder)")
        val after = input.copy(selection = docs.dossierCheck(input, "$billingPath#commands.BillingService.charge", true))
        assertContains(checked(after, DossierNodeKind.BLUEPRINT), "Shop - Billing")
        assertContains(docs.dossier(after).content, "##### `charge`")
    }

    @Test
    fun aFullBlueprintHasEverythingAndTheOthersSayWhatWasLeftOut() {
        val input = shop("[p](../models/orders.zdl#OrdersService.payOrder)")
        assertContains(section(docs.dossier(input).content, "### Orders"), "Left out: `createOrder`, `summary`, `saveDraft`, `Draft`, `OrderCreated`, `DraftSaved`.")

        val full = input.copy(selection = docs.dossierFull(input, ordersPath, true))
        val content = docs.dossier(full).content
        assertFalse("Left out" in content)
        assertLinks(content)
        for (heading in listOf("#### Aggregate `Draft`", "##### `summary`", "##### `DraftSaved`")) assertContains(content, heading)

        // Its elements can be unchecked, and its new ones are included.
        val less = full.copy(selection = docs.dossierCheck(full, "$ordersPath#rules.limit", false))
        assertContains(docs.dossier(less).content, "Left out: 1 rule.")
        val more = less.copy(sources = less.sources.map { if (it.path == ordersPath) it.copy(content = it.content + "\nevent Later { a String }") else it })
        assertContains(docs.dossier(more).content, "##### `Later`")
    }

    // ---- the saved selection, dos-r17, dos-r18 -----------------------------------------------

    @Test
    fun aSelectionGoesToJsonAndBack() {
        val input = arcadia(DossierPreset.ARCHITECTS)
        val saved = DossierSelection(DossierPreset.ARCHITECTS, listOf("../other/x.zdl"), docs.dossierOutline(input).items())
        assertEquals(saved, DossierSelection.fromJson(saved.toJson()))
        assertEquals(docs.dossier(input), docs.dossier(input.copy(selection = saved.copy(files = emptyList()))))
        assertContains(DossierSelection().toJson(), "\"preset\": \"stakeholders\"")
        assertFailsWith<IllegalArgumentException> { DossierSelection.fromJson("not json") }
        assertFailsWith<IllegalArgumentException> { DossierSelection.fromJson("""{"version": 99}""") }
    }

    @Test
    fun theInputAndTheResultsGoToJson() {
        val input = shop("[f](../flows/buy.zfl)")
        assertEquals(input, Json.decodeFromString(DossierInput.serializer(), Json.encodeToString(DossierInput.serializer(), input)))
        val outline = docs.dossierOutline(input)
        assertEquals(outline, Json.decodeFromString(DossierOutline.serializer(), Json.encodeToString(DossierOutline.serializer(), outline)))
        val dossier = docs.dossier(input)
        assertEquals(dossier, Json.decodeFromString(Dossier.serializer(), Json.encodeToString(Dossier.serializer(), dossier)))
    }

    @Test
    fun theSavedOrderIsTheOneOfTheDocument() {
        val input = shop("[f](../flows/buy.zfl)")
        val items = docs.dossierOutline(input).items().reversed().map { if (it.id == "blueprints") it.copy(items = it.items.reversed()) else it }
        val content = docs.dossier(input.copy(selection = input.selection.copy(items = items))).content
        val headings = listOf("## Glossary", "## Blueprints", "### Billing", "### Orders", "## Buy flow", "## Use cases").map { content.indexOf("\n$it\n") }
        assertEquals(headings.sorted(), headings)
        assertTrue(headings.first() > 0)
        assertLinks(content)
    }

    @Test
    fun newElementsAreUncheckedAndVanishedOnesAreWarnings() {
        val input = shop("[f](../flows/buy.zfl)")
        val saved = input.selection.copy(items = docs.dossierOutline(input).items())
        val changed = orders.replace("event DraftSaved { text String }", "event Later { a String }").replace("withEvents DraftSaved", "")
            .replace("OrderCreated", "OrderPlaced")
        val now = input.copy(selection = saved, sources = input.sources.map { if (it.path == ordersPath) it.copy(content = changed) else it })
        val new = nodes(now).filter { it.new }
        assertEquals(listOf("OrderPlaced", "Later"), new.map { it.title })
        assertTrue(new.none { it.checked })
        val dossier = docs.dossier(now)
        // DraftSaved was not in the dossier, so nobody misses it.
        assertEquals(listOf("$ordersPath#events.OrderCreated: it was in the dossier and no longer exists"), dossier.messages.filter { "no longer" in it })
        assertFalse("no longer" in dossier.content)
        assertTrue(nodes(now.copy(selection = saved.copy(items = docs.dossierOutline(now).items()))).none { it.new })
    }

    // ---- blueprints, dos-r20 to dos-r22 ------------------------------------------------------

    @Test
    fun anEventShowsItsChannelTopicAndKeyWhenTheZdlHasThem() {
        val input = shop().let { it.copy(selection = docs.dossierFull(it, ordersPath, true)) }
        val content = docs.dossier(input).content
        val created = section(content, "##### `OrderCreated`")
        assertContains(created, "It was created.\n\n- Emitted by: [`createOrder`](#createorder)\n- Channel: `orders`\n- Topic: `shop.orders`\n- Key: `orderId`\n- Source: [`models/orders.zdl:34`](models/orders.zdl#L34)\n\n```mermaid\n")
        assertContains(created, "<details>\n<summary>Fields of OrderCreated (1)</summary>\n\n")
        val paid = section(content, "##### `OrderPaid`")
        assertContains(paid, "- Topic: `shop.paid`\n- Source: ")
        assertFalse("Key" in paid)
        assertContains(paid, "`OrderStatus`\n\n| Value |")
        val saved = section(content, "##### `DraftSaved`")
        for (label in listOf("Channel", "Topic", "Key")) assertFalse("- $label:" in saved)
    }

    @Test
    fun aCommandShowsWhatTriggersItAndItsFoldedInputAndOutput() {
        val input = shop().let { it.copy(selection = docs.dossierFull(it, ordersPath, true)) }
        val content = docs.dossier(input).content
        val create = section(content, "##### `createOrder`")
        assertContains(create, "Creates it.\n\n- Triggered by: `POST /orders`\n- Emits: [`OrderCreated`](#ordercreated)\n- Output: [`Order`](#aggregate-order)\n- Source: [`models/orders.zdl:20`](models/orders.zdl#L20)\n\n")
        // A type that contains itself is opened once.
        assertContains(create, "<summary>Input OrderInput (2)</summary>")
        assertEquals(1, create.lines().count { it == "`Node`" })
        val pay = section(content, "##### `payOrder`")
        assertContains(pay, "- Calls: [`BillingService.charge`](#charge), in [Billing](#billing)\n")
        assertContains(pay, "- Input: `id`\n")
        assertContains(section(content, "##### `summary`"), "<summary>Output Summary (1)</summary>")
    }

    @Test
    fun anAggregateShowsItsLifecycleAndItsFoldedFields() {
        val order = section(docs.dossier(shop()).content, "#### Aggregate `Order`")
        assertContains(order, "An order \\| with a pipe.\n\nSource: [`models/orders.zdl:6`](models/orders.zdl#L6).\n\n```mermaid\n")
        assertContains(order, "stateDiagram-v2")
        assertContains(order, "<details>\n<summary>Fields of Order (3)</summary>\n\n| Field | Type | Required | Description |\n")
        assertTrue(order.indexOf("stateDiagram") < order.indexOf("<details>"))
        assertEquals(1, order.lines().count { it == "`Line`" })
    }

    @Test
    fun elementsWithTheSameNameInTwoContextsDoNotCollide() {
        val input = shop().let { it.copy(selection = docs.dossierFull(it, ordersPath, true)) }
        val content = docs.dossier(input).content
        assertLinks(content)
        assertContains(section(content, "### Billing"), "- Emits: [`OrderPaid`](#orderpaid-1)")
        assertContains(section(content, "### Billing"), "- Output: [`Order`](#aggregate-order-1)")
        assertContains(section(content, "### Orders"), "- Emits: [`OrderPaid`](#orderpaid)")
    }

    // ---- the diagrams, dos-r29 -----------------------------------------------------------------

    @Test
    fun eachPresetHasItsDiagrams() {
        fun lifecycles(content: String) = content.lines().count { it == "stateDiagram-v2" }
        val architects = docs.dossier(shop()).content
        assertFalse("## Lifecycles" in architects)
        assertContains(section(architects, "#### Aggregate `Order`"), "classDiagram")
        val create = section(architects, "##### `createOrder`")
        assertContains(create, "\n\n<details>\n<summary>Diagram of createOrder</summary>\n\n```mermaid\n")
        assertTrue(create.indexOf("Diagram of createOrder") < create.indexOf("Input OrderInput"))

        val stakeholders = docs.dossier(shop(preset = DossierPreset.STAKEHOLDERS)).content
        assertFalse("classDiagram" in stakeholders)
        val order = section(stakeholders, "### `Order`")
        assertContains(order, "An order \\| with a pipe.\n\n")
        assertContains(order, "Source: [`models/orders.zdl:6`](models/orders.zdl#L6).\n\n```mermaid\n")
        assertEquals(1, lifecycles(stakeholders))
        assertTrue(stakeholders.indexOf("## Glossary") < stakeholders.indexOf("## Lifecycles"))
    }

    @Test
    fun aDiagramIsChosenApartFromItsElement() {
        val input = shop()
        val order = "$ordersPath#aggregates.Order"
        fun DossierSelection.check(id: String, value: Boolean) = docs.dossierCheck(input.copy(selection = this), id, value)
        fun content(selection: DossierSelection) = section(docs.dossier(input.copy(selection = selection)).content, "#### Aggregate `Order`")
        val none = input.selection.check("$order#states", false).check("$order#classes", false)
        assertFalse("```mermaid" in content(none))
        // The element comes back as it was, without its diagrams.
        assertFalse("```mermaid" in content(none.check(order, false).check(order, true)))
        assertContains(content(none.check("$order#states", true)), "stateDiagram-v2")
    }

    /** A dossier saved before there were diagrams to choose has the ones of its preset. */
    @Test
    fun aDossierWithoutDiagramsInItsFileHasTheOnesOfThePreset() {
        val input = shop()
        fun without(items: List<DossierItem>): List<DossierItem> = items.map { item -> item.copy(items = without(item.items.filter { !it.id.endsWith("#states") && !it.id.endsWith("#classes") })) }
        val saved = docs.dossierCheck(input, "adrs", true).let { it.copy(items = without(it.items!!)) }
        assertEquals(docs.dossier(input).content, docs.dossier(input.copy(selection = saved)).content)
    }

    // ---- glossary and versions, dos-r12, dos-r13 ---------------------------------------------

    @Test
    fun theGlossaryIsOneSortedWithEachContextAndTheWrittenDefinitionsFirst() {
        val glossary = DocsSource(SourceKind.GLOSSARY, "GLOSSARY.md", "# Words\n\n## Orders\n\n| Identifier | Term | Definition |\n| --- | --- | --- |\n| `Order` | Order | What someone buys |\n| (not modeled) | Cart | Before the order |\n| `Draft` | Draft | Not sent yet |\n")
        fun rows(extra: List<DocsSource>) = section(docs.dossier(shop(extra = extra)).content, "## Glossary").lines().filter { it.startsWith("|") }.drop(2)
        assertEquals(listOf("| [`Order`](#aggregate-order-1) | Billing |  |", "| [`Order`](#aggregate-order) | Orders | An order \\| with a pipe. |"), rows(emptyList()))
        // Draft is of an element that is not in the dossier.
        assertEquals(listOf("| Cart | Orders | Before the order |", "| `Order` | Orders | What someone buys |", "| [`Order`](#aggregate-order-1) | Billing |  |"), rows(listOf(glossary)))
    }

    @Test
    fun theDocumentSaysWhatItCameFromAndIsADraftWithUncommittedChanges() {
        val clean = shop().copy(versions = listOf(DossierVersion("api", "v1", "abc"), DossierVersion("docs", commit = "def")), date = "2026-12-24")
        assertTrue(docs.dossier(clean).content.startsWith("# Shop\n\nArchitects · 2026-12-24\n\n| Source | Tag | Commit |\n| --- | --- | --- |\n| `api` | `v1` | `abc` |\n| `docs` |  | `def` |\n\n"))
        val draft = clean.copy(versions = clean.versions.map { it.copy(uncommitted = it.repository == "docs") })
        val content = docs.dossier(draft).content
        assertContains(content, "**Draft** · Architects · 2026-12-24\n")
        assertContains(content, "| `docs` |  | `def` | uncommitted changes |\n")
        assertContains(content, "| `api` | `v1` | `abc` |  |\n")
    }

    // ---- hostile and broken input ------------------------------------------------------------

    @Test
    fun whatTheUserWroteCannotBringMarkup() {
        val evil = "<img src=x> ![i](https://evil.test/a.png) [l](javascript:x) | `a` </details> <summary>"
        val zdl = """
            config { title "Shop $evil" }
            /**
             * # Heading $evil
             */
            @aggregate entity Order {
                /** $evil */
                code String
            }
            rules (Order) { one "$evil" }
            /** $evil */
            service S for (Order) {
                /** $evil */
                run(In) withEvents Done
            }
            /** $evil */
            input In { /** $evil */ a String }
            /** $evil */
            @asyncapi({channel: "$evil", topic: "$evil", key: "$evil"})
            event Done { /** $evil */ a String }
        """.trimIndent()
        val dossier = docs.dossier(
            architects(
                DocsSource(SourceKind.USE_CASE, "u.md", "# U $evil\n- **Actor:** $evil\n- **Goal:** $evil\n- **Outcomes:**\n  - $evil\n- **Model:** [$evil](m.zdl)\n"),
                DocsSource(SourceKind.ZDL, "m.zdl", zdl),
                DocsSource(SourceKind.ADR, "a.md", "# A $evil\n"),
                DocsSource(SourceKind.GLOSSARY, "GLOSSARY.md", "## G $evil\n| Identifier | Term | Definition |\n|---|---|---|\n| X | $evil | $evil |\n"),
            ).copy(title = "T $evil", date = evil, versions = listOf(DossierVersion(evil, evil, evil, true))),
        )
        val lines = prose(dossier.content)
        for (line in lines) {
            // What is left outside code spans: no tag, image or link of the user.
            val text = line.replace(Regex("(`+)(?!`).*?(?<!`)\\1(?!`)"), "")
            if (text == "<details>" || text == "</details>" || Regex("^<summary>[^<>]*</summary>$").matches(text)) continue
            assertFalse(Regex("(?<!\\\\)<(?!br>)[a-z/!]", RegexOption.IGNORE_CASE).containsMatchIn(text), "a tag in: $line")
            assertFalse(Regex("(?<!\\\\)!\\[").containsMatchIn(text), "an image in: $line")
            assertFalse(Regex("(?<!\\\\)\\]\\((?!#|(u\\.md|a\\.md|m\\.zdl(#L\\d+)?)\\))").containsMatchIn(text), "a link in: $line")
        }
        assertEquals(lines.count { it == "<details>" }, lines.count { it == "</details>" })
        assertTrue(lines.none { it.startsWith("# Heading") })
        // A pipe of the user does not add a cell.
        for (row in lines.filter { it.startsWith("|") }.map { it.replace("\\|", "") }) assertTrue(row.count { it == '|' } in 3..5, row)
        assertLinks(dossier.content)
    }

    @Test
    fun brokenSourcesAreWarningsAndTheRestIsWritten() {
        for (source in shop("[f](../flows/buy.zfl)").sources) {
            for (length in 0..source.content.length step cutStep) {
                val input = shop("[f](../flows/buy.zfl)")
                val dossier = docs.dossier(input.copy(sources = input.sources.map { if (it.path == source.path) it.copy(content = source.content.take(length)) else it }))
                assertTrue(dossier.content.startsWith("# "), "${source.path} cut at $length")
                assertLinks(dossier.content)
            }
        }
        val cut = docs.dossier(architects(DocsSource(SourceKind.ZDL, "a.zdl", "@aggregate entity Order { id"), DocsSource(SourceKind.ZDL, "b.zdl", billing)))
        assertTrue(cut.messages.any { it.startsWith("a.zdl: ") })
        assertContains(cut.content, "##### `charge`")
        assertEquals("# Dossier\n\nStakeholders\n\nNothing is selected.\n", docs.dossier(DossierInput(emptyList())).content)
    }

    @Test
    fun lineEndingsDoNotMatter() {
        val input = shop("[f](../flows/buy.zfl#BuyFlow)")
        assertEquals(docs.dossier(input), docs.dossier(input.copy(sources = input.sources.map { it.copy(content = it.content.replace("\n", "\r\n")) })))
    }

    @Test
    fun accentsAndRepeatedHeadingsKeepTheirLinks() {
        val dossier = docs.dossier(
            architects(
                DocsSource(SourceKind.USE_CASE, "a.md", useCase("[Order](m.zdl#Order)", "Reservación única")),
                DocsSource(SourceKind.USE_CASE, "b.md", useCase("[Order](m.zdl#Order)", "Reservación única")),
                DocsSource(SourceKind.ZDL, "m.zdl", "config { title \"Gestión\" }\n@aggregate entity Order { a String }"),
            ),
        )
        assertLinks(dossier.content)
        assertContains(dossier.content, "Used by [Reservación única](#reservacin-nica), [Reservación única](#reservacin-nica-1).")
        assertContains(dossier.content, "[Gestión](#gestin-1)")
    }
}
