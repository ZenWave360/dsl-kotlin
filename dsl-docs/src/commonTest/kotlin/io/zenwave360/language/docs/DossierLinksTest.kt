package io.zenwave360.language.docs

import io.zenwave360.language.docs.internal.Markdown
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The links as people write them, spec:flows/dossier#dos-r3 #dos-r23. */
class DossierLinksTest {

    private val docs = DslDocs()
    private val zdl = "@aggregate entity Order { a String }\nservice S for (Order) { run(id) Order withEvents Done }\nevent Done { a String }"

    private fun model(path: String, content: String = zdl) = DocsSource(SourceKind.ZDL, path, content)
    private fun flow(path: String, vararg zdls: String) = DocsSource(
        SourceKind.ZFL, path,
        "systems { @zdl(${zdls.joinToString(", ") { "\"$it\"" }}) M { service S { commands: run } } }\nflow F { start Go { a String } when Go do run { service M.S emits Done } end { ok: Done } }",
    )
    private fun useCase(path: String, link: String) = DocsSource(SourceKind.USE_CASE, path, "# U\n\n- **Actor:** Ann\n- **Goal:** g\n- **Outcomes:**\n  - e\n- **Model:** [m]($link)\n")
    private fun input(vararg sources: DocsSource, base: String? = null) = DossierInput(sources.toList(), base = base)

    /** The flow and the model that the use case reaches, once there is nothing wrong. */
    private fun reached(input: DossierInput): List<String> {
        val dossier = docs.dossier(input)
        assertEquals(emptyList(), dossier.problems)
        val model = Regex("\\]\\(([^ )]*)#L\\d+ \"Command S\\.run\"\\)").find(section(dossier.content, "### U"))!!.groupValues[1]
        return listOfNotNull(if ("- **Model:** [F](#f)" in dossier.content) Regex("\\]\\(([^ )]*)#L\\d+ \"Flow F\"\\)").find(dossier.content)!!.groupValues[1] else null, model)
    }

    @Test
    fun aLinkCanLeaveTheBaseFolderAndComeBack() {
        val sources = arrayOf(useCase("../use-cases/u.md", "../business-flows/x.zfl"), flow("x.zfl", "../business-flows/models/m.zdl"), model("models/m.zdl"))
        for (base in listOf("business-flows", "/repo/business-flows/", "C:\\repo\\business-flows", "file:///c:/repo/business-flows")) {
            assertEquals(listOf("x.zfl", "models/m.zdl"), reached(input(*sources, base = base)), base)
        }
        assertTrue(docs.dossier(input(*sources)).problems.any { "business-flows/x.zfl" in it.message })
        // Outside the base nothing changes.
        val outside = arrayOf(useCase("../use-cases/u.md", "../flows/x.zfl"), flow("../flows/x.zfl", "../../api/m.zdl"), model("../../api/m.zdl"))
        for (base in listOf(null, "/repo/dossiers")) assertEquals(listOf("../flows/x.zfl", "../../api/m.zdl"), reached(input(*outside, base = base)))
    }

    @Test
    fun anAddressKeepsItsScheme() {
        val address = "https://host.test/api/m.zdl"
        for (base in listOf(null, "/repo")) {
            assertEquals(listOf("f.zfl", address), reached(input(useCase("u.md", "f.zfl"), flow("f.zfl", address), model(address), base = base)))
            assertEquals(listOf("https://host.test/f.zfl", address), reached(input(useCase("https://host.test/u/u.md", "../f.zfl"), flow("https://host.test/f.zfl", "./api/m.zdl"), model(address), base = base)))
        }
    }

    @Test
    fun aUseCaseLinksToAnAddressThatIsASource() {
        val address = "https://host.test/api/m.zdl"
        assertEquals(listOf(address), reached(input(useCase("u.md", "$address#S.run"), model(address))))
        // Another address is only for the reader.
        val problems = docs.dossier(input(useCase("u.md", "https://host.test/other.zdl"), model(address))).problems
        assertEquals(listOf("it has no link to a model"), problems.map { it.message })
    }

    @Test
    fun aLinkIsDecoded() {
        val names = mapOf("a%20b.zdl" to "a b.zdl", "pedidos-a%C3%B1o.zdl" to "pedidos-año.zdl", "%28x%29%23.zdl" to "(x)#.zdl", "%F0%9F%98%80.zdl" to "\uD83D\uDE00.zdl", "100%.zdl" to "100%.zdl", "%C3.zdl" to "%C3.zdl", "%zz%C3%A9%FF.zdl" to "%zzé%FF.zdl", "%252F.zdl" to "%2F.zdl")
        for ((link, path) in names) {
            assertEquals(listOf(Markdown.path(path)), reached(input(useCase("u.md", "$link#S.run"), model(path))), link)
            assertEquals(listOf("f.zfl", Markdown.path(path)), reached(input(useCase("u.md", "f.zfl"), flow("f.zfl", link), model(path))), link)
        }
    }

    @Test
    fun aSystemHasTheFirstOfItsFilesThatIsThere() {
        val sources = arrayOf(useCase("u.md", "f.zfl"), model("a.zdl"), model("b.zdl"))
        assertEquals(listOf("f.zfl", "b.zdl"), reached(input(*sources, flow("f.zfl", "none.zdl", "b.zdl", "a.zdl"))))
        assertEquals(listOf("f.zfl", "a.zdl"), reached(input(*sources, flow("f.zfl", "a.zdl", "b.zdl"))))
    }
}
