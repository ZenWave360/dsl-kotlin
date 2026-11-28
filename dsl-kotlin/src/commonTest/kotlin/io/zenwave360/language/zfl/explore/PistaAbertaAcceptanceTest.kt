package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zfl.explore.AcceptanceFixtures.explore
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.medianOf5
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.findings
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.load
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.pistaFlows
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * spec:dsl-kotlin/flow-explorer#fx-ac4 and fx-ac6 on Pista Aberta: the six flows against the ZDLs of its models, which have no `view`
 * and no ZFL-X timer (`implicitView`, spec:dsl-kotlin/flow-explorer#fx-t6). Fixtures: `src/commonTest/resources/explore/pista-aberta`.
 */
class PistaAbertaAcceptanceTest {

    @Test
    fun theSixFlowsRunWithImplicitMembersUnderEveryRowChainingAndNeverCrash() {
        pistaFlows.forEach { name ->
            val loaded = load("pista-aberta", "$name.zfl")
            // book-slot-flow has one semantic error of its own (line 46: bookSlot handles SlotOccupied, which occupySeats does not declare); the explorer runs on what resolved
            assertEquals(if (name == "book-slot-flow") 1 else 0, loaded.errors.size, "$name ${loaded.errors}")
            RowChaining.entries.forEach { chaining ->
                val exploration = explore(loaded, Semantics(rowChaining = chaining))
                assertTrue(exploration.starts.isNotEmpty(), name)
                assertEquals(null, exploration.view, name)
                assertTrue(exploration.notes.any { it.startsWith("No view") }, name)
                assertTrue(exploration.toJson().isNotEmpty(), name)
                exploration.starts.forEach { assertTrue(it.states.isNotEmpty(), "$name ${it.start}") }
            }
        }
    }

    @Test
    fun theAccountErasureFlowIsOkAndBlockSlotsHasFindingsToTriage() {
        assertEquals(ZflExplorationResult.OK, explore(load("pista-aberta", "account-erasure-flow.zfl")).result)
        assertTrue(findings(explore(load("pista-aberta", "block-slots-flow.zfl"))).isNotEmpty())
    }

    @Test
    fun theFreeTimeTextsOfPistaAbertaAreNotTimers() {
        // FX-G12: no `@time` text of Pista Aberta reads `... after E`, so its timed starts are plain starts
        pistaFlows.forEach { name ->
            assertTrue(explore(load("pista-aberta", "$name.zfl")).starts.none { start -> start.steps.any { it.kind == ZflStepKind.TIMER } }, name)
        }
    }

    @Test
    fun everyPistaAbertaFlowExploresInUnderOneSecond() {
        val loaded = pistaFlows.map { it to load("pista-aberta", "$it.zfl") }
        // the first exploration of a process loads and warms the explorer (classes, JIT)
        explore(loaded.first().second)
        loaded.forEach { (name, flow) ->
            val time = medianOf5 { explore(flow) }
            assertTrue(time.inWholeMilliseconds < 1000, "$name explored in $time")
        }
    }
}
