package io.zenwave360.language.docs

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** A dossier made from an iteration, spec:flows/dossier#dos-r35. */
class DossierIterationTest {
    private val docs = DslDocs()
    private val path = "iterations/02-refund/iteration.md"

    private val shop = """
        @aggregate entity Order { total Integer }
        @rest("/orders")
        service OrderService for (Order) {
            @post
            placeOrder(Order) Order withEvents OrderPlaced
            @delete("/{id}")
            cancelOrder(id) Order
            @put("/{id}")
            changeOrder(id, Order) Order
        }
        event OrderPlaced { total Integer }
    """.trimIndent()

    private fun useCase(name: String, command: String) = DocsSource(
        SourceKind.USE_CASE, "use-cases/$name.md",
        "# ${name.replaceFirstChar { it.uppercase() }} it\n\n- **Actor:** Ann\n- **Goal:** g\n- **Outcomes:**\n  - one\n  - two\n  - three\n- **Model:** [$command](../models/shop.zdl#OrderService.$command)\n",
    )

    private val iteration = """
        # 02-refund

        - **Goal:** a customer gets the money back
          without calling us

        ## Use cases

        In order.

        - [Place it](../../use-cases/place.md) outcomes 1, 3
        - [Cancel it](../../use-cases/cancel.md)

        ## Left out

        - Partial refunds: [scope](../../scope.md), "Not now".
    """.trimIndent()

    private val contract = """
        # 02-refund: verification contract

        approved: 2026-12-28

        ## G6 Never more than paid

        **Guarantee.** The total refunded is never more
        than what was captured.

        - **Why it matters:** it is money.
        - **Technique:** property-based testing.
        - **Must detect:** the same cancellation
          refunded twice.
        - **Source:** [Cancel it](../../use-cases/cancel.md), [cancelOrder](../../models/shop.zdl#OrderService.cancelOrder) and [ADR 1](../../adr/1.md).

        ## Notes

        Not a guarantee.
    """.trimIndent()

    private val adrs = listOf("1", "2").map { DocsSource(SourceKind.ADR, "adr/$it.md", "# Decision $it\n") }

    private fun input(iteration: String = this.iteration, contract: String? = this.contract, from: String? = path) = DossierInput(
        listOf(useCase("cancel", "cancelOrder"), useCase("change", "changeOrder"), useCase("place", "placeOrder")) + DocsSource(SourceKind.ZDL, "models/shop.zdl", shop) + adrs +
            DocsSource(SourceKind.ITERATION, path, iteration) + listOfNotNull(contract?.let { DocsSource(SourceKind.VERIFICATION_CONTRACT, "iterations/02-refund/checks.md", it) }),
        from,
    )

    private fun headings(content: String, level: String) = content.lines().filter { it.startsWith("$level ") }.map { it.removePrefix("$level ") }

    @Test
    fun theIterationGivesTheUseCasesAndTheirOrder() {
        val dossier = docs.dossier(input())
        assertEquals(emptyList(), dossier.problems)
        assertLinks(dossier.content)
        assertEquals(listOf("Contents", "Iteration 02-refund", "Use cases", "Guarantees", "Glossary", "Architecture decisions"), headings(dossier.content, "##"))
        assertEquals(listOf("Place it", "Cancel it", "G6 Never more than paid"), headings(dossier.content, "###"))
        assertEquals(listOf("Command OrderService.placeOrder", "Aggregate Order", "Event OrderPlaced"), design(dossier.content, "Place it"))
        // The annex has only what they reach.
        val annex = section(docs.dossier(input().copy(design = DossierDesign(commands = true))).content, "## Design")
        assertEquals(listOf("`Order`", "`placeOrder`", "`cancelOrder`"), headings(annex, "####"))
    }

    @Test
    fun itSaysWhatIsGuaranteedAndWhy() {
        val content = docs.dossier(input()).content
        assertContains(content, "## Iteration 02-refund\n\n**Goal:** a customer gets the money back without calling us\n\n**Left out**\n\n- Partial refunds: scope, \"Not now\".\n\nSource: [`iterations/02-refund/iteration.md`](iterations/02-refund/iteration.md).\n\n## Use cases\n")
        assertContains(content, "  1. one\n  2. two\n  3. three\n- **In this iteration:** outcomes 1, 3\n")
        assertContains(
            content,
            "## Guarantees\n\nApproved: 2026-12-28. Source: [`iterations/02-refund/checks.md`](iterations/02-refund/checks.md).\n\n### G6 Never more than paid\n\n" +
                "The total refunded is never more than what was captured.\n\n- **Why it matters:** it is money.\n- **Source:** [`iterations/02-refund/checks.md`](iterations/02-refund/checks.md#g6-never-more-than-paid)\n",
        )
        assertFalse("Technique" in content || "Notes" in content)
        assertContains(docs.dossier(input(contract = contract.replace("2026-12-28", ""))).content, "## Guarantees\n\nNot approved yet. Source:")
    }

