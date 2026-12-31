package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.project.ProjectSpec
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
        assertEquals("4: Unknown key models: an entry of spec has from, useCases, eventModels, zdl, zfl, openapi, asyncapi", unknown.problems.single().let { "${it.line}: ${it.message}" })
        assertEquals("a.zdl", unknown.entries.single().files.single().path)
        assertEquals(
            listOf(
                "3: ../b/a.zdl leaves its place: another folder goes in from", "4: https://e.org/a.zfl is not a relative path: its place goes in from",
                "5: use-cases/ is a folder", "6: em/**/a.md has **: a * is any text of one name", "7: C:/a.yml is not a relative path: its place goes in from",
            ),
            problems("spec:", "  - zdl: ../b/a.zdl", "    zfl: https://e.org/a.zfl", "    useCases: use-cases/", "    eventModels: em/**/a.md", "    openapi: C:/a.yml"),
        )
        assertEquals(listOf("3: This entry of spec has no files"), problems("spec:", "  - from: ../a"))
        assertEquals(listOf("3: zdl is a path or a list of paths"), problems("spec:", "  - zdl:"))
        assertEquals(listOf("2: spec is a list of places with their files"), problems("spec:", "  zdl: a.zdl"))
        assertEquals(1, problems("spec: [").size)
    }

    @Test
    fun aFileWithoutTheBlockHasNone() {
        for (text in listOf("", "# Shop\n", "---\ntitle: x\n---\n", "---\nspec:\n  - zdl: a.zdl\n", "\n---\nspec: []\n---\n")) assertNull(ProjectSpec.read(text), text)
        assertEquals("a.zdl", ProjectSpec.read("\uFEFF---\r\nspec:\r\n  - zdl: a.zdl\r\n---\r\n")!!.entries.single().files.single().path)
    }
}
