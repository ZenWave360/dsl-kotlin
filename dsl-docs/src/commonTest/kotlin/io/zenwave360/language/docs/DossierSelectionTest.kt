package io.zenwave360.language.docs

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a saved selection keeps when the models, the preset or the files change, spec:flows/dossier#dos-r8 #dos-r12 #dos-r18. */
class DossierSelectionTest {

    private val docs = DslDocs()

    private fun useCase(path: String, links: String) = DocsSource(SourceKind.USE_CASE, path, "# $path\n\n- **Actor:** Ann\n- **Goal:** g\n- **Outcomes:**\n  - e\n- **Model:** $links\n")

    private val alpha = DocsSource(
        SourceKind.ZDL, "a.zdl",
        """
        config { title "S - Alpha" }
        @aggregate entity Order { a String }
        service S for (Order) { run(id) Order withEvents Done  stop(id) Order withEvents Stopped }
        event Done { a String }
        event Stopped { a String }
        event Told { a String }
        """.trimIndent(),
    )
    private val beta = DocsSource(
        SourceKind.ZDL, "b.zdl",
        "config { title \"S - Beta\" }\n@aggregate entity Pay { a String }\nservice P for (Pay) { pay(id) Pay withEvents Paid }\nevent Paid { a String }",
    )
    private val flow = DocsSource(
        SourceKind.ZFL, "f.zfl",
        """
        systems { @zdl("a.zdl") Alpha { service S { commands: run } } @zdl("b.zdl") Beta { service P { commands: pay } } }
        flow F { start Go { a String } when Go do run { service Alpha.S emits Done } when Done do pay { service Beta.P emits Paid } end { ok: Paid } }
        """.trimIndent(),
    )
    private val all = architects(useCase("u.md", "[f](f.zfl)"), useCase("v.md", "[s](a.zdl#S.stop)"), flow, alpha, beta)

    private fun architects(vararg sources: DocsSource) = DossierInput(sources.toList(), DossierSelection(DossierPreset.ARCHITECTS)).let { it.copy(selection = it.selection.copy(items = docs.dossierOutline(it).items())) }

    /** Every change goes through the file, as in a client. */
    private fun DossierInput.with(selection: DossierSelection) = copy(selection = DossierSelection.fromJson(selection.toJson()))
    private fun DossierInput.check(id: String, checked: Boolean) = with(docs.dossierCheck(this, id, checked))
    private fun DossierInput.full(id: String, full: Boolean) = with(docs.dossierFull(this, id, full))
    private fun DossierInput.preset(preset: DossierPreset) = with(docs.dossierPreset(this, preset))
    private fun DossierInput.stakeholders() = preset(DossierPreset.STAKEHOLDERS)
    private fun DossierInput.backToArchitects() = preset(DossierPreset.ARCHITECTS)
    private fun DossierInput.adding(path: String, text: String) = copy(sources = sources.map { if (it.path == path) it.copy(content = it.content + "\n" + text) else it })

    /** What [change] does while the files [paths] are not there, seen when they are back. */
    private fun DossierInput.without(vararg paths: String, change: DossierInput.() -> DossierInput) =
        copy(selection = copy(sources = sources.filter { it.path !in paths }).change().selection)

    private fun nodes(input: DossierInput): List<DossierNode> {
        fun all(node: DossierNode): List<DossierNode> = listOf(node) + node.children.flatMap(::all)
        return docs.dossierOutline(input).parts.flatMap(::all)
    }
    private fun node(input: DossierInput, id: String) = nodes(input).first { it.id == id }
    private fun new(input: DossierInput) = nodes(input).filter { it.new }.map { it.title }
    private fun state(input: DossierInput) = nodes(input).associate { it.id to it.checked }
    private fun parts(input: DossierInput) = docs.dossierOutline(input).parts.map { it.id }

    // ---- the new mark ------------------------------------------------------------------------