    /** spec:flows/dossier#dos-r35 */
    @Test
    fun onlyTheDecisionsThatItLinksToAreThere() {
        fun decisions(input: DossierInput) = Regex("- (Decision \\d)").findAll(docs.dossier(input).content).map { it.groupValues[1] }.toList()
        assertEquals(listOf("Decision 1"), decisions(input()))
        assertEquals(emptyList(), decisions(input(contract = null)))
        assertEquals(listOf("Decision 2"), decisions(input(iteration = "$iteration See [two](../../adr/2.md#why).", contract = null)))
        assertEquals(listOf("Decision 1", "Decision 2"), decisions(input(from = null)))
    }

    @Test
    fun whatIsNotThereIsSaid() {
        val broken = docs.dossier(input(iteration = iteration.replace("place.md", "gone.md")))
        assertEquals(listOf("$path: the use case use-cases/gone.md is not among the files"), broken.problems.map { "${it.source}: ${it.message}" })
    }

    @Test
    fun withoutAnIterationItIsOfTheWholeProject() {
        val content = docs.dossier(input(from = null)).content
        assertEquals(listOf("Cancel it", "Change it", "Place it"), headings(content, "###"))
        assertFalse("## Iteration" in content || "## Guarantees" in content)
        // The file of the project, or any other, is the same.
        for (from in listOf("docs/project.md", "use-cases/place.md")) assertEquals(content, docs.dossier(input(from = from)).content)
    }

    @Test
    fun aProjectWarnsOfWhatNoUseCaseReaches() {
        val eventModel = DocsSource(SourceKind.EVENT_MODEL, "em/ann.md", "# Ann\n\n```mermaid\neventmodeling\n\ntf 01 cmd Order.placeOrder\n```\n")
        val sources = listOf(useCase("place", "placeOrder"), useCase("cancel", "cancelOrder"), DocsSource(SourceKind.ZDL, "models/shop.zdl", shop), eventModel)
        assertEquals(
            listOf("em/ann.md: no use case links to this event model", "models/shop.zdl: no use case reaches OrderService.changeOrder"),
            docs.dossier(DossierInput(sources)).problems.map { "${it.source}: ${it.message}" }.sorted(),
        )
    }

    @Test
    fun anotherVersionIsComparedOnlyForTheIteration() {
        val given = input()
        val since = DossierSince("v1", given.sources.filter { it.kind == SourceKind.USE_CASE || it.kind == SourceKind.ZDL } + useCase("old", "changeOrder"))
        assertContains(docs.dossier(given.copy(since = since)).content, "No changes in the use cases, the flows and the models.")
    }

    /** spec:flows/dossier#dos-r40 */
    @Test
    fun onlyTheChangesOfWhatItReachesAreTold() {
        val before = shop.replace("event OrderPlaced { total Integer }", "event OrderPlaced { total String }\nevent Gone { a String }\nevent Lost { a String }")
            .replace("cancelOrder(id) Order\n", "cancelOrder(id) Order withEvents Gone\n").replace("changeOrder(id, Order)", "changeOrder(Order)")
        fun changes(input: DossierInput): List<String> {
            val since = DossierSince("v1", input.sources.map { if (it.kind == SourceKind.ZDL) it.copy(content = before) else it })
            return section(docs.dossier(input.copy(since = since)).content, "## Changes since `v1`").lines().filter { it.startsWith("- ") }.map { it.replace(Regex("\\]\\([^)]*\\)|\\["), "") }
        }
        val own = listOf("- Changed: `cancelOrder` (events: -`Gone`)", "- Changed: `OrderPlaced` (fields: `total`)", "- Removed: `Gone`")
        assertEquals(own, changes(input()))
        assertEquals(own.toSet() + "- Changed: `changeOrder` (input: +`id`)" + "- Removed: `Lost`", changes(input(from = null)).toSet())
        // The mark is beside the name.
        val content = docs.dossier(input().let { it.copy(since = DossierSince("v1", it.sources.map { s -> if (s.kind == SourceKind.ZDL) s.copy(content = before) else s })) }).content
        assertContains(section(content, "### Place it"), "\"Event OrderPlaced\") (**Changed**)\n")
    }
}
