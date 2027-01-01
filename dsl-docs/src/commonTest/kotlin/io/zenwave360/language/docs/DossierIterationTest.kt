package io.zenwave360.language.docs

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A dossier made from an iteration, spec:flows/dossier#dos-r30. */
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

    private fun input(preset: DossierPreset = DossierPreset.STAKEHOLDERS, iteration: String = this.iteration, contract: String? = this.contract, selection: DossierSelection = DossierSelection(preset, from = path)) = DossierInput(
        listOf(useCase("cancel", "cancelOrder"), useCase("change", "changeOrder"), useCase("place", "placeOrder")) + DocsSource(SourceKind.ZDL, "models/shop.zdl", shop) +
            DocsSource(SourceKind.ITERATION, path, iteration) + listOfNotNull(contract?.let { DocsSource(SourceKind.VERIFICATION_CONTRACT, "iterations/02-refund/verification-contract.md", it) }),
        selection,
    )

    private fun part(outline: DossierOutline, id: String) = outline.parts.first { it.id == id }

    @Test
    fun theIterationGivesTheUseCasesAndTheirOrder() {
        val outline = docs.dossierOutline(input())
        assertEquals(emptyList(), outline.problems)
        assertEquals(listOf("iteration", "useCases", "guarantees", "glossary", "flows", "lifecycles", "blueprints", "adrs"), outline.parts.map { it.id })
        assertEquals(listOf("use-cases/place.md", "use-cases/cancel.md"), part(outline, "useCases").children.map { it.id })
        val commands = part(outline, "blueprints").children.single().children.first { it.title == "Commands" }.children.filter { it.checked }
        assertEquals(listOf("OrderService.placeOrder", "OrderService.cancelOrder"), commands.map { it.title })
        assertEquals(listOf("iteration", "useCases", "guarantees", "flows"), docs.dossierOutline(input(DossierPreset.ARCHITECTS)).parts.take(4).map { it.id })

        val byHand = docs.dossierOutline(input(selection = DossierSelection(files = listOf("use-cases/change.md"), from = path)))
        assertEquals(listOf("place", "cancel", "change"), part(byHand, "useCases").children.map { it.id.substringAfter('/').substringBefore('.') })
    }

    @Test
    fun stakeholdersReadWhatIsGuaranteedAndWhy() {
        val content = docs.dossier(input()).content
        assertContains(content, "## Iteration 02-refund\n\n**Goal:** a customer gets the money back without calling us\n\n**Left out**\n\n- Partial refunds: scope, \"Not now\".\n\nSource: [`iterations/02-refund/iteration.md`](iterations/02-refund/iteration.md).\n\n## Use cases\n")
        assertContains(content, "  1. one\n  2. two\n  3. three\n- **In this iteration:** outcomes 1, 3\n")
        assertContains(content, "  - one\n  - two\n  - three\n- **Model:** `cancelOrder`".substringBefore("`cancel"))
        assertContains(
            content,
            "## Guarantees\n\nApproved: 2026-12-28. Source: [`iterations/02-refund/verification-contract.md`](iterations/02-refund/verification-contract.md).\n\n### G6 Never more than paid\n\n" +
                "The total refunded is never more than what was captured.\n\n- **Why it matters:** it is money.\n- **Source:** [`iterations/02-refund/verification-contract.md`](iterations/02-refund/verification-contract.md#g6-never-more-than-paid)\n",
        )
        assertFalse("Technique" in content || "Notes" in content)
    }

    @Test
    fun architectsReadAllOfAGuarantee() {
        val content = docs.dossier(input(DossierPreset.ARCHITECTS)).content
        assertContains(content, "- **Technique:** property-based testing.\n- **Must detect:** the same cancellation refunded twice.\n- **Comes from:** [Cancel it](#cancel-it), [`cancelOrder`](#cancelorder), in [")
        assertContains(content, " and [ADR 1](adr/1.md).\n")
        assertContains(docs.dossier(input(contract = contract.replace("2026-12-28", ""))).content, "## Guarantees\n\nNot approved yet. Source:")
    }

    /** What the iteration has later is in the dossier without checking it, and what someone left out stays out. */
    @Test
    fun aSavedDossierFollowsItsIteration() {
        val one = iteration.replace("- [Cancel it](../../use-cases/cancel.md)\n", "")
        val saved = docs.dossierCheck(input(iteration = one, contract = null), "use-cases/place.md", false).saved()
        assertEquals(path, saved.from)
        val now = input(selection = saved)
        val outline = docs.dossierOutline(now)
        assertEquals(listOf("iteration", "useCases", "guarantees"), outline.parts.take(3).map { it.id })
        assertEquals(listOf("place" to false, "cancel" to true), part(outline, "useCases").children.map { it.id.substringAfter('/').substringBefore('.') to it.checked })
        assertTrue(part(outline, "guarantees").let { it.checked && it.children.single().checked })
        val commands = part(outline, "blueprints").children.single().children.first { it.title == "Commands" }.children.filter { it.checked }
        assertEquals(listOf("OrderService.cancelOrder"), commands.map { it.title })
        val content = docs.dossier(now).content
        assertContains(content, "### Cancel it")
        assertFalse("### Place it" in content)
        assertEquals(content, docs.dossierRequest(now).document!!.content)
    }

    @Test
    fun whatIsNotThereIsSaid() {
        val broken = docs.dossierOutline(input(iteration = iteration.replace("place.md", "gone.md")))
        assertEquals(listOf("$path: the use case use-cases/gone.md is not among the files"), broken.problems.map { "${it.source}: ${it.message}" })
        // Any other file only says what the dossier was made from, and then all the use cases are there.
        val outline = docs.dossierOutline(input(selection = DossierSelection(from = "use-cases/place.md")))
        assertEquals(3, part(outline, "useCases").children.size)
        assertFalse(outline.parts.any { it.id == "iteration" || it.id == "guarantees" })
        assertEquals(outline.parts, docs.dossierOutline(input(selection = DossierSelection())).parts)
    }

    @Test
    fun anotherVersionIsComparedOnlyForTheIteration() {
        val given = input()
        val since = DossierSince("v1", given.sources.filter { it.kind == SourceKind.USE_CASE || it.kind == SourceKind.ZDL } + useCase("old", "changeOrder"))
        assertContains(docs.dossier(given.copy(since = since)).content, "No changes in the use cases, the flows and the models.")
    }

    @Test
    fun aDossierFromAProjectHasWhatIsAddedToItLater() {
        val project = "docs/project.md"
        val eventModel = DocsSource(SourceKind.EVENT_MODEL, "em/ann.md", "# Ann\n\n```mermaid\neventmodeling\n\ntf 01 cmd Order.placeOrder\n```\n")
        fun input(vararg useCases: DocsSource, selection: DossierSelection = DossierSelection(from = project)) =
            DossierInput(useCases.toList() + DocsSource(SourceKind.ZDL, "models/shop.zdl", shop) + eventModel + DocsSource(SourceKind.PROJECT, project, "# Shop\n"), selection)
        val (place, cancel, change) = listOf(useCase("place", "placeOrder"), useCase("cancel", "cancelOrder"), useCase("change", "changeOrder"))
        val first = input(place, cancel)
        assertFalse(docs.dossierOutline(first).parts.any { it.id == "iteration" })
        assertEquals(listOf("em/ann.md: no use case links to this event model", "models/shop.zdl: no use case reaches OrderService.changeOrder"), docs.dossierOutline(first).problems.map { "${it.source}: ${it.message}" }.sorted())

        // One that someone unchecked stays so, and the one that comes later is in.
        val saved = docs.dossierCheck(first, cancel.path, false).saved()
        val later = part(docs.dossierOutline(input(place, cancel, change, selection = saved)), "useCases").children
        assertEquals(mapOf(place.path to true, cancel.path to false, change.path to true), later.associate { it.id to it.checked })
        // Any other file only says where the dossier comes from.
        val other = part(docs.dossierOutline(input(place, cancel, change, selection = saved.copy(from = place.path))), "useCases").children
        assertFalse(other.first { it.id == change.path }.checked)
    }

    /** spec:flows/dossier#dos-r33 */
    @Test
    fun aDossierFromAProjectHasEverythingAndTheOneOfAnythingElseWhatItReaches() {
        val project = "docs/project.md"
        val (place, cancel) = listOf(useCase("place", "placeOrder"), useCase("cancel", "cancelOrder"))
        fun input(from: String?, preset: DossierPreset = DossierPreset.ARCHITECTS) = DossierInput(
            listOf(place, cancel, DocsSource(SourceKind.ZDL, "models/shop.zdl", shop), DocsSource(SourceKind.PROJECT, project, "# Shop\n")), DossierSelection(preset, from = from),
        )
        fun commands(input: DossierInput): Map<String, Boolean> {
            fun all(node: DossierNode): List<DossierNode> = listOf(node) + node.children.flatMap(::all)
            return docs.dossierOutline(input).parts.flatMap(::all).filter { it.kind == DossierNodeKind.COMMAND }.associate { it.title.substringAfter('.') to it.checked }
        }
        assertEquals(setOf(true), commands(input(project)).values.toSet())
        assertEquals(setOf(true), commands(input(project, DossierPreset.STAKEHOLDERS)).values.toSet())
        assertEquals(false, commands(input(place.path))["changeOrder"])
        // Without a use case, what only it has goes out, and what no use case has stays.
        val without = commands(input(project).let { it.copy(selection = docs.dossierCheck(it, cancel.path, false)) })
        assertEquals(listOf(true, false, true), listOf("placeOrder", "cancelOrder", "changeOrder").map { without[it] })
    }
}