    @Test
    fun anElementIsNewUntilSomeoneActsOnItOrOnWhatIsAboveIt() {
        val more = all.adding("a.zdl", "event One { a String }\nevent Two { a String }")
        assertEquals(listOf("One", "Two"), new(more))
        assertEquals(listOf("One", "Two"), new(more.check("a.zdl#events.Told", true).check("b.zdl", false).check("v.md", false).full("b.zdl", true).stakeholders()))
        val one = more.check("a.zdl#events.One", true)
        assertEquals(listOf("Two"), new(one))
        assertTrue(node(one, "a.zdl#events.One").checked)
        assertFalse(node(one, "a.zdl#events.Two").checked)
        for (above in listOf(more.check("a.zdl#events", false), more.check("a.zdl", true), more.full("a.zdl", true))) assertEquals(emptyList(), new(above))
    }

    @Test
    fun savingClearsTheNewMark() {
        val more = all.adding("a.zdl", "event One { a String }").check("b.zdl", false)
        assertContains(more.selection.toJson(), "\"new\": true")
        val saved = more.selection.saved()
        assertFalse("\"new\"" in saved.toJson())
        assertEquals(emptyList(), new(more.copy(selection = saved)))
        assertEquals(state(more), state(more.copy(selection = saved)))
        assertEquals(saved.items, docs.dossierOutline(more).items())
    }

    @Test
    fun aNewElementOfAFullBlueprintIsCheckedAndStaysNew() {
        val more = all.full("a.zdl", true).adding("a.zdl", "event One { a String }").check("b.zdl", false)
        assertEquals(listOf("One"), new(more))
        assertTrue(node(more, "a.zdl#events.One").checked)
    }

    @Test
    fun aTermUncheckedByHandStaysSoBesideNewElements() {
        val more = all.full("a.zdl", true).adding("a.zdl", "@aggregate entity Extra { a String }")
        assertTrue(node(more, "term:a.zdl#aggregates.Extra").checked)
        val without = more.check("term:a.zdl#aggregates.Extra", false).check("b.zdl", false)
        assertFalse(node(without, "term:a.zdl#aggregates.Extra").checked)
    }

    // ---- the presets -------------------------------------------------------------------------

    @Test
    fun whatWasSetByHandSurvivesAnotherPresetAndBack() {
        val steps = nodes(all).first { it.id.endsWith("steps") }
        val sequence = nodes(all).first { it.id.endsWith("happyPath") }
        assertEquals(listOf(false, true), listOf(steps.checked, sequence.checked))
        // Both are as the other preset has them.
        val byHand = all.check(steps.id, true).check(sequence.id, false).check("a.zdl", false).check("adrs", false)
        val there = byHand.stakeholders()
        assertEquals(state(byHand), state(there.backToArchitects()))
        assertEquals(state(byHand), state(there.backToArchitects().stakeholders().backToArchitects()))
        assertEquals(state(all), state(all.stakeholders().backToArchitects()))
        assertFalse(node(all.stakeholders(), "b.zdl").checked)
    }

    @Test
    fun whatAFullBlueprintCheckedStaysWhenItIsNoLongerFull() {
        val off = all.full("a.zdl", true).full("a.zdl", false)
        assertTrue(node(off.stakeholders().backToArchitects(), "a.zdl#events.Told").checked)
    }

    @Test
    fun anOrderMadeByHandSurvivesAnotherPresetAndBack() {
        fun DossierInput.order(change: (List<DossierItem>) -> List<DossierItem>) = with(selection.copy(items = change(selection.items!!)))
        assertEquals(listOf("useCases", "glossary", "flows", "lifecycles", "blueprints", "adrs"), parts(all.stakeholders()))
        assertEquals(parts(all), parts(all.stakeholders().backToArchitects()))
        // Also when it is the order of the other preset.
        val same = all.order { items -> parts(all.stakeholders()).mapNotNull { id -> items.firstOrNull { it.id == id } } }
        for (byHand in listOf(same, all.order { it.reversed() })) {
            assertEquals(parts(byHand), parts(byHand.stakeholders()) - "lifecycles")
            assertTrue(node(byHand.stakeholders(), "lifecycles").checked)
            assertEquals(parts(byHand), parts(byHand.stakeholders().backToArchitects()))
        }
        val inside = all.order { items -> items.map { part -> if (part.id == "blueprints") part.copy(items = part.items.reversed().map { it.copy(items = it.items.reversed()) }) else part } }
        fun order(input: DossierInput) = docs.dossierOutline(input).parts.first { it.id == "blueprints" }.children.map { b -> b.id to b.children.map { it.id } }
        assertEquals(order(inside), order(inside.stakeholders().backToArchitects()))
        assertEquals("b.zdl", order(inside.stakeholders()).first().first)
    }

