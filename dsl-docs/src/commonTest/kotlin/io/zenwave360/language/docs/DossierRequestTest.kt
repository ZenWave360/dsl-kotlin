package io.zenwave360.language.docs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a server asks for: one operation, and links as people write them, spec:flows/dossier#dos-r3 #dos-r23 #dos-r24. */
class DossierRequestTest {

    private val docs = DslDocs()
    private val zdl = "@aggregate entity Order { a String }\nservice S for (Order) { run(id) Order withEvents Done }\nevent Done { a String }"

    private fun model(path: String, content: String = zdl) = DocsSource(SourceKind.ZDL, path, content)
    private fun flow(path: String, vararg zdls: String) = DocsSource(
        SourceKind.ZFL, path,
        "systems { @zdl(${zdls.joinToString(", ") { "\"$it\"" }}) M { service S { commands: run } } }\nflow F { start Go { a String } when Go do run { service M.S emits Done } end { ok: Done } }",
    )
    private fun useCase(path: String, link: String) = DocsSource(SourceKind.USE_CASE, path, "# U\n\n- **Actor:** Ann\n- **Goal:** g\n- **Outcomes:**\n  - e\n- **Model:** [m]($link)\n")
    private fun input(vararg sources: DocsSource, base: String? = null) = DossierInput(sources.toList(), DossierSelection(DossierPreset.ARCHITECTS), base = base)

    /** The ids of the elements that the use cases reach, once there is nothing wrong. */
    private fun reached(input: DossierInput): List<String> {
        fun all(node: DossierNode): List<DossierNode> = listOf(node) + node.children.flatMap(::all)
        val outline = docs.dossierOutline(input)
        assertEquals(emptyList(), outline.problems)
        return outline.parts.flatMap(::all).filter { it.usedBy.isNotEmpty() && (it.kind == DossierNodeKind.FLOW || it.kind == DossierNodeKind.BLUEPRINT) }.map { it.id }
    }

    // ---- one operation -----------------------------------------------------------------------

    @Test
    fun oneRequestIsTheThreeOperations() {
        val start = input(useCase("u.md", "f.zfl"), flow("f.zfl", "m.zdl"), model("m.zdl")).let { it.copy(selection = docs.dossierCheck(it, "m.zdl#events.Done", false)) }
        val actions = mapOf(
            null to start.selection,
            DossierAction.Check("u.md", false) to docs.dossierCheck(start, "u.md", false),
            DossierAction.Full("m.zdl", true) to docs.dossierFull(start, "m.zdl", true),
            DossierAction.Preset(DossierPreset.STAKEHOLDERS) to docs.dossierPreset(start, DossierPreset.STAKEHOLDERS),
        )
        for ((action, selection) in actions) {
            val result = docs.dossierRequest(start, action)
            val after = start.copy(selection = selection)
            assertEquals(DossierResult(selection, docs.dossierOutline(after), docs.dossier(after)), result, "$action")
            assertEquals(result.copy(document = null), docs.dossierRequest(start, action, document = false))
        }
        assertNull(docs.dossierRequest(start, document = false).document)
    }

    // ---- links -------------------------------------------------------------------------------

    @Test
    fun aLinkCanLeaveTheBaseFolderAndComeBack() {
        val sources = arrayOf(useCase("../use-cases/u.md", "../business-flows/x.zfl"), flow("x.zfl", "../business-flows/models/m.zdl"), model("models/m.zdl"))
        for (base in listOf("business-flows", "/repo/business-flows/", "C:\\repo\\business-flows", "file:///c:/repo/business-flows")) {
            assertEquals(listOf("x.zfl#F", "models/m.zdl"), reached(input(*sources, base = base)), base)
        }
        assertTrue(docs.dossierOutline(input(*sources)).problems.any { "business-flows/x.zfl" in it.message })
        // Outside the base nothing changes.
        val outside = arrayOf(useCase("../use-cases/u.md", "../flows/x.zfl"), flow("../flows/x.zfl", "../../api/m.zdl"), model("../../api/m.zdl"))
        for (base in listOf(null, "/repo/dossiers")) assertEquals(listOf("../flows/x.zfl#F", "../../api/m.zdl"), reached(input(*outside, base = base)))
    }

    @Test
    fun anAddressKeepsItsScheme() {
        val address = "https://host.test/api/m.zdl"
        for (base in listOf(null, "/repo")) {
            assertEquals(listOf("f.zfl#F", address), reached(input(useCase("u.md", "f.zfl"), flow("f.zfl", address), model(address), base = base)))
            assertEquals(listOf("https://host.test/f.zfl#F", address), reached(input(useCase("https://host.test/u/u.md", "../f.zfl"), flow("https://host.test/f.zfl", "./api/m.zdl"), model(address), base = base)))
        }
    }

    @Test
    fun aUseCaseLinksToAnAddressThatIsASource() {
        val address = "https://host.test/api/m.zdl"
        assertEquals(listOf(address), reached(input(useCase("u.md", "$address#S.run"), model(address))))
        // Another address is only for the reader.
        val problems = docs.dossierOutline(input(useCase("u.md", "https://host.test/other.zdl"), model(address))).problems
        assertEquals(listOf("it has no link to a model"), problems.map { it.message })
    }

    @Test
    fun aLinkIsDecoded() {
        val names = mapOf("a%20b.zdl" to "a b.zdl", "pedidos-a%C3%B1o.zdl" to "pedidos-año.zdl", "%28x%29%23.zdl" to "(x)#.zdl", "%F0%9F%98%80.zdl" to "\uD83D\uDE00.zdl", "100%.zdl" to "100%.zdl", "%C3.zdl" to "%C3.zdl", "%zz%C3%A9%FF.zdl" to "%zzé%FF.zdl", "%252F.zdl" to "%2F.zdl")
        for ((link, path) in names) {
            assertEquals(listOf(path), reached(input(useCase("u.md", "$link#S.run"), model(path))), link)
            assertEquals(listOf("f.zfl#F", path), reached(input(useCase("u.md", "f.zfl"), flow("f.zfl", link), model(path))), link)
        }
    }

    @Test
    fun aSystemHasTheFirstOfItsFilesThatIsThere() {
        val sources = arrayOf(useCase("u.md", "f.zfl"), model("a.zdl"), model("b.zdl"))
        assertEquals(listOf("f.zfl#F", "b.zdl"), reached(input(*sources, flow("f.zfl", "none.zdl", "b.zdl", "a.zdl"))))
        assertEquals(listOf("f.zfl#F", "a.zdl"), reached(input(*sources, flow("f.zfl", "a.zdl", "b.zdl"))))
    }
}
