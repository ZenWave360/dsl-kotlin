package io.zenwave360.language.docs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/** [DslDocs.dossier]: one document with the chosen blocks of several sources. */
class DossierTest {

    private val orders = DocsSource(SourceKind.ZDL, "orders/domain-model.zdl", readTestFile("arcadia-editions/orders-checkout-api/domain-model.zdl"))
    private val shipping = DocsSource(SourceKind.ZDL, "shipping/domain-model.zdl", readTestFile("arcadia-editions-modulith/fulfillment-shipping-domain-model.zdl"))
    private val flow = DocsSource(SourceKind.ZFL, "flows/place-order-flow.zfl", readTestFile("arcadia-editions/business-flows/place-order-flow.zfl"))

    private val zdlBlocks = listOf("apis", "services", "aggregates", "rules", "domainEvents", "commands", "glossary")
    private val zflBlocks = listOf("happyPath", "flowchart", "outcomes", "systems", "rules", "alternativePaths")

    private fun zdl(path: String, text: String) = DocsSource(SourceKind.ZDL, path, text.trimIndent())

    private fun dossier(vararg entries: DossierEntry, title: String? = null) = DslDocs().dossier(entries.toList(), title)

    private class Heading(val level: Int, val text: String, val anchor: String)

    /** The headings outside fenced blocks with the anchor a viewer gives them: the rule of `Anchors`, written again here. */
    private fun headings(page: String): List<Heading> {
        var fenced = false
        val used = mutableSetOf<String>()
        val result = mutableListOf<Heading>()
        for (line in page.lines()) {
            if (line.startsWith("```")) fenced = !fenced
            val match = if (fenced) null else Regex("^(#{1,6}) (.+)$").find(line)
            if (match == null) continue
            val text = match.groupValues[2]
            val base = text.lowercase().replace(Regex("[^a-z0-9 _-]"), "").replace(" ", "-")
            var anchor = base
            var n = 0
            while (!used.add(anchor)) anchor = "$base-${++n}"
            result += Heading(match.groupValues[1].length, text, anchor)
        }
        return result
    }

    /** Every link of the page is absolute or goes to one heading of the page. */
    private fun assertLinksResolve(page: String) {
        val anchors = headings(page).map { it.anchor }
        for (href in Regex("(?<!\\\\)\\]\\(([^)]*)\\)").findAll(page).map { it.groupValues[1] }) {
            if (href.startsWith("#")) assertTrue(href.drop(1) in anchors, "no heading for $href")
            else assertTrue(href.startsWith("https://"), "a link out of the document: $href")
        }
    }

    /** The `##` heading of the entry that has the heading of [anchor]. */
    private fun entryOf(page: String, anchor: String): String {
        val all = headings(page)
        return all.take(all.indexOfFirst { it.anchor == anchor } + 1).last { it.level == 2 }.text
    }