    /** spec:flows/dossier#dos-r33 */
    @Test
    fun theLifecyclesThatArchitectsHadInTheirFileAreLeftOutInSilence() {
        val old = all.with(all.selection.copy(items = all.selection.items!! + DossierItem("lifecycles", true, items = listOf(DossierItem("lifecycle:a.zdl#A", true)))))
        assertEquals(parts(all), parts(old))
        assertEquals(docs.dossierOutline(all).problems, docs.dossierOutline(old).problems)
        assertEquals(parts(all.stakeholders()), parts(old.stakeholders()))
    }

    @Test
    fun aClientThatDoesNotSendTheMarksKeepsWhatDiffersFromThePreset() {
        val byHand = all.check("a.zdl#events.Told", true).let { it.copy(selection = it.selection.copy(items = it.selection.items!!.map(::plain))) }
        assertTrue(node(byHand.stakeholders().backToArchitects(), "a.zdl#events.Told").checked)
    }
    private fun plain(item: DossierItem): DossierItem = DossierItem(item.id, item.checked, item.full, item.items.map(::plain))

    // ---- the glossary ------------------------------------------------------------------------

    @Test
    fun aWordThatTheModelsGainStaysAsItWas() {
        val words = DocsSource(SourceKind.GLOSSARY, "GLOSSARY.md", "## Business\n| Identifier | Term | Definition |\n|--|--|--|\n| Basket | Basket | b |\n| Refund | Refund | r |\n")
        val saved = architects(useCase("v.md", "[s](a.zdl#S.stop)"), alpha, words).check("term:word:Refund", false)
        val gained = saved.adding("a.zdl", "@aggregate entity Basket { a String }\n@aggregate entity Refund { a String }")
        val terms = nodes(gained).filter { it.kind == DossierNodeKind.TERM && (it.title == "Basket" || it.title == "Refund") }
        assertEquals(listOf("Basket" to true, "Refund" to false), terms.map { it.title to it.checked })
        assertTrue(terms.none { it.new })
        assertEquals(emptyList(), docs.dossierOutline(gained).problems)
        assertContains(docs.dossier(gained).content, "| b |")
        val later = gained.check("a.zdl#events.Told", true).check("v.md", false).stakeholders()
        assertEquals(listOf(true, false), terms.map { node(later, it.id).checked })
    }

    // ---- what is done while a file is absent -------------------------------------------------

    @Test
    fun aFullBlueprintChangedWhileItIsAbsentHolds() {
        val more = "event Later { a String }"
        val off = all.full("a.zdl", true).without("a.zdl") { full("a.zdl", false) }
        assertFalse(node(off, "a.zdl").full)
        assertFalse(node(off.adding("a.zdl", more), "a.zdl#events.Later").checked)
        val on = all.without("a.zdl") { full("a.zdl", true) }
        assertEquals(state(all.full("a.zdl", true)), state(on))
        assertTrue(node(on.adding("a.zdl", more), "a.zdl#events.Later").checked)
        // A file that is there but broken has lost only some elements.
        val broken = all.copy(sources = all.sources.map { if (it.path == "a.zdl") it.copy(content = it.content.substringBefore("event Told")) else it })
        assertTrue(node(all.copy(selection = broken.full("a.zdl", true).selection), "a.zdl#events.Told").checked)
    }

