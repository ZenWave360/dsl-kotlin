package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.walk.ZflFlowWalk
import io.zenwave360.language.zfl.walk.ZflLifecycleWalker
import io.zenwave360.language.zfl.walk.ZflWalkCheck
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * spec:dsl-kotlin/command-outcomes#co-r9: an event
 * is emitted only from a state that an `@success` or `@failure` with it holds, in the explorer and in the walk.
 */
class ZflOneTransitionPerCallTest {

    private fun walk(zfl: String, zdl: String): ZflFlowWalk = ZflLifecycleWalker().walk(ExplorerFixtures.parse(zfl), mapOf("Shop" to ZdlParser().parseModel(zdl)))!!

    /** The states of [member] at rest in the walks, by the event of their end. */
    private fun ZflFlowWalk.ends(member: String): Set<Pair<String?, String>> =
        variants.flatMap { variant -> variant.walks.flatMap { walk -> walk.atRest.getValue(member).map { variant.endEvent to it } } }.toSet()

    private fun ZflStartExploration.ends(member: String): Set<Pair<String?, String>> = atRest.flatMap { rest -> rest.ends.ifEmpty { listOf(null) }.map { it to rest.members.getValue(member) } }.toSet()

    private val cancelled = "@success(from: CREATED, to: CANCELLED, events: OrderCancelled)"
    private val returned = "@success(from: SHIPPED, to: RETURN_REQUESTED, events: ReturnRequested)"

    private fun orderZdl(initial: String, outcomes: String = "$cancelled\n$returned", signature: String = "Order") = """
        @aggregate
        @lifecycle(field: status, initial: $initial)
        entity Order { orderId String required unique  status OrderStatus }
        enum OrderStatus { CREATED, SHIPPED, CANCELLED, RETURN_REQUESTED }
        input OrderInput { orderId String }
        output NotPossible { reason String }
        event OrderCancelled { orderId String }
        event ReturnRequested { orderId String }
        service OrderService for (Order) {
            $outcomes
            @transition(from: [CREATED, SHIPPED], to: [CANCELLED, RETURN_REQUESTED])
            cancelOrder(OrderInput) $signature withEvents [OrderCancelled | ReturnRequested]
        }
    """

    private fun orderFlow(when_: String, blocks: String = "", ends: List<String> = listOf("OrderCancelled", "ReturnRequested")) = """
        systems { Shop { service OrderService { commands: cancelOrder } } }
        flow OrderFlow {
            view OrderView by Order.orderId { Order }
            start Cancel { orderId String }
            $when_
            $blocks
            end { ${ends.joinToString("\n") { "end$it: $it" }} }
        }
    """

    private val asked = "when Cancel do cancelOrder {\nservice Shop.OrderService\nemits OrderCancelled\nemits ReturnRequested\n}"

    /** A command with no lifecycle that calls cancelOrder by [name] and goes on with what it answers. */
    private fun calling(name: String, block: String) = orderFlow(
        "when Cancel do support {\ncall $name\non OrderCancelled emits Cancelled\non ReturnRequested emits Returned\n}", block, listOf("Cancelled", "Returned"),
    )

    private val callForms = mapOf(
        "qualified" to calling("Shop.OrderService.cancelOrder", ""),
        "declared" to calling("cancelOrder", "do cancelOrder {\nservice Shop.OrderService\nresponse OrderCancelled\nresponse ReturnRequested\n}"),
    )

    @Test
    fun eachStateHasOnlyTheEventAndTheTargetOfItsOutcome() {
        mapOf("CREATED" to ("OrderCancelled" to "CANCELLED"), "SHIPPED" to ("ReturnRequested" to "RETURN_REQUESTED")).forEach { (initial, end) ->
            val zdl = orderZdl(initial)
            val start = ExplorerFixtures.explore(orderFlow(asked), zdl = zdl).starts.single()
            assertEquals(setOf<Pair<String?, String>>(end), start.ends("Order"), "from $initial")
            assertEquals(emptyList(), start.steps.flatMap { it.found }, "from $initial")
            assertEquals(setOf<Pair<String?, String>>(end), walk(orderFlow(asked), zdl).ends("Order"), "walk from $initial")
            val answered = (if (initial == "CREATED") "Cancelled" else "Returned") to end.second
            callForms.forEach { (form, zfl) ->
                assertEquals(setOf<Pair<String?, String>>(answered), ExplorerFixtures.explore(zfl, zdl = zdl).starts.single().ends("Order"), "$form from $initial")
                assertEquals(setOf<Pair<String?, String>>(answered), walk(zfl, zdl).ends("Order"), "walk of $form from $initial")
            }
        }
    }