    private fun outline(page: String, maxLevel: Int = 3) = headings(page).filter { it.level <= maxLevel }.map { "${"#".repeat(it.level)} ${it.text}" }

    private fun section(page: String, heading: String) = page.substringAfter("\n$heading\n").substringBefore("\n## ")

    @Test
    fun matchesTheSnapshot() {
        val dossier = dossier(
            DossierEntry(flow, listOf("happyPath", "outcomes", "systems")),
            DossierEntry(orders, listOf("aggregates", "commands", "glossary")),
            DossierEntry(shipping, listOf("commands", "services")),
            title = "Arcadia Editions - Place an order",
        )
        assertLinksResolve(dossier.content)
        val snapshot = "snapshots/dossier/arcadia-place-order.md"
        if (updateSnapshot(snapshot, dossier.content)) return
        val expected = try {
            readTestFile(snapshot)
        } catch (e: Throwable) {
            fail("Missing snapshot $snapshot. Run the JVM tests with DSL_DOCS_UPDATE_SNAPSHOTS=true to create it.")
        }
        assertEquals(expected, dossier.content)
    }

    @Test
    fun entriesAndBlocksKeepTheGivenOrder() {
        val dossier = dossier(DossierEntry(shipping, listOf("glossary", "services")), DossierEntry(orders, listOf("commands", "apis")), title = "Two services")

        assertEquals(
            listOf(
                "# Two services", "## Contents",
                "## Arcadia Editions - Fulfillment Shipping", "### Glossary", "### Services",
                "## Arcadia Editions - Orders Checkout", "### Commands", "### APIs",
            ),
            outline(dossier.content),
        )
        assertLinksResolve(dossier.content)
    }

    @Test
    fun withoutAListAnEntryHasEveryBlockInTheUsualOrderAndEmptyOnesAreNotAProblem() {
        val dossier = dossier(DossierEntry(orders), DossierEntry(flow))

        assertEquals(
            listOf(
                "# Documentation", "## Contents",
                "## Arcadia Editions - Orders Checkout", "### APIs", "### Services", "### Aggregates", "### Domain events", "### Commands", "### Glossary",
                "## PlaceOrderFlow", "### Happy path", "### Flowchart", "### Outcomes", "### Systems", "### Alternative paths",
            ),
            outline(dossier.content),
        )
        assertEquals(emptyList(), dossier.problems)
        assertLinksResolve(dossier.content)
    }

    @Test
    fun anEmptyListGivesTheTitleAndTheDescription() {
        val dossier = dossier(DossierEntry(zdl("a.zdl", "/** What it is for. */\nconfig { title \"Orders\" }\nentity Order { id UUID }"), emptyList()), title = "Mine")

        assertEquals("# Mine\n\n## Contents\n\n- [Orders](#orders)\n\n## Orders\n\nWhat it is for.\n", dossier.content)
        assertEquals(emptyList(), dossier.problems)
    }

    @Test
    fun noEntriesGiveADocumentThatSaysSo() {
        assertEquals(Dossier("# Documentation\n\nThis document has no entries.\n", emptyList()), dossier())
    }

    @Test
    fun theHeadingIsTheTitleOfTheBlock() {
        val rules = "@aggregate\nentity Order { id UUID }\nrules { alpha \"Alpha rule\" }"
        val zdl = orders.copy(content = orders.content + "\nrules { alpha \"Alpha rule\" }")
        for (source in listOf(zdl, flow, zdl("r.zdl", rules))) {
            val withContent = DslDocs().dossierBlocks(source).filter { it.hasContent }
            assertTrue(withContent.isNotEmpty())
            for (block in withContent) {
                val dossier = dossier(DossierEntry(source, listOf(block.id)))
                assertEquals(listOf(block.title), headings(dossier.content).filter { it.level == 3 }.map { it.text })
                assertLinksResolve(dossier.content)
            }
        }
    }

    @Test
    fun theBlocksOfASourceSayWhetherTheyHaveContent() {
        val ofOrders = DslDocs().dossierBlocks(orders)
        assertEquals(zdlBlocks, ofOrders.map { it.id })
        assertEquals(listOf("rules"), ofOrders.filterNot { it.hasContent }.map { it.id })

        val ofFlow = DslDocs().dossierBlocks(flow)
        assertEquals(zflBlocks, ofFlow.map { it.id })
        assertEquals(listOf("rules"), ofFlow.filterNot { it.hasContent }.map { it.id })

        assertTrue(DslDocs().dossierBlocks(DocsSource(SourceKind.ZDL, "empty.zdl", "")).none { it.hasContent })
        assertTrue(DslDocs().dossierBlocks(DocsSource(SourceKind.ZFL, "empty.zfl", "")).none { it.hasContent })
        assertEquals(emptyList(), DslDocs().dossierBlocks(DocsSource(SourceKind.OPENAPI, "openapi.yml", "openapi: 3.0.0")))
    }

    @Test
    fun unknownRepeatedAndEmptyBlocksAreProblemsAndTheRestIsWritten() {
        val dossier = dossier(DossierEntry(orders, listOf("services", "nope", "rules", "services", "commands")))

        assertEquals(listOf("# Documentation", "## Contents", "## Arcadia Editions - Orders Checkout", "### Services", "### Commands"), outline(dossier.content))
        assertEquals(
            listOf(
                "orders/domain-model.zdl: unknown block 'nope', the blocks of a ZDL are apis, services, aggregates, rules, domainEvents, commands, glossary",
                "orders/domain-model.zdl: the block 'services' is repeated, only the first one is shown",
                "orders/domain-model.zdl: the block 'rules' has nothing to show",
            ),
            dossier.problems,
        )
        assertFalse(dossier.content.contains("[Rules]"), "an empty block is not in the contents")
    }

    @Test
    fun aSourceOfAnotherKindIsAProblem() {
        val dossier = dossier(DossierEntry(DocsSource(SourceKind.OPENAPI, "openapi.yml", "openapi: 3.0.0")), DossierEntry(orders, emptyList()))

        assertEquals(listOf("openapi.yml: a dossier takes ZDL and ZFL sources, not OPENAPI"), dossier.problems)
        assertTrue(dossier.content.contains("## Arcadia Editions - Orders Checkout"))
    }

    private val sales = zdl("sales.zdl", "config { title \"Sales\" }\n@aggregate\nentity Order { id UUID }\nservice SalesService for (Order) { sell(Order) Order withEvents OrderPlaced }\nevent OrderPlaced { id UUID }")
    private val depot = zdl("depot.zdl", "config { title \"Depot\" }\n@aggregate\nentity Order { id UUID }\nservice DepotService for (Order) { pack(Order) Order withEvents OrderPlaced }\nevent OrderPlaced { id UUID }")

    private fun links(row: String) = Regex("\\]\\(#([^)]*)\\)").findAll(row).map { it.groupValues[1] }.toList()

    @Test
    fun twoModelsWithTheSameTypeNamesLinkEachToItsOwn() {
        val page = dossier(DossierEntry(sales, listOf("commands", "glossary")), DossierEntry(depot, listOf("glossary", "commands"))).content

        assertLinksResolve(page)
        for ((command, entry) in listOf("sell" to "Sales", "pack" to "Depot")) {
            val anchors = links(page.lines().single { it.startsWith("| $command |") })
            assertEquals(3, anchors.size)
            assertEquals(setOf(entry), anchors.map { entryOf(page, it) }.toSet())
            assertEquals(listOf("Order", "OrderPlaced"), anchors.map { a -> headings(page).single { it.anchor == a }.text }.distinct())
        }
    }

    @Test
    fun commandsWithoutTheirGlossaryArePlainTextEvenWhenAnotherModelHasTheName() {
        val page = dossier(DossierEntry(sales, listOf("commands")), DossierEntry(depot, listOf("glossary"))).content

        assertTrue(page.contains("| sell | Order | Order | OrderPlaced |  |  |"), page)
        assertLinksResolve(page)
    }

    @Test
    fun theSameSourceInTwoEntriesIsOneModel() {
        val page = dossier(DossierEntry(sales, listOf("commands")), DossierEntry(depot, listOf("glossary")), DossierEntry(sales, listOf("glossary"))).content

        assertLinksResolve(page)
        val all = headings(page)
        val target = links(page.lines().single { it.startsWith("| sell |") }).first()
        val lastSales = all.indexOfLast { it.level == 2 && it.text == "Sales" }
        assertTrue(all.indexOfFirst { it.anchor == target } > lastSales, page)
    }

    @Test
    fun aFlowAndTwoModelsShareOneTableOfContents() {
        val dossier = dossier(DossierEntry(flow), DossierEntry(orders), DossierEntry(shipping), title = "Contents")
        val page = dossier.content

        assertLinksResolve(page)
        assertEquals(1, page.lines().count { it == "## Contents" })
        assertEquals(headings(page).map { it.anchor }.toSet().size, headings(page).size)
        val contents = links(page.substringAfter("## Contents\n").substringBefore("\n## "))
        assertEquals(headings(page).filter { it.level in 2..3 && it.text != "Contents" }.map { it.anchor }, contents)
        // The page of a flow links its outcomes to its paths; both are here.
        assertTrue(section(page, "### Outcomes").contains("[Happy path](#happy-path)"))
        for (absent in listOf("<!--", "sha256", "Back to", ".md)", "Source:", "| Module |")) assertFalse(page.contains(absent), absent)
        // The modulith copy has a state that no transition reaches: a warning of the model, told and not written.
        assertEquals(listOf("shipping/domain-model.zdl: line 24:0: State FAILED of Fulfillment cannot be reached from SCHEDULED."), dossier.problems)
        assertFalse(page.contains("**Problems**"))
    }

    @Test
    fun outcomesWithoutThePathsArePlainText() {
        val page = dossier(DossierEntry(flow, listOf("outcomes"))).content

        assertTrue(page.contains("Happy path<br>from StartOrderCheckout"), page)
        assertLinksResolve(page)
    }

    @Test
    fun aModelWithASyntaxErrorIsAProblemAndTheRestIsWritten() {
        val broken = zdl("broken.zdl", "config { title \"Broken\" }\n@aggregate\nentity Order { id UUID }\nservice S for (Order) { run(")
        val brokenFlow = flow.copy(content = flow.content.substringBefore("    end {"))
        val dossier = dossier(DossierEntry(broken), DossierEntry(brokenFlow), DossierEntry(orders, listOf("commands")))

        assertTrue(dossier.problems.any { it.startsWith("broken.zdl: line 4:") }, dossier.problems.toString())
        assertTrue(dossier.problems.any { it.startsWith("flows/place-order-flow.zfl: line ") }, dossier.problems.toString())
        assertTrue(dossier.content.contains("## Broken\n"))
        assertTrue(dossier.content.contains("| startOrderCheckout |"))
        assertLinksResolve(dossier.content)
    }

    @Test
    fun aModelCutAnywhereNeverThrows() {
        for (source in listOf(shipping, flow)) {
            for (tenth in 0..9) {
                val cut = source.copy(content = source.content.take(source.content.length * tenth / 10))
                assertLinksResolve(dossier(DossierEntry(cut), DossierEntry(orders, emptyList())).content)
                DslDocs().dossierBlocks(cut)
            }
        }
    }

    @Test
    fun aFileWithSeveralFlowsTellsTheOnesItDoesNotShow() {
        val two = flow.copy(content = flow.content + "\nflow Another { start Go { id String } end { done: Go } }\n")

        assertEquals(listOf("flows/place-order-flow.zfl: only the first flow, PlaceOrderFlow, is shown; the file also has Another"), dossier(DossierEntry(two, emptyList())).problems)
    }

    @Test
    fun aSourceWithoutATitleIsNamedByItsPath() {
        assertTrue(dossier(DossierEntry(zdl("a/model.zdl", "entity Order { id UUID }"), emptyList())).content.contains("## a/model.zdl\n"))
        assertTrue(dossier(DossierEntry(DocsSource(SourceKind.ZFL, "a/empty.zfl", ""))).content.contains("## a/empty.zfl\n"))
    }

    @Test
    fun whatTheUserWroteCannotAddMarkupOrRelativeLinks() {
        val hostile = "<script>alert(1)</script> ![x](https://evil.test/a.png) [go](../a.yml) [order](#order) [web](https://example.test/docs) [run](javascript:alert) " +
            "[t](https://evil.test <img>)"
        val model = zdl(
            "m.zdl",
            """
            /** $hostile */
            config { title "Orders <b>" }
            apis { openapi provider Local "./openapi.yml" }
            /**
             * # Injected heading
             * $hostile
             */
            @aggregate
            entity Order { /** $hostile */ id UUID }
            /** $hostile */
            service S for (Order) { /** $hostile */ run(Order) Order }
            rules { alpha "# Injected heading" }
            """,
        )
        val hostileFlow = flow.copy(content = flow.content.replace("Covers the full lifecycle", "$hostile\n * # Injected heading\n * Covers the full lifecycle"))
        val dossier = dossier(DossierEntry(model), DossierEntry(hostileFlow), title = "A <i> [title](x) #")
        val page = dossier.content

        assertEquals(emptyList(), dossier.problems)
        assertLinksResolve(page)
        assertFalse(headings(page).any { it.text.contains("Injected") }, page)
        val prose = page.split("```mermaid\n").joinToString("") { it.substringAfter("\n```\n") }
        for (active in listOf("<script", "<img", "<b>", "<i>", "(../", "(#order)", "(javascript", "(./")) assertFalse(prose.contains(active), "$active in $page")
        assertFalse(Regex("!\\[").containsMatchIn(prose), page)
        assertTrue(page.contains("[web](https://example.test/docs)"), page)
        assertTrue(page.contains("| Local | openapi | provider | ./openapi.yml |"), page)
        assertTrue(page.startsWith("# A &lt;i&gt; \\[title\\](x) \\#\n"), page)
    }

    @Test
    fun theDescriptionOfAFlowKeepsItsParagraphsWithoutTheName() {
        val page = dossier(DossierEntry(flow, emptyList())).content

        assertTrue(page.contains("## PlaceOrderFlow\n\nCovers the full lifecycle of a customer order during a limited edition drop,"), page)
        assertTrue(page.contains("\n\nStock reservation happens before payment."), page)
    }

    @Test
    fun lineEndingsDoNotChangeTheDocument() {
        val entries = listOf(DossierEntry(flow), DossierEntry(orders))
        val crlf = entries.map { it.copy(source = it.source.copy(content = it.source.content.replace("\n", "\r\n"))) }

        assertEquals(DslDocs().dossier(entries), DslDocs().dossier(crlf))
        assertEquals(DslDocs().dossier(entries), DslDocs().dossier(entries))
    }
}
