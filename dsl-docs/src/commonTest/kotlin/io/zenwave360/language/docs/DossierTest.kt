package io.zenwave360.language.docs

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.serialization.json.Json

/** The dossier, spec:flows/dossier. The one of Arcadia is also compared with src/commonTest/resources/snapshots/dossier. */
class DossierTest {
    private val docs = DslDocs()

    // ---- Arcadia -----------------------------------------------------------------------------

    private val architecture = "arcadia-editions-architecture"
    private val api = "arcadia-editions-modulith-api"
    private val placeOrder = "$architecture/use-cases/place-an-order.md"
    private val putOnSale = "$architecture/use-cases/put-a-product-on-sale.md"
    private val flow = "$architecture/business-flows/place-order-flow.zfl"

    private val arcadia = DossierInput(
        listOf(SourceKind.USE_CASE to placeOrder, SourceKind.USE_CASE to putOnSale, SourceKind.ZFL to flow)
            .plus(arcadiaModulithFiles.map { SourceKind.ZDL to "$api/$it" })
            .map { (kind, path) -> DocsSource(kind, path, readTestFile("arcadia-dossier/$path")) },
        date = "2026-12-24",
        versions = listOf(DossierVersion(architecture, "website-docs/2026-12", "28b8c6d"), DossierVersion(api, "website-docs/2026-12", "e9ed953")),
    )

    @Test
    fun theDocumentMatchesTheSnapshot() {
        val dossier = docs.dossier(arcadia)
        assertEquals(emptyList(), dossier.messages)
        assertLinks(dossier.content)
        val snapshot = "snapshots/dossier/arcadia-project.md"
        if (updateSnapshot(snapshot, dossier.content)) return
        val expected = try {
            readTestFile(snapshot)
        } catch (e: Throwable) {
            fail("Missing snapshot $snapshot. Run the JVM tests with DSL_DOCS_UPDATE_SNAPSHOTS=true to create it.")
        }
        assertEquals(expected, dossier.content, "the dossier differs from $snapshot")
    }

    /** Without the commands that no use case reaches, which are in DossierEventModelsTest. */
    private val Dossier.messages: List<String> get() = problems.filter { it.kind != DossierProblemKind.UNREACHED }.map { "${it.source}: ${it.message}" }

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

    private fun shop(vararg links: String, extra: List<DocsSource> = emptyList()) =
        DossierInput(links.mapIndexed { i, l -> DocsSource(SourceKind.USE_CASE, "use-cases/u$i.md", useCase(l, "Use $i")) } + zfl + zdls + extra)

    private fun input(vararg sources: DocsSource) = DossierInput(sources.toList())

    // ---- use cases, dos-r2, dos-r3 -----------------------------------------------------------

    /** spec:flows/dossier#dos-r35 */
    @Test
    fun thePartsAreAlwaysTheSameAndInTheSameOrder() {
        val extra = listOf(DocsSource(SourceKind.ADR, "adr/1.md", "# Use one database\n"), DocsSource(SourceKind.GLOSSARY, "GLOSSARY.md", "| Identifier | Term | Definition |\n|--|--|--|\n| (not modeled) | Cart | c |\n"))
        val dossier = docs.dossier(shop("[f](../flows/buy.zfl)", extra = extra))
        assertEquals(emptyList(), dossier.messages)
        assertLinks(dossier.content)
        fun parts(content: String) = prose(content).filter { it.startsWith("## ") }
        assertEquals(listOf("## Contents", "## Use cases", "## Flows", "## Lifecycles", "## Glossary", "## Architecture decisions"), parts(dossier.content))
        assertContains(dossier.content, "## Architecture decisions\n\n- Use one database: [`adr/1.md`](adr/1.md)")
        assertEquals(listOf("## Contents", "## Flows", "## Lifecycles", "## Glossary"), parts(docs.dossier(shop()).content))
        for (text in listOf("classDiagram", "sequenceDiagram", "flowchart", "| Field |")) assertFalse(text in dossier.content, text)
        assertEquals("# Dossier\n\nThere is nothing to show.\n", docs.dossier(DossierInput(emptyList())).content)
    }