    @Test
    fun whatStaysOfAFullBlueprintIsSetByHandAlsoWithAnAbsentFile() {
        // A client that does not send the marks.
        val full = all.full("a.zdl", true).let { it.copy(selection = it.selection.copy(items = it.selection.items!!.map(::plain))) }
        val off = full.full("a.zdl", false)
        assertTrue(node(off, "a.zdl#events.Told").byHand)
        assertFalse(node(off, "a.zdl#events.Done").byHand)
        assertTrue(node(off.without("b.zdl") { stakeholders() }.backToArchitects(), "a.zdl#events.Told").checked)
        assertTrue(node(full.without("a.zdl") { full("a.zdl", false) }.without("b.zdl") { stakeholders() }.backToArchitects(), "a.zdl#events.Told").checked)
    }

    @Test
    fun aUseCaseKeepsWhatWasSetByHandWhenItIsAlreadySo() {
        val byHand = all.check("v.md", false).check("a.zdl#commands.S.stop", true)
        assertTrue(node(byHand.check("v.md", true), "a.zdl#commands.S.stop").byHand)
    }

    @Test
    fun theTermsFollowWhatWasDoneWhileTheirAggregateWasAbsent() {
        val term = "term:a.zdl#aggregates.Order"
        val off = all.without("a.zdl") { check("a.zdl#aggregates.Order", false) }
        assertFalse(node(off, "a.zdl#aggregates.Order").checked)
        assertFalse(node(off, term).checked)
        for (none in listOf(all.check("a.zdl#aggregates.Order", false), all.check("a.zdl", false))) {
            assertFalse(node(none, term).checked)
            assertTrue(node(none.without("a.zdl") { full("a.zdl", true) }, term).checked)
        }
        assertFalse(node(all.without("a.zdl") { check("a.zdl", false) }, term).checked)
        // Only the aggregate is absent.
        val none = all.check("a.zdl#aggregates.Order", false)
        val cut = none.copy(sources = none.sources.map { if (it.path == "a.zdl") it.copy(content = it.content.replace("@aggregate entity Order", "entity Older")) else it })
        val on = none.copy(selection = cut.full("a.zdl", true).selection)
        assertTrue(node(on, "a.zdl#aggregates.Order").checked)
        assertTrue(node(on, term).checked)
        // One that is unchecked by hand inside a full blueprint stays so.
        val inside = all.full("a.zdl", true).without("a.zdl") { check("a.zdl#aggregates.Order", false) }
        assertFalse(node(inside, "a.zdl#aggregates.Order").checked)
    }

    @Test
    fun aUseCaseChangedWhileAFileIsAbsentHolds() {
        val byHand = all.check("a.zdl#events.Told", true).check("b.zdl#events.Paid", false)
        for (absent in listOf("u.md", "f.zfl", "a.zdl", "b.zdl")) {
            val off = byHand.without(absent) { check("u.md", false) }
            assertFalse(node(off, "u.md").checked, absent)
            assertFalse(node(off, "b.zdl#commands.P.pay").checked, absent)
            assertFalse(node(off, "a.zdl#commands.S.run").checked, absent)
            assertTrue(node(off, "a.zdl#commands.S.stop").checked, absent)
            assertTrue(node(off, "a.zdl#events.Told").checked, absent)
            val on = byHand.check("u.md", false).without(absent) { check("u.md", true) }
            assertTrue(node(on, "b.zdl#commands.P.pay").checked, absent)
            assertTrue(node(on, "a.zdl#commands.S.run").checked, absent)
        }
    }

    @Test
    fun anotherPresetTreatsWhatIsAbsentAsTheRest() {
        val byHand = all.check("a.zdl#events.Told", true).check("a.zdl#commands.S.run", false)
        for (absent in listOf("u.md", "v.md", "f.zfl", "a.zdl", "b.zdl")) {
            val there = byHand.without(absent) { stakeholders() }
            assertEquals(state(byHand.stakeholders()), state(there), absent)
            assertEquals(state(byHand), state(there.without(absent) { backToArchitects() }), absent)
        }
    }
}
