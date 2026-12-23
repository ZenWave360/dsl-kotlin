package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zfl.explore.AcceptanceFixtures.arcadiaZdls
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.describe
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.explore
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.findings
import io.zenwave360.language.zfl.explore.AcceptanceFixtures.load
import kotlin.test.Test
import kotlin.test.assertEquals

/** spec:dsl-kotlin/flow-explorer#fx-ac7: Arcadia migrated to `noop` and `call … returns` (fixtures: `arcadia/noop`, README there). */
class ArcadiaNoopAcceptanceTest {

    @Test
    fun theMigratedFlowHasNoStuckNorWrongEndAndCancelsNoFulfillmentThatDoesNotExist() {
        val loaded = load("arcadia/noop", "place-order-flow.experimental.zfl", arcadiaZdls)
        assertEquals(emptyList(), loaded.errors)
        // its payments model saves AUTHORIZATION_REQUESTED on the way, in the same call: the rows run in steps (spec:dsl-kotlin/flow-explorer#fx-g9)
        val exploration = explore(loaded, Semantics(rowChaining = RowChaining.STEPS))
        val start = exploration.starts.single { it.start == "StartOrderCheckout" }
        assertEquals(emptyList(), start.incomplete)
        assertEquals(emptyList(), start.findings.filter { it.check == "E1" || it.check == "E3" }.map(::describe))
        val cancels = start.steps.filter { it.command == "cancelFulfillment" }
        assertEquals(true, cancels.any { it.noop != null })
        assertEquals(emptyList(), cancels.flatMap { it.found }.filter { it.check == "E8" })
        // triaged by hand: events nobody listens to on purpose, and a state no command of the flow reaches
        assertEquals(setOf("E6", "E7"), findings(exploration).map { it.check }.toSet())
    }
}
