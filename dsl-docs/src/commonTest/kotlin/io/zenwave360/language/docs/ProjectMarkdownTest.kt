package io.zenwave360.language.docs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** spec:flows/project-spec#ps-r13, ps-r15, ps-r18. */
class ProjectMarkdownTest {
    private fun approval(line: String) = ProjectMarkdown.approvalOf("# Shop contract\n\n$line\n\n## G1 One\n")?.let { it.date ?: "not approved" }
    private fun release(line: String) = ProjectMarkdown.releaseOf("# Shop report\r\n\r\n## Decision\r\n\r\n$line\r\n")?.let { it.date ?: if (it.isNo) "no" else "not decided" }

    @Test
    fun theUseCasesOfAnIterationAreItsLinks() {
        val section = "# One\n\nSee [scope](../scope.md).\n\n## Use cases\n\n- [Buy](../use-cases/buy.md) outcomes 1, 2\n- [Pay](../use-cases/pay.md#x) and [Buy](../use-cases/buy.md)\n\n## Left out\n\n- [Refund](../use-cases/refund.md)\n"
        assertEquals(listOf("../use-cases/buy.md", "../use-cases/pay.md"), ProjectMarkdown.linksOfIteration(section))
        assertEquals(listOf("a.md", "b.md"), ProjectMarkdown.linksOfIteration("# v1\n\nFirst [a](a.md)\nand\n\n## Then\n\n1. [b](b.md)\n\n```\n[c](c.md)\n```\n[top](#v1)\n"))
        // An empty section says that it has none.
        assertEquals(emptyList(), ProjectMarkdown.linksOfIteration("# v1\n\n[a](a.md)\n\n## Use cases\n"))
        assertEquals(emptyList(), ProjectMarkdown.linksOfIteration(""))
    }

    @Test
    fun theStateIsWhatIsWritten() {
        assertEquals(listOf("2026-12-28", "2026-12-28", "not approved", null, null, null), listOf("approved: 2026-12-28", "Approved: 2026-12-28, by Ana", "approved:", "approved: soon", "approved: no", "Nobody").map(::approval))
        assertEquals(listOf("2026-12-28", "not decided", "no", "no", null, null), listOf("released: 2026-12-28", "released:", "released: no", "released: No, the refund fails", "released: not yet", "").map(::release))
        assertNull(ProjectMarkdown.approvalOf("# a\n\n```\napproved: 2026-12-28\n```\n"))
    }

    @Test
    fun theResultAndTheActorAreAsWritten() {
        assertEquals("1 of 2 guarantees demonstrated", ProjectMarkdown.resultOf("# r\n\n- **Verified:** commit `3f2a91c`\n- **Result:** 1 of 2\n  guarantees demonstrated\n\n## Limits\n"))
        assertNull(ProjectMarkdown.resultOf("# r\n\n| Guarantee | Result |\n|---|---|\n"))
        assertEquals("Citizen, or staff for them", ProjectMarkdown.actorOf("# Book\r\n\r\n- **Actor:** Citizen, or staff for them\r\n- **Goal:** play\r\n"))
        assertNull(ProjectMarkdown.actorOf("# Book\n\nText\n"))
    }

    @Test
    fun aQuestionSaysWhatItStops() {
        fun blocks(lines: String) = ProjectMarkdown.blocksOf("# Q-01 Who pays\r\n\r\nstatus: open\r\n$lines\r\n\r\n## Problem\r\nblocks: all\r\n")
            ?.let { (it.links + it.tasks + listOfNotNull("all".takeIf { _ -> it.isAll }, "nothing".takeIf { _ -> it.isNothing })).joinToString(" ") + if (it.isWrong) "wrong: ${it.written}" else "" }
        assertEquals("../use-cases/buy.md", blocks("blocks: [Buy](../use-cases/buy.md#x)"))
        assertEquals("a.md b.md", blocks("blocks: [Buy, or not](a.md),\n  [Pay](b.md), [Buy](a.md)\niteration: [One](one.md)"))
        assertEquals("T-08 T-09", blocks("Blocks: T-08, T-09, T-08"))
        assertEquals("a.md T-8", blocks("blocks: T-8, [T-9 in its name](a.md)"))
        assertEquals(listOf("all", "nothing"), listOf("blocks: all", "blocks: Nothing ").map(::blocks))
        assertEquals(
            listOf("wrong: ", "wrong: all, T-08", "wrong: nothing yet", "wrong: nothing, [Buy](a.md)", "wrong: the payment", "wrong: [Buy]()", "wrong: T-08b"),
            listOf("blocks:", "blocks: all, T-08", "blocks: nothing yet", "blocks: nothing, [Buy](a.md)", "blocks: the payment", "blocks: [Buy]()", "blocks: T-08b").map(::blocks),
        )
        // The one of before is not read.
        assertEquals(listOf(null, null), listOf("iteration: all", "found by: Ana").map(::blocks))
    }
}
