package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.explore.ExplorerFixtures.explore
import io.zenwave360.language.zfl.explore.ExplorerFixtures.flow
import io.zenwave360.language.zfl.explore.ExplorerFixtures.happy
import io.zenwave360.language.zfl.explore.ExplorerFixtures.happyEnd
import io.zenwave360.language.zfl.explore.ExplorerFixtures.parse
import io.zenwave360.language.zfl.explore.ExplorerFixtures.shopZdl
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** spec:dsl-kotlin/flow-explorer#fx-r8: the interface of a data extension, keyed by the hash of the `rules` text, with no implementation. */
class DataExtensionTest {

    private fun withRules(text: String) = flow(happy, happyEnd, extra = "rules {\n $text\n }")

    private fun extension(hash: String) = object : DataExtension {
        override val rulesHash = hash
        override fun init(): DataState = mapOf("available" to "1")
        override fun guard(command: String, data: DataState) = data["available"] != "0"
        override fun effect(command: String, outcome: String?, data: DataState) = if (command == "placeOrder") data + ("available" to "0") else data
        override val invariants = listOf(object : DataInvariant {
            override val name = "available >= 0"
            override fun holds(control: Map<String, String>, data: DataState) = (data["available"]?.toInt() ?: 0) >= 0
        })
    }

    @Test
    fun theHashIsTheSameForTheSameRulesAndChangesWithTheirText() {
        val a = parse(withRules("available \"never below zero\""))
        val again = parse(withRules("available \"never below zero\""))
        val b = parse(withRules("available \"always above zero\""))
        assertEquals(ZflRulesHash.of(a), ZflRulesHash.of(again))
        assertNotEquals(ZflRulesHash.of(a), ZflRulesHash.of(b))
        assertEquals(16, ZflRulesHash.of(a).length)
        assertTrue(a.rules.isNotEmpty())
    }

    @Test
    fun theHashIsFixedSoAnExtensionWrittenLaterKeepsMatching() {
        // 64-bit FNV-1a of the empty text is its offset basis
        assertEquals("cbf29ce484222325", ZflRulesHash.of(""))
        assertEquals("af63dc4c8601ec8c", ZflRulesHash.of("a"))
        assertEquals(ZflRulesHash.of(""), ZflRulesHash.of(parse(flow(happy, happyEnd))))
    }

    @Test
    fun anExtensionWhoseHashDoesNotMatchIsIgnoredAndTheRunSaysSo() {
        val zfl = withRules("available \"never below zero\"")
        val explorer = ZflFlowExplorer(dataExtension = extension("0000000000000000"))
        val exploration = explorer.explore(parse(zfl), mapOf("Shop" to ZdlParser().parseModel(shopZdl)))
        assertTrue(exploration.notes.any { it.startsWith("Data extension ignored") && "0000000000000000" in it }, exploration.notes.toString())
        assertEquals(explore(zfl).starts.map { it.states.size }, exploration.starts.map { it.states.size })
    }

    @Test
    fun aMatchingExtensionIsNotAppliedByThisVersionAndTheRunSaysSo() {
        val zfl = withRules("available \"never below zero\"")
        val parsed = parse(zfl)
        val exploration = ZflFlowExplorer(dataExtension = extension(ZflRulesHash.of(parsed))).explore(parsed, mapOf("Shop" to ZdlParser().parseModel(shopZdl)))
        assertTrue(exploration.notes.any { it.startsWith("Data extension for rules") && "not applied" in it }, exploration.notes.toString())
    }

    @Test
    fun withoutAnExtensionTheRunSaysNothingAboutIt() {
        assertTrue(explore(flow(happy, happyEnd)).notes.none { "Data extension" in it })
    }
}
