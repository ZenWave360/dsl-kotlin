package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.project.ProjectSpec
import io.zenwave360.language.eventmodeling.project.SpecFile
import io.zenwave360.language.eventmodeling.project.SpecFileKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** spec:flows/project-spec#ps-r2, ps-r3. */
class ProjectSpecTest {
    private fun read(vararg lines: String) = ProjectSpec.read("---\n" + lines.joinToString("\n") + "\n---\n\n# Shop\n")!!
    private fun problems(vararg lines: String) = read(*lines).problems.map { "${it.line}: ${it.message}" }

    @Test
    fun aFolderAndAnAddressAreTheirPlacesInOrder() {
        val spec = read(
            "spec:",
            "  - from: [\"../shop-api\", \"https://raw.example.com/shop/main/\"]",
            "    zfl: flows/buy.zfl",
            "    eventModels: [em/customer.md, em/warehouse.md]",
            "    openapi: orders-openapi.yml",
        )
        assertEquals(emptyList(), spec.problems)
        val entry = spec.entries.single()
        assertEquals(listOf("../shop-api", "https://raw.example.com/shop/main"), entry.from)
        assertEquals(
            listOf("ZFL flows/buy.zfl 4", "EVENT_MODELS em/customer.md 5", "EVENT_MODELS em/warehouse.md 5", "OPENAPI orders-openapi.yml 6"),
            entry.files.map { "${it.kind} ${it.path} ${it.line}" },
        )
    }

    @Test
    fun withoutFromTheFilesAreOfTheRepository() {
        val spec = read("title: x", "spec:", "  - useCases: docs/use-cases/*-*.md", "    zdl:", "      - docs/models/*.zdl", "      - other.zdl")
        assertEquals(emptyList(), spec.problems)
        val entry = spec.entries.single()
        assertEquals(emptyList(), entry.from)
        assertEquals(listOf(4, 6, 7), entry.files.map { it.line })
        val useCases = entry.files.first()
        assertEquals(SpecFileKind.USE_CASES, useCases.kind)
        assertTrue(useCases.matches(listOf("docs", "use-cases", "01-book.md")))
        assertFalse(useCases.matches(listOf("docs", "use-cases", "README.md")))
        assertFalse(useCases.matches(listOf("docs", "use-cases", "old", "01-book.md")))
        assertFalse(useCases.matches(listOf("docs", "use-cases", ".hidden-one.md")))
        assertFalse(useCases.matches(listOf("docs", "use-cases", "01-bookxmd")))
    }

    @Test
    fun whatIsWrongIsAtItsLineAndTheRestStays() {
        assertEquals(listOf("3: models/*.zdl has a *, and an address does not list its files"), problems("spec:", "  - {from: https://e.org/a, zdl: [models/*.zdl, b.zdl]}"))
        val unknown = read("spec:", "  - zdl: a.zdl", "    models: b.zdl")
        assertEquals("4: Unknown key models: an entry of spec has from, useCases, eventModels, zdl, zfl, openapi, asyncapi, iterations, glossary, adrs", unknown.problems.single().let { "${it.line}: ${it.message}" })
        assertEquals("a.zdl", unknown.entries.single().files.single().path)
        assertEquals(
            listOf(
                "3: ../b/a.zdl leaves its place: another folder goes in from", "4: https://e.org/a.zfl is not a relative path: its place goes in from",
                "5: use-cases/ is a folder", "6: em/**a.md has ** in a name: ** is a whole name of the path, any number of folders", "7: C:/a.yml is not a relative path: its place goes in from",
            ),
            problems("spec:", "  - zdl: ../b/a.zdl", "    zfl: https://e.org/a.zfl", "    useCases: use-cases/", "    eventModels: em/**a.md", "    openapi: C:/a.yml"),
        )
        assertEquals(listOf("3: docs/** is every folder: the name of its files is missing"), problems("spec:", "  - useCases: docs/**"))
        assertEquals(listOf("3: This entry of spec has no files"), problems("spec:", "  - from: ../a"))
        assertEquals(listOf("3: zdl is a path or a list of paths"), problems("spec:", "  - zdl:"))
        assertEquals(listOf("2: spec is a list of places with their files"), problems("spec:", "  zdl: a.zdl"))
        assertEquals(1, problems("spec: [").size)
    }