    @Test
    fun anOutcomeWithNoFromHoldsForEveryFromOfTheRowsAndAnEventOfNoOutcomePicksAsBefore() {
        val everywhere = orderZdl("SHIPPED", "@success(to: CANCELLED, events: OrderCancelled)\n$returned")
        val both = setOf<Pair<String?, String>>("OrderCancelled" to "CANCELLED", "ReturnRequested" to "RETURN_REQUESTED")
        assertEquals(both, ExplorerFixtures.explore(orderFlow(asked), zdl = everywhere).starts.single().ends("Order"))
        assertEquals(both, walk(orderFlow(asked), everywhere).ends("Order"))
        // no outcome says when OrderCancelled is emitted
        val untold = orderZdl("SHIPPED", returned)
        assertEquals(both, ExplorerFixtures.explore(orderFlow(asked), zdl = untold).starts.single().ends("Order"))
        assertEquals(both, walk(orderFlow(asked), untold).ends("Order"))
    }

    @Test
    fun withNoBranchLeftTheCommandDoesNothingAndE5NamesTheState() {
        val onlyReturns = orderFlow("when Cancel do cancelOrder {\nservice Shop.OrderService\nemits ReturnRequested\n}", ends = listOf("ReturnRequested"))
        val nothing = setOf<Pair<String?, String>>(null to "CREATED")
        val start = ExplorerFixtures.explore(onlyReturns, zdl = orderZdl("CREATED"), enabled = setOf("E5")).starts.single()
        assertEquals(nothing, start.ends("Order"))
        assertTrue(start.steps.none { "ReturnRequested" in it.emits })
        val found = start.findings.filter { it.check == "E5" }
        assertEquals(1, found.size, "${start.findings}")
        assertTrue("CREATED" in found.single().message && "ReturnRequested" in found.single().message, found.single().message)
        val walk = walk(onlyReturns, orderZdl("CREATED"))
        assertEquals(setOf("CREATED"), walk.ends("Order").map { it.second }.toSet())
        assertEquals(listOf(listOf("CREATED")), walk.findings.filter { it.check == ZflWalkCheck.COMMAND_IN_WRONG_STATE }.map { it.states })

        // a rejection declared for the state is what the command does there: no E5 (spec:dsl-kotlin/command-outcomes#co-r10)
        val rejecting = orderZdl("CREATED", "@failure(from: CREATED, error: NotPossible)\n$returned", "Order | NotPossible")
        val rejected = ExplorerFixtures.explore(onlyReturns, zdl = rejecting, enabled = setOf("E5")).starts.single()
        assertEquals(nothing, rejected.ends("Order"))
        assertTrue(rejected.findings.none { it.check == "E5" }, "${rejected.findings}")
        assertTrue(rejected.steps.any { step -> step.assumed.any { it.startsWith("rejected: cancelOrder") } })
        assertTrue(walk(onlyReturns, rejecting).findings.none { it.check == ZflWalkCheck.COMMAND_IN_WRONG_STATE })
    }

    @Test
    fun aCallWithNoAnswerLeftDoesNothingInBothForms() {
        fun only(name: String, block: String, on: String = "on ReturnRequested emits Returned\n") =
            orderFlow("when Cancel do support {\ncall $name\n${on}emits Asked\n}", block, listOfNotNull("Returned".takeIf { on.isNotEmpty() }, "Asked"))
        // the only outcome with an event is of SHIPPED: from CREATED the call does nothing and its caller goes on
        val zdl = orderZdl("CREATED", returned).replace("withEvents [OrderCancelled | ReturnRequested]", "withEvents ReturnRequested")
        mapOf(
            "qualified" to only("Shop.OrderService.cancelOrder", ""),
            "declared" to only("cancelOrder", "do cancelOrder {\nservice Shop.OrderService\nresponse ReturnRequested\n}"),
            "qualified, not heard" to only("Shop.OrderService.cancelOrder", "", on = ""),
            "declared, not heard" to only("cancelOrder", "do cancelOrder {\nservice Shop.OrderService\nresponse ReturnRequested\n}", on = ""),
        ).forEach { (form, zfl) ->
            val start = ExplorerFixtures.explore(zfl, zdl = zdl, enabled = setOf("E5")).starts.single()
            assertEquals(setOf<Pair<String?, String>>("Asked" to "CREATED"), start.ends("Order"), form)
            // the walk is given the steps of a variant: the one that hears the answer is there, and says so
            assertEquals(setOf("CREATED"), walk(zfl, zdl).ends("Order").map { it.second }.toSet(), "walk of $form")
            assertTrue(walk(zfl, zdl).findings.any { it.check == ZflWalkCheck.COMMAND_IN_WRONG_STATE && it.states == listOf("CREATED") }, "walk of $form")
            assertEquals(listOf("E5"), start.findings.map { it.check }.filter { it == "E5" }, form)
        }
    }