    /** spec:flows/dossier#dos-r36 */
    @Test
    fun aUseCaseLinksToTheDesignItReaches() {
        val content = docs.dossier(shop("[BuyFlow](../flows/buy.zfl#BuyFlow)", "[pay](../models/orders.zdl#OrdersService.payOrder)")).content
        assertContains(
            section(content, "### Use 1"),
            "  - it is bought\n- **Design:** [`payOrder`](models/orders.zdl#L23 \"Command OrdersService.payOrder\") · [`Order`](models/orders.zdl#L6 \"Aggregate Order\") · [`OrderPaid`](models/orders.zdl#L36 \"Event OrderPaid\")\n- **Source:** ",
        )
        // Two elements that read the same say their context.
        val both = section(content, "### Use 0")
        assertContains(both, "- **Model:** [Buy flow](#buy-flow)\n- **Design:** ")
        assertContains(both, "[`Order`](models/orders.zdl#L6 \"Aggregate Order\") (Orders) · [`Order`](models/billing.zdl#L2 \"Aggregate Order\") (Billing) · ")
        // No other link has a title.
        assertEquals(1 + 3 + 6, Regex("\\]\\([^)\\s]* \"").findAll(content).count())
    }

    @Test
    fun shortNamesFindTheirElements() {
        fun reached(name: String) = design(docs.dossier(shop("[x](../models/orders.zdl#$name)")).content, "Use 0")
        assertEquals(listOf("Event OrderCreated"), reached("OrderCreated"))
        assertEquals(listOf("Aggregate Order"), reached("Order"))
        assertEquals(listOf("Aggregate Order"), reached("Order.status"))
        // An entity inside an aggregate is shown with it.
        assertEquals(listOf("Aggregate Order"), reached("Line"))
        assertEquals(listOf("Command OrdersService.payOrder", "Aggregate Order", "Event OrderPaid"), reached("OrdersService.payOrder"))
        assertEquals(listOf("Command DraftService.saveDraft", "Aggregate Draft", "Event DraftSaved"), reached("DraftService"))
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
        val dossier = docs.dossier(input(DocsSource(SourceKind.USE_CASE, "use-cases/half.md", "Some text\n\n- **Actor:** Ann\n")))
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
            input(
                DocsSource(SourceKind.USE_CASE, "architecture/use-cases/buy.md", useCase("[pay](../../orders-api/orders.zdl#OrdersService.payOrder)")),
                DocsSource(SourceKind.ZDL, "orders-api/orders.zdl", orders),
            ),
        )
        assertEquals(emptyList(), dossier.messages)
        assertContains(dossier.content, "- **Design:** [`payOrder`](orders-api/orders.zdl#L23 \"Command OrdersService.payOrder\")")
    }

    // ---- flows, dos-r9 -----------------------------------------------------------------------

    @Test
    fun aFlowHasItsStepsAndItsEnds() {
        val flow = section(docs.dossier(shop()).content, "### Buy flow")
        // An editor opens the sequence diagrams from its link.
        assertContains(flow, "From the cart to the money.\n\n**Design:** [`BuyFlow`](flows/buy.zfl#L6 \"Flow BuyFlow\")\n\nSource: [`flows/buy.zfl:6`](flows/buy.zfl#L6).\n\n#### Happy path\n")
        assertContains(section(flow, "#### Happy path"), "1. **Customer**: `createOrder`. The customer buys.\n2. `charge`. Takes the money.\n\nEnds with `completed`.")
        assertContains(section(flow, "#### Ends"), "| `completed` | `OrderPaid` |")
        assertEquals(listOf("#### Happy path", "#### Ends"), flow.lines().filter { it.startsWith("#") })
    }

    @Test
    fun theInputAndTheResultGoToJson() {
        val input = shop("[f](../flows/buy.zfl)").copy(design = DossierDesign(apis = true))
        assertEquals(input, Json.decodeFromString(DossierInput.serializer(), Json.encodeToString(DossierInput.serializer(), input)))
        val dossier = docs.dossier(input)
        assertEquals(dossier, Json.decodeFromString(Dossier.serializer(), Json.encodeToString(Dossier.serializer(), dossier)))
    }

    // ---- lifecycles and the annex, dos-r37 ---------------------------------------------------

    @Test
    fun anAggregateWithALifecycleHasItsStates() {
        val lifecycles = section(docs.dossier(shop()).content, "## Lifecycles")
        assertEquals(listOf("### `Order`"), lifecycles.lines().filter { it.startsWith("#") })
        assertContains(lifecycles, "An order \\| with a pipe.\n\nIn Orders. Source: [`models/orders.zdl:6`](models/orders.zdl#L6).\n\n```mermaid\n")
        assertContains(lifecycles, "stateDiagram-v2")
    }

    private val pay = "[pay](../models/orders.zdl#OrdersService.payOrder)"
    private val path = "iteration.md"
    private fun iteration(vararg links: String) = shop(*links, extra = listOf(DocsSource(SourceKind.ITERATION, path, "# I\n\n## Use cases\n\n" + links.indices.joinToString("") { "- [u](use-cases/u$it.md)\n" }))).copy(from = path)

    @Test
    fun theAnnexHasWhatIsAskedForOfWhatIsReached() {
        fun annex(design: DossierDesign, input: DossierInput = iteration(pay)) = docs.dossier(input.copy(design = design)).content.also(::assertLinks).let { section(it, "## Design") }
        fun headings(text: String) = text.lines().filter { it.startsWith("#") }
        val aggregates = annex(DossierDesign())
        assertEquals(listOf("### Aggregates", "#### `Order`"), headings(aggregates))
        assertContains(aggregates, "An order \\| with a pipe.\n\nIn Orders. Source: [`models/orders.zdl:6`](models/orders.zdl#L6).\n\n[Lifecycle](#order)\n\n```mermaid\n")
        assertContains(aggregates, "classDiagram")
        assertFalse("stateDiagram" in aggregates || "| Field |" in aggregates)

        val all = annex(DossierDesign(commands = true, events = true, apis = true))
        assertEquals(listOf("### Aggregates", "#### `Order`", "### Commands", "#### `payOrder`", "### Events", "#### `OrderPaid`", "### APIs"), headings(all))
        assertEquals(3, Regex("classDiagram").findAll(all).count())

        // The one of a project has all its models.
        val project = annex(DossierDesign(commands = true, events = true), shop(pay))
        for (heading in listOf("#### `Draft`", "#### `summary`", "#### `DraftSaved`", "#### `charge`")) assertContains(headings(project), heading)
        assertEquals(project.lines().count { it.startsWith("#### ") }, Regex("classDiagram").findAll(project).count())
    }

    /** spec:flows/dossier#dos-q5 */
    @Test
    fun theApisAreATableOfTheAnnotations() {
        val content = docs.dossier(iteration("[s](../models/orders.zdl#OrdersService)").copy(design = DossierDesign(aggregates = false, apis = true))).content
        assertEquals(
            listOf(
                "| Method | URL | Command | Context |", "| --- | --- | --- | --- |",
                "| `POST` | `/orders` | [`createOrder`](models/orders.zdl#L20 \"Command OrdersService.createOrder\") | Orders |",
                "| `GET` | `/orders/summary` | [`summary`](models/orders.zdl#L25 \"Command OrdersService.summary\") | Orders |",
                "| Event | Channel | Topic | Context |", "| --- | --- | --- | --- |",
                "| [`OrderCreated`](models/orders.zdl#L34 \"Event OrderCreated\") | `orders` | `shop.orders` | Orders |",
                "| [`OrderPaid`](models/orders.zdl#L36 \"Event OrderPaid\") | `paid` | `shop.paid` | Orders |",
            ),
            section(content, "### APIs").lines().filter { it.isNotBlank() },
        )
    }

    @Test
    fun onlyTheNamesOfTheDesignLineChangeWithTheAnnex() {
        val input = iteration(pay)
        val plain = docs.dossier(input).content
        val content = docs.dossier(input.copy(design = DossierDesign())).content
        assertContains(content, "- **Design:** [`payOrder`](models/orders.zdl#L23 \"Command OrdersService.payOrder\") · [`Order`](#order-1) · [`OrderPaid`](models/orders.zdl#L36 ")
        fun rest(text: String) = text.substringBefore("\n## Design\n").trimEnd().lines().filter { "**Design:**" !in it && it != "- [Design](#design)" }
        assertEquals(rest(plain), rest(content))
        // Nothing asked for, or nothing to show.
        assertEquals(plain, docs.dossier(input.copy(design = DossierDesign(aggregates = false))).content)
        assertFalse("## Design" in docs.dossier(iteration("[e](../models/orders.zdl#OrderPaid)").copy(design = DossierDesign())).content)
    }

    // ---- glossary and versions, dos-r12, dos-r13 ---------------------------------------------

    @Test
    fun theGlossaryIsOneSortedWithEachContextAndTheWrittenDefinitionsFirst() {
        val glossary = DocsSource(SourceKind.GLOSSARY, "GLOSSARY.md", "# Words\n\n## Orders\n\n| Identifier | Term | Definition |\n| --- | --- | --- |\n| `Order` | Order | What someone buys |\n| (not modeled) | Cart | Before the order |\n| `Draft` | Draft | Not sent yet |\n")
        fun rows(extra: List<DocsSource>) = section(docs.dossier(shop(extra = extra)).content, "## Glossary").lines().filter { it.startsWith("|") }.drop(2)
        assertEquals(listOf("| `Draft` | Orders |  |", "| `Order` | Billing |  |", "| `Order` | Orders | An order \\| with a pipe. |"), rows(emptyList()))
        assertEquals(listOf("| Cart | Orders | Before the order |", "| `Draft` | Orders | Not sent yet |", "| `Order` | Orders | What someone buys |", "| `Order` | Billing |  |"), rows(listOf(glossary)))
        // In an iteration, Draft is of an element that it does not reach.
        val some = iteration(pay).let { it.copy(sources = it.sources + glossary) }
        assertEquals(listOf("| Cart | Orders | Before the order |", "| `Order` | Orders | What someone buys |"), section(docs.dossier(some).content, "## Glossary").lines().filter { it.startsWith("|") }.drop(2))
    }

    @Test
    fun theDocumentSaysWhatItCameFromAndIsADraftWithUncommittedChanges() {
        val clean = shop().copy(versions = listOf(DossierVersion("api", "v1", "abc"), DossierVersion("docs", commit = "def")), date = "2026-12-24")
        assertTrue(docs.dossier(clean).content.startsWith("# Shop\n\n2026-12-24\n\n| Source | Tag | Commit |\n| --- | --- | --- |\n| `api` | `v1` | `abc` |\n| `docs` |  | `def` |\n\n"))
        val draft = clean.copy(versions = clean.versions.map { it.copy(uncommitted = it.repository == "docs") })
        val content = docs.dossier(draft).content
        assertContains(content, "**Draft** · 2026-12-24\n")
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
            input(
                DocsSource(SourceKind.USE_CASE, "u.md", "# U $evil\n- **Actor:** $evil\n- **Goal:** $evil\n- **Outcomes:**\n  - $evil\n- **Model:** [$evil](m.zdl)\n"),
                DocsSource(SourceKind.ZDL, "m.zdl", zdl),
                DocsSource(SourceKind.ADR, "a.md", "# A $evil\n"),
                DocsSource(SourceKind.GLOSSARY, "GLOSSARY.md", "## G $evil\n| Identifier | Term | Definition |\n|---|---|---|\n| X | $evil | $evil |\n"),
            ).copy(title = "T $evil", date = evil, versions = listOf(DossierVersion(evil, evil, evil, true)), design = DossierDesign(commands = true, events = true, apis = true)),
        )
        val lines = prose(dossier.content)
        for (line in lines) {
            // What is left outside code spans: no tag, image or link of the user.
            val text = line.replace(Regex("(`+)(?!`).*?(?<!`)\\1(?!`)"), "")
            if (text == "<details>" || text == "</details>" || Regex("^<summary>[^<>]*</summary>$").matches(text)) continue
            assertFalse(Regex("(?<!\\\\)<(?!br>)[a-z/!]", RegexOption.IGNORE_CASE).containsMatchIn(text), "a tag in: $line")
            assertFalse(Regex("(?<!\\\\)!\\[").containsMatchIn(text), "an image in: $line")
            assertFalse(Regex("(?<!\\\\)\\]\\((?!#|(u\\.md|a\\.md|m\\.zdl(#L\\d+( \"[A-Za-z. ]+\")?)?)\\))").containsMatchIn(text), "a link in: $line")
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
        val cut = docs.dossier(input(DocsSource(SourceKind.ZDL, "a.zdl", "@aggregate entity Order { id"), DocsSource(SourceKind.ZDL, "b.zdl", billing)))
        assertTrue(cut.messages.any { it.startsWith("a.zdl: ") })
        assertContains(cut.content, "| `Order` | Shop - Billing |")
    }

    @Test
    fun lineEndingsDoNotMatter() {
        val input = shop("[f](../flows/buy.zfl#BuyFlow)")
        assertEquals(docs.dossier(input), docs.dossier(input.copy(sources = input.sources.map { it.copy(content = it.content.replace("\n", "\r\n")) })))
    }

    @Test
    fun accentsAndRepeatedHeadingsKeepTheirLinks() {
        val dossier = docs.dossier(
            input(
                DocsSource(SourceKind.USE_CASE, "a.md", useCase("[Order](m.zdl#Order)", "Reservación única")),
                DocsSource(SourceKind.USE_CASE, "b.md", useCase("[Order](m.zdl#Order)", "Reservación única")),
                DocsSource(SourceKind.ZDL, "m.zdl", "config { title \"Gestión\" }\n@aggregate entity Order { a String }"),
            ),
        )
        assertLinks(dossier.content)
        assertContains(dossier.content, "### Reservación única\n")
    }
}