    @Test
    fun twoStarsAreAnyNumberOfFolders() {
        val spec = read("spec:", "  - useCases: [docs/use-cases/**/*-*.md, docs/use-cases/*/*-*.md, \"**/a/**/b.md\"]")
        assertEquals(emptyList(), spec.problems.map { it.message })
        val (nested, one, two) = spec.entries.single().files
        fun named(file: SpecFile, vararg paths: String) = paths.filter { file.matches(it.split('/')) }
        val paths = arrayOf(
            "docs/use-cases/01-buy.md", "docs/use-cases/citizen/01-buy.md", "docs/use-cases/citizen/vip/01-buy.md",
            "docs/use-cases/citizen/README.md", "docs/use-cases/.old/01-buy.md", "docs/use-cases/target/01-buy.md", "docs/other/01-buy.md",
        )
        assertEquals(paths.take(3), named(nested, *paths))
        assertEquals(listOf(paths[1], paths[5]), named(one, *paths))
        assertEquals(listOf("a/b.md", "x/a/y/a/z/b.md"), named(two, "a/b.md", "x/a/y/a/z/b.md", "b.md", "a/c.md"))
        assertTrue(nested.isPattern && nested.isAnyFolders(2) && !nested.isAnyFolders(3) && nested.matches(2, "citizen") && !nested.matches(2, ".git"))
    }

    /** spec:flows/project-spec#ps-r13, ps-r14, ps-r16. */
    @Test
    fun iterationsGlossaryAndAdrsHaveAConvention() {
        fun SpecFile.text() = "${kind.key} $path $isDefault" + names?.let { " ${it.contract} ${it.report} ${it.board}" }.orEmpty()
        val usual = "verification-contract.md assurance-report.md docs/tasks.md"
        val iterations = "iterations docs/iterations/*/iteration.md true $usual"
        val none = read("spec:", "  - zdl: a.zdl")
        assertEquals(listOf(iterations, "glossary GLOSSARY.md true", "adrs docs/adr/*.md true"), none.defaults.files.map { it.text() })
        assertEquals(1, none.entries.single().files.size)

        // With the key, only what it says counts, also in another repository.
        val own = read("spec:", "  - iterations: [plan/*.md, old/v1.md]", "  - from: ../models", "    glossary: words.md", "    adrs: adr/*.md")
        assertEquals(emptyList(), own.problems.map { it.message } + own.defaults.files.map { it.path })
        assertEquals(listOf("iterations plan/*.md false $usual", "iterations old/v1.md false $usual", "glossary words.md false", "adrs adr/*.md false"), own.entries.flatMap { it.files }.map { it.text() })
    }

    @Test
    fun aGroupOfIterationsNamesWhatGoesWithThem() {
        val spec = read("spec:", "  - from: ../plans", "    iterations:", "      files: [it/*/it.md, it/last.md]", "      contract: evc.md", "      board: https://example.com/board/7")
        assertEquals(emptyList(), spec.problems.map { it.message })
        val files = spec.entries.single().files
        assertEquals(listOf("it/*/it.md 5", "it/last.md 5"), files.map { "${it.path} ${it.line}" })
        for (names in files.map { it.names!! }) assertEquals(listOf("evc.md", "assurance-report.md", "https://example.com/board/7", "true"), listOf(names.contract, names.report, names.board, "${names.isBoardAddress}"))

        // Only the board: the files are where the convention says.
        val board = read("spec:", "  - iterations: {board: plan/board.md}").entries.single().files.single()
        assertTrue(board.isDefault && board.path == "docs/iterations/*/iteration.md" && board.names!!.board == "plan/board.md" && !board.names!!.isBoardAddress)

        val wrong = read("spec:", "  - iterations:", "      files: it/*.md", "      contract: a/evc.md", "      report:", "      board: ../tasks.md", "      archive: x")
        assertEquals(
            listOf(
                "8: Unknown key archive: iterations has files, contract, report, board", "5: a/evc.md is not a name: it is a file in the folder of each iteration", "6: report has no value",
                "7: ../tasks.md is neither a path from the root of the repository nor an address of the web",
            ),
            wrong.problems.map { "${it.line}: ${it.message}" },
        )
        assertEquals("verification-contract.md", wrong.entries.single().files.single().names!!.contract)
        assertEquals(listOf("3: docs/iterations/*/iteration.md has a *, and an address does not list its files"), problems("spec:", "  - {from: https://e.org/a, iterations: {board: b.md}, zdl: a.zdl}"))
        assertEquals(listOf("3: b/*.md has a *, and there is one board"), problems("spec:", "  - iterations: {board: b/*.md}"))
    }

    @Test
    fun aFileWithoutTheBlockHasNone() {
        for (text in listOf("", "# Shop\n", "---\ntitle: x\n---\n", "---\nspec:\n  - zdl: a.zdl\n", "\n---\nspec: []\n---\n")) assertNull(ProjectSpec.read(text), text)
        assertEquals("a.zdl", ProjectSpec.read("\uFEFF---\r\nspec:\r\n  - zdl: a.zdl\r\n---\r\n")!!.entries.single().files.single().path)
    }
}