    @Test
    fun theInstancesOfAMemberMoveOnlyByAnOutcomeOfTheirState() {
        val zdl = """
            @aggregate
            @lifecycle(field: status, initial: CREATED)
            entity Parcel { orderId String required  status ParcelStatus }
            enum ParcelStatus { CREATED, SHIPPED, CANCELLED, RETURNED }
            input ParcelInput { orderId String }
            event ParcelCancelled { orderId String }
            event ParcelReturned { orderId String }
            service ParcelService for (Parcel) {
                @transition(to: CREATED) pack(ParcelInput) Parcel
                @transition(to: SHIPPED) send(ParcelInput) Parcel
                @success(from: CREATED, to: CANCELLED, events: ParcelCancelled)
                @success(from: SHIPPED, to: RETURNED, events: ParcelReturned)
                @transition(from: [CREATED, SHIPPED], to: [CANCELLED, RETURNED])
                undo(ParcelInput) Parcel withEvents [ParcelCancelled | ParcelReturned]
            }
        """
        fun flow(first: String, undo: String, block: String) = """
            systems { Shop { service ParcelService { commands: pack, send, undo } } }
            flow ParcelFlow {
                view ParcelView by Parcel.orderId { Parcel[].orderId }
                start Go { orderId String }
                when Go do prepare {
                    $first
                    emits Prepared
                }
                do pack { service Shop.ParcelService
                    response Parcel }
                do send { service Shop.ParcelService
                    response Parcel }
                when Prepared do regret {
                    call $undo
                    on ParcelCancelled emits Cancelled
                    on ParcelReturned emits Returned
                }
                $block
                end { cancelled: Cancelled
                    returned: Returned }
            }
        """
        val block = "do undo { service Shop.ParcelService\nresponse ParcelCancelled\nresponse ParcelReturned }"
        mapOf(
            "call pack\ncall send" to setOf("Cancelled" to listOf("CANCELLED", "SHIPPED"), "Returned" to listOf("CREATED", "RETURNED")),
            "call pack\ncall pack" to setOf("Cancelled" to listOf("CANCELLED", "CANCELLED")),
        ).forEach { (first, expected) ->
            // one call of pack or send is dropped from the flow when nothing calls it
            fun used(zfl: String) = if ("call send" in first) zfl else zfl.replace(Regex("""do send \{ service Shop.ParcelService\s+response Parcel }"""), "")
            mapOf("qualified" to used(flow(first, "Shop.ParcelService.undo", "")), "declared" to used(flow(first, "undo", block))).forEach { (form, zfl) ->
                val start = ExplorerFixtures.explore(zfl, zdl = zdl).starts.single()
                assertEquals(expected, start.atRest.map { it.ends.single() to it.memberStates.getValue("Parcel").sorted() }.toSet(), "$form $first")
                val walked = ZflLifecycleWalker().walk(ExplorerFixtures.parse(zfl), mapOf("Shop" to ZdlParser().parseModel(zdl)))!!
                // the walk gives each state once
                assertEquals(expected.map { (end, states) -> end to states.distinct() }.toSet(), walked.variants.flatMap { variant -> variant.walks.map { variant.endEvent!! to it.atRest.getValue("Parcel").sorted() } }.toSet(), "walk of $form $first")
                assertTrue(walked.findings.none { it.check == ZflWalkCheck.COMMAND_IN_WRONG_STATE }, "$form $first ${walked.findings.map { it.message }}")
            }
        }
    }
}
