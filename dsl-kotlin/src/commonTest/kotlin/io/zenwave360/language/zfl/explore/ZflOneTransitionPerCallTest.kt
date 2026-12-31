package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.walk.ZflFlowWalk
import io.zenwave360.language.zfl.walk.ZflLifecycleWalker
import io.zenwave360.language.zfl.walk.ZflWalkCheck
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * spec:dsl-kotlin/flow-explorer#fx-g9, spec:dsl-kotlin/command-outcomes#co-r9: a call of a command takes one `@transition` row, and an event
 * is emitted only from a state that an `@success` or `@failure` with it holds, in the explorer and in the walk.
 */
class ZflOneTransitionPerCallTest {

    private fun paymentZdl(outcomes: String = "") = """
        @aggregate
        @lifecycle(field: status, initial: REQUESTED)
        entity Payment { orderId String required unique  status PaymentStatus }
        enum PaymentStatus { REQUESTED, AUTHORIZED, DECLINED }
        input OrderInput { orderId String }
        event PaymentAuthorized { orderId String }
        event PaymentDeclined { orderId String }
        service PaymentService for (Payment) {
            $outcomes
            @transition(to: REQUESTED)
            @transition(from: REQUESTED, to: [AUTHORIZED, DECLINED])
            authorizePayment(OrderInput) Payment withEvents [PaymentAuthorized | PaymentDeclined]
        }
    """

    private fun paymentFlow(lines: String, end: String) = """
        systems { Shop { service PaymentService { commands: authorizePayment } } }
        flow PaymentFlow {
            view PaymentView by Payment.orderId { Payment }
            start OrderCreated { orderId String }
            when OrderCreated do authorizePayment {
                service Shop.PaymentService
                $lines
            }
            end { $end }
        }
    """

    private fun walk(zfl: String, zdl: String): ZflFlowWalk = ZflLifecycleWalker().walk(ExplorerFixtures.parse(zfl), mapOf("Shop" to ZdlParser().parseModel(zdl)))!!

    /** The states of [member] at rest in the walks, by the event of their end. */
    private fun ZflFlowWalk.ends(member: String): Set<Pair<String?, String>> =
        variants.flatMap { variant -> variant.walks.flatMap { walk -> walk.atRest.getValue(member).map { variant.endEvent to it } } }.toSet()

    private fun ZflStartExploration.ends(member: String): Set<Pair<String?, String>> = atRest.flatMap { rest -> rest.ends.ifEmpty { listOf(null) }.map { it to rest.members.getValue(member) } }.toSet()

    @Test
    fun aCommandWithACreatingRowAndOneAfterItTakesTheFirstOnly() {
        val both = "emits PaymentAuthorized\nemits PaymentDeclined" to "authorized: PaymentAuthorized\ndeclined: PaymentDeclined"
        listOf(both, "emits PaymentAuthorized" to "authorized: PaymentAuthorized", "emits PaymentSent" to "sent: PaymentSent").forEach { (lines, end) ->
            val zfl = paymentFlow(lines, end)
            val start = ExplorerFixtures.explore(zfl, zdl = paymentZdl()).starts.single()
            assertEquals(setOf("REQUESTED"), start.atRest.map { it.members["Payment"] }.toSet(), lines)
            assertEquals(setOf(ZflStepKind.DELIVERY), start.steps.map { it.kind }.toSet(), lines)
            assertTrue(start.states.all { it.continuations.isEmpty() }, lines)
            // the state the second row leads to is no state this call can name (spec:dsl-kotlin/flow-explorer#fx-r7)
            assertTrue(start.steps.none { step -> step.assumed.any { "namedByEvent" in it } }, lines)
            assertTrue(ExplorerFixtures.explore(zfl, zdl = paymentZdl(), enabled = setOf("E6")).findings.any { it.subject!!.startsWith("row:") && "REQUESTED" in it.message }, lines)
            val payment = walk(zfl, paymentZdl()).variants.flatMap { it.members }.filter { it.member == "Payment" }
            assertEquals(setOf(listOf("REQUESTED")), payment.map { it.atRest }.toSet(), "walk of $lines")
            assertEquals(setOf("none" to "REQUESTED"), payment.flatMap { it.transitions }.map { it.from to it.to }.toSet(), "walk of $lines")
        }
    }

    @Test
    fun theStepsOfAChainAreStillThereWhenAskedFor() {
        val zfl = paymentFlow("emits PaymentAuthorized", "authorized: PaymentAuthorized")
        val steps = ExplorerFixtures.explore(zfl, Semantics(rowChaining = RowChaining.STEPS), paymentZdl())
        assertEquals(setOf("AUTHORIZED"), steps.starts.single().atRest.map { it.members["Payment"] }.toSet())
        assertTrue(steps.starts.single().steps.any { it.kind == ZflStepKind.CONTINUATION })
        assertEquals(mapOf("rowChaining" to "steps"), steps.semantics)
        assertEquals(emptyMap(), ExplorerFixtures.explore(zfl, Semantics(rowChaining = RowChaining.ALTERNATIVES), paymentZdl()).semantics)
    }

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
    fun aPairThatTheOutcomesLeaveOutIsNoFindingAndIsNotExplored() {
        // spec:dsl-kotlin/command-outcomes#co-r6: the outcomes give each `from` and each `to` of the row, not every pair
        RowChaining.entries.forEach { chaining ->
            mapOf("CREATED" to ("OrderCancelled" to "CANCELLED"), "SHIPPED" to ("ReturnRequested" to "RETURN_REQUESTED")).forEach { (initial, end) ->
                val zdl = orderZdl(initial)
                assertEquals(emptyList(), ZdlParser().parseModel(zdl).getProblems().map { it["message"].toString() }.filterNot { "cannot be reached" in it })
                val start = ExplorerFixtures.explore(orderFlow(asked), Semantics(rowChaining = chaining), zdl).starts.single()
                assertEquals(setOf<Pair<String?, String>>(end), start.ends("Order"), "$chaining from $initial")
            }
        }
    }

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
    fun anOutcomeWithNoFromHoldsWhereItsRowAppliesAndAnEventOfNoOutcomePicksAsBefore() {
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
            fun used(zfl: String) = if ("call send" in first) zfl else zfl.replace(Regex("""do send \{ service Shop.ParcelService\s+response Parcel \}"""), "")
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

    @Test
    fun aFailureInTheMiddleOfAChainIsNotAnsweredByTheFirstRow() {
        // spec:dsl-kotlin/state-machines#fv-r4: the explorer and the walk take one row, and neither outcome is of it: the failure has another `from`,
        // and the success, with none, holds only where a row leads to AUTHORIZED (spec:dsl-kotlin/command-outcomes#co-r9)
        val zdl = paymentZdl("@success(to: AUTHORIZED, events: PaymentAuthorized)\n@failure(from: REQUESTED, to: DECLINED, events: PaymentDeclined)")
        val zfl = paymentFlow("emits PaymentAuthorized\nemits PaymentDeclined", "authorized: PaymentAuthorized\ndeclined: PaymentDeclined")
        val start = ExplorerFixtures.explore(zfl, zdl = zdl, enabled = setOf("E5")).starts.single()
        assertEquals(setOf<Pair<String?, String>>(null to "none"), start.ends("Payment"))
        assertEquals(setOf("E5"), start.findings.map { it.check }.toSet())
        assertEquals(setOf("none"), walk(zfl, zdl).ends("Payment").map { it.second }.toSet())
        // with the rows in steps the call goes through REQUESTED, where both are
        val steps = ExplorerFixtures.explore(zfl, Semantics(rowChaining = RowChaining.STEPS), zdl).starts.single()
        assertEquals(setOf<Pair<String?, String>>("PaymentAuthorized" to "AUTHORIZED", "PaymentDeclined" to "DECLINED"), steps.ends("Payment"))
    }

    private fun lineZdl(initial: String, outcomes: String, rows: String = "@transition(from: [A, B], to: [XDONE, YDONE, ZDONE])") = """
        @aggregate
        @lifecycle(field: status, initial: $initial)
        entity Order { orderId String required unique  status OrderStatus }
        enum OrderStatus { A, B, XDONE, YDONE, ZDONE, SHIPPED, PAID, FAILED, VOID_FAILED }
        input OrderInput { orderId String }
        service OrderService for (Order) {
            $outcomes
            $rows
            act(OrderInput) Order withEvents [E1 | E2]
        }
        event E1 { orderId String }
        event E2 { orderId String }
    """

    /** With [relayed], another command calls act and ends with what it emits. */
    private fun lineFlow(emits: String, relayed: Boolean) = """
        systems { Shop { service OrderService { commands: act } } }
        flow LineFlow {
            view LineView by Order.orderId { Order }
            start Made { orderId String }
            ${if (relayed) "when Made do outer { call act }\n            do act {" else "when Made do act {"}
                service Shop.OrderService
                emits $emits
            }
            end { ${emits.split(", ").joinToString("\n") { "end$it: $it" }} }
        }
    """

    /** The states of the order at rest, the same in the explorer and in the walk, whose variants have one event of the line each; with the E5 of the explorer. */
    private fun line(emits: String, zdl: String): Pair<Set<String>, List<String>> =
        listOf(false, true).map { line(emits, zdl, relayed = it) }.distinct().single()

    private fun line(emits: String, zdl: String, relayed: Boolean): Pair<Set<String>, List<String>> {
        val events = emits.split(", ")
        val start = ExplorerFixtures.explore(lineFlow(emits, relayed), zdl = zdl, enabled = setOf("E5")).starts.single()
        val found = start.findings.map { it.message }
        val states = start.atRest.map { it.members.getValue("Order") }.toSet()
        // the events of one line are emitted together, or none is (spec:dsl-kotlin/flow-explorer#fx-s4)
        assertEquals(setOf(if (found.isEmpty()) events.toSet() else emptySet()), start.atRest.map { it.ends.toSet() }.toSet(), emits)
        val walk = walk(lineFlow(emits, relayed), zdl)
        assertEquals(events.flatMap { event -> states.map { event to it } }.toSet<Pair<String?, String>>(), walk.ends("Order"), "walk of $emits")
        assertEquals(found.isEmpty(), walk.findings.none { it.check == ZflWalkCheck.COMMAND_IN_WRONG_STATE }, "${walk.findings.map { it.detail }}")
        return states to found
    }

    @Test
    fun theEventsOfOneLineAreEmittedTogetherWhereEachHasAnOutcome() {
        fun refused(state: String, events: String, from: String) = setOf(state) to listOf("act reached while Order is $state, where it cannot emit $events: only from $from")
        val first = "@success(from: A, to: XDONE, events: E1)"
        val both = "$first\n@success(from: A, to: YDONE, events: E2)"
        listOf("E1, E2", "E2, E1").forEach { emits ->
            assertEquals(refused("B", emits, "A"), line(emits, lineZdl("B", both)))
            // the call takes one row and one target: that of either outcome, and no other of the row
            assertEquals(setOf("XDONE", "YDONE") to emptyList(), line(emits, lineZdl("A", both)))
            // E1 of A and E2 of B: no state emits the two
            val each = "$first\n@success(from: B, to: YDONE, events: E2)"
            assertEquals(refused("A", "E2", "B"), line(emits, lineZdl("A", each)))
            assertEquals(refused("B", "E1", "A"), line(emits, lineZdl("B", each)))
            // no outcome holds E2: it follows E1
            assertEquals(refused("B", "E1", "A"), line(emits, lineZdl("B", first)))
            assertEquals(setOf("XDONE") to emptyList(), line(emits, lineZdl("A", first)))
            // one outcome holds the two
            val together = "@success(from: A, to: XDONE, events: [E1, E2])"
            assertEquals(refused("B", emits, "A"), line(emits, lineZdl("B", together)))
            assertEquals(setOf("XDONE") to emptyList(), line(emits, lineZdl("A", together)))
            // no outcome at all picks as before
            assertEquals(setOf("XDONE", "YDONE", "ZDONE") to emptyList(), line(emits, lineZdl("A", "")))
        }
    }

    @Test
    fun aStateOnlyAnotherRowLeadsToDoesNotHideTheOneAnotherEventNames() {
        // spec:dsl-kotlin/flow-explorer#fx-r7
        val rows = "@transition(from: A, to: XDONE)\n@transition(from: B, to: SHIPPED)"
        listOf("Paid, Shipped", "Shipped, Paid", "Paid").forEach { assertEquals(setOf("PAID") to emptyList(), line(it, lineZdl("A", "", rows)), it) }
        assertEquals(setOf("XDONE") to emptyList(), line("Shipped", lineZdl("A", "", rows)))
        // PaymentVoidFailed is VOID_FAILED, of the other row, and not FAILED
        assertEquals(setOf("XDONE") to emptyList(), line("PaymentVoidFailed", lineZdl("A", "", rows.replace("SHIPPED", "VOID_FAILED"))))
    }

    /** act on an order in [initial], by each form of a call whose caller answers with an event of its own; [brings] the order with `call … returns`. */
    private fun answered(zdl: String, answers: List<String>, on: List<String> = answers, brings: Boolean = false): Pair<Set<Pair<String?, String>>, List<String>> {
        val signals = on.joinToString("\n") { "on $it emits Heard$it" }
        fun flow(name: String, block: String) = """
            systems { Shop { service OrderService { commands: act } } }
            flow AnswerFlow {
                view AnswerView by Order.orderId { Order }
                start Made { orderId String }
                when Made do outer {
                    call $name${if (brings) " returns Order" else ""}
                    $signals
                    emits Done
                }
                $block
                end { done: Done
                    ${on.joinToString("\n") { "heard$it: Heard$it" }} }
            }
        """
        val declared = "do act { service Shop.OrderService\n${answers.joinToString("\n") { "response $it" }} }"
        return mapOf("qualified" to flow("Shop.OrderService.act", ""), "declared" to flow("act", declared)).map { (form, zfl) ->
            val start = ExplorerFixtures.explore(zfl, zdl = zdl, enabled = setOf("E5")).starts.single()
            val walked = walk(zfl, zdl).variants.filter { variant -> variant.walks.isNotEmpty() && variant.findings.none { it.check == ZflWalkCheck.COMMAND_IN_WRONG_STATE } }
                .flatMap { variant -> variant.walks.flatMap { walk -> walk.atRest.getValue("Order").map { variant.endEvent to it } } }.toSet()
            val found = start.findings.map { it.message.replace("Shop.OrderService.act", "act") }
            if (found.isEmpty()) assertEquals(start.ends("Order"), walked, "walk of $form")
            // the variants that hear nothing are the ones the walk can take where the call does nothing
            else assertTrue(start.ends("Order").containsAll(walked), "walk of $form $walked")
            start.ends("Order") to found
        }.distinct().also { assertEquals(1, it.size, "$it") }.single()
    }

    private val chainRows = "@transition(to: A)\n@transition(from: A, to: XDONE)"

    @Test
    fun anOutcomeWithNoFromHoldsOnlyWhereTheRowThatAppliesLeadsToIts() {
        // spec:dsl-kotlin/command-outcomes#co-r9: XDONE is of A and YDONE of B
        val apart = "@transition(from: A, to: XDONE)\n@transition(from: B, to: YDONE)"
        val each = "@success(to: XDONE, events: E1)\n@success(to: YDONE, events: E2)"
        fun only(state: String, event: String, from: String) = setOf(state) to listOf("act reached while Order is $state, where it cannot emit $event: only from $from")
        assertEquals(setOf("XDONE") to emptyList(), line("E1", lineZdl("A", each, apart)))
        assertEquals(only("A", "E2", "B"), line("E2", lineZdl("A", each, apart)))
        assertEquals(setOf("YDONE") to emptyList(), line("E2", lineZdl("B", each, apart)))
        assertEquals(only("B", "E1", "A"), line("E1", lineZdl("B", each, apart)))
        mapOf("A" to ("E1" to "XDONE"), "B" to ("E2" to "YDONE")).forEach { (initial, end) ->
            assertEquals(setOf<Pair<String?, String>>("Heard${end.first}" to end.second) to emptyList(), answered(lineZdl(initial, each, apart), listOf("E1", "E2")))
        }
        // with no `to` it holds wherever the command runs
        val stays = "@success(to: XDONE, events: E1)\n@failure(events: E2)"
        assertEquals(setOf("B") to emptyList(), line("E2", lineZdl("B", stays, apart)))
        // a rejection declared for the state is what the command does there (spec:dsl-kotlin/command-outcomes#co-r10)
        assertEquals(emptyList(), ExplorerFixtures.explore(lineFlow("E2", false), zdl = lineZdl("A", "$each\n@failure(from: A, error: No)", apart).replace(") Order with", ") Order | No with"), enabled = setOf("E5")).starts.single().findings.map { it.message })
        // a failure by its error too: it cannot be answered where no row leads to its `to`
        val fails = "@success(to: XDONE, events: E1)\n@failure(to: YDONE, error: No)"
        val zdl = lineZdl("A", fails, apart).replace(") Order with", ") Order | No with")
        assertEquals(setOf<Pair<String?, String>>("HeardE1" to "XDONE"), answered(zdl, listOf("E1", "No")).first)
    }

    @Test
    fun theSecondCallOfACommandDoesNotEmitTheEventOfTheFirst() {
        val outcomes = "@success(to: A, events: E1)\n@success(from: A, to: XDONE, events: E2)"
        val zfl = """
            systems { Shop { service OrderService { commands: act } } }
            flow TwiceFlow {
                view TwiceView by Order.orderId { Order }
                start Made { orderId String }
                when Made do act { service Shop.OrderService
                    emits E1
                    emits E2 }
                when E1 do again { call Shop.OrderService.act
                    on E1 emits First
                    on E2 emits Second }
                end { first: First
                    second: Second
                    early: E2 }
            }
        """
        val zdl = lineZdl("A", outcomes, chainRows)
        val expected = setOf<Pair<String?, String>>("Second" to "XDONE")
        val start = ExplorerFixtures.explore(zfl, zdl = zdl, enabled = setOf("E5")).starts.single()
        assertEquals(expected, start.ends("Order"))
        assertEquals(emptyList(), start.findings)
        assertEquals(expected, walk(zfl, zdl).ends("Order"))
    }

    @Test
    fun aSuccessAnsweredByTypeNeedsASuccessOfTheState() {
        val row = "@transition(from: [A, B], to: [XDONE, YDONE])"
        val ofA = "@success(from: A, to: XDONE, events: E1)\n@failure(from: B, to: YDONE, error: No)"
        fun zdl(initial: String, outcomes: String) = lineZdl(initial, outcomes, row).replace(") Order with", ") Order | No with").replace("[E1 | E2]", "E1").replace("event E1", "output No { reason String }\nevent E1")
        fun rests(vararg ends: Pair<String?, String>) = setOf(*ends)
        listOf(false, true).forEach { brings ->
            assertEquals(rests("HeardNo" to "YDONE") to emptyList(), answered(zdl("B", ofA), listOf("Order", "No"), brings = brings), "$brings")
            // nothing left: the caller goes on, as with an event
            val lone = "@success(from: A, to: XDONE, events: E1)"
            val refused = rests("Done" to "B") to listOf("act reached while Order is B, where it cannot answer Order: only from A")
            assertEquals(refused, answered(zdl("B", lone).replace("Order | No", "Order"), listOf("Order"), brings = brings), "$brings")
            // nobody hears it
            assertEquals(refused.first, answered(zdl("B", "@success(from: A, to: XDONE)").replace("Order | No", "Order").replace(" withEvents E1", ""), listOf("Order"), on = emptyList(), brings = brings).first, "$brings")
            // a method with no @success picks by the row
            assertEquals(rests("HeardOrder" to "XDONE", "HeardOrder" to "YDONE", "HeardNo" to "YDONE") to emptyList(), answered(zdl("B", "@failure(from: B, to: YDONE, error: No)"), listOf("Order", "No"), brings = brings), "$brings")
        }
        // by a command that a `when` runs
        val zfl = "systems { Shop { service OrderService { commands: act } } }\nflow F { view V by Order.orderId { Order }\nstart Made { orderId String }\nwhen Made do act { service Shop.OrderService\nresponse Order }\nend { done: Order } }"
        assertEquals(rests(null to "B"), ExplorerFixtures.explore(zfl, zdl = zdl("B", ofA)).starts.single().ends("Order"))
        assertEquals(setOf("B"), walk(zfl, zdl("B", ofA)).ends("Order").map { it.second }.toSet())
    }

    private val sharedRow = "@transition(from: [A, B], to: [XDONE, YDONE])"

    /** With [relayed], another command calls act and ends with what it emits. */
    private fun linesFlow(lines: List<String>, ends: List<String>, relayed: Boolean) = """
        systems { Shop { service OrderService { commands: act } } }
        flow LinesFlow {
            view LinesView by Order.orderId { Order }
            start Made { orderId String }
            ${if (relayed) "when Made do outer { call act }\n            do act {" else "when Made do act {"}
                service Shop.OrderService
                ${lines.joinToString("\n                ")}
            }
            end { ${ends.joinToString("\n") { "end$it: $it" }} }
        }
    """

    /** Each end with the states of the order at rest: the same in the explorer and in the walk, in the two orders of the [lines], direct and through a caller. */
    private fun lines(lines: List<String>, ends: List<String>, zdl: String): Set<Pair<String?, String>> =
        listOf(lines, lines.reversed()).flatMap { order -> listOf(false, true).map { order to it } }.map { (order, relayed) ->
            val zfl = linesFlow(order, ends, relayed)
            val start = ExplorerFixtures.explore(zfl, zdl = zdl).starts.single()
            val explored = start.atRest.flatMap { rest -> rest.ends.map { it to rest.members.getValue("Order") } }.toSet<Pair<String?, String>>()
            val variants = walk(zfl, zdl).variants
            assertEquals(explored, walk(zfl, zdl).ends("Order"), "$order, relayed $relayed")
            assertEquals(emptyList(), variants.flatMap { it.findings }.filter { it.check == ZflWalkCheck.COMMAND_IN_WRONG_STATE }.map { it.detail }, "$order, relayed $relayed")
            explored
        }.distinct().also { assertEquals(1, it.size, "$lines: $it") }.single()

    @Test
    fun anEventOfTwoLinesDoesWhatAnyOfThemCan() {
        // spec:dsl-kotlin/flow-explorer#fx-s4: E3 is of no outcome and comes with E1 or with E2
        val shared = listOf("emits E1, E3", "emits E2, E3")
        val both = "@success(from: A, to: XDONE, events: E1)\n@failure(from: A, to: YDONE, events: E2)"
        val x = "E1" to "XDONE"
        val y = "E2" to "YDONE"
        val each = setOf<Pair<String?, String>>("E3" to "XDONE", "E3" to "YDONE")
        assertEquals(each + x + y, lines(shared, listOf("E1", "E2", "E3"), lineZdl("A", both, sharedRow)))
        assertEquals(each, lines(shared, listOf("E3"), lineZdl("A", both, sharedRow)))
        // only the line of E2 is of B
        val apart = "@success(from: A, to: XDONE, events: E1)\n@success(from: B, to: YDONE, events: E2)"
        assertEquals(setOf(y, "E3" to "YDONE"), lines(shared, listOf("E1", "E2", "E3"), lineZdl("B", apart, sharedRow)).toSet<Pair<String?, String>>())
        assertEquals(setOf<Pair<String?, String>>("E3" to "XDONE"), lines(shared, listOf("E3"), lineZdl("A", apart, sharedRow)))
        // three events on a line, and one with the shared event alone
        val three = listOf("emits E1, E4, E3", "emits E2, E3, E5")
        assertEquals(each + x + y + ("E4" to "XDONE") + ("E5" to "YDONE"), lines(three, listOf("E1", "E2", "E3", "E4", "E5"), lineZdl("A", both, sharedRow)))
        assertEquals(setOf<Pair<String?, String>>("E3" to "YDONE", "E5" to "YDONE"), lines(three, listOf("E3", "E4", "E5"), lineZdl("B", apart, sharedRow)))
        assertEquals(each, lines(listOf("emits E1, E3", "emits E3"), listOf("E3"), lineZdl("A", both, sharedRow)))
    }

    @Test
    fun anEventOfALineWithAConditionComesOnlyWithThatLine() {
        val both = "@success(from: A, to: XDONE, events: E1)\n@failure(from: A, to: YDONE, events: E2)"
        fun rests(condition: String): Set<Pair<String?, String>> = listOf(false, true).map { relayed ->
            val zfl = linesFlow(listOf("on { Order: $condition } emits E1, E3", "emits E2, E3"), listOf("E3"), relayed)
            val zdl = lineZdl("A", both, sharedRow)
            val explored = ExplorerFixtures.explore(zfl, zdl = zdl).starts.single().ends("Order")
            assertEquals(explored, walk(zfl, zdl).ends("Order"), "$condition, relayed $relayed")
            explored
        }.distinct().single()
        // the condition is on the state act finds
        assertEquals(setOf<Pair<String?, String>>("E3" to "XDONE"), rests("A"))
        assertEquals(setOf<Pair<String?, String>>("E3" to "YDONE"), rests("B"))
    }

    @Test
    fun theReasonOfARefusedCallIsTheOneOfEachState() {
        fun zdl(outcomes: String, rows: String, putB: String = "B") = """
            @aggregate
            @lifecycle(field: status, initial: A)
            entity Order { orderId String required  status OrderStatus }
            enum OrderStatus { A, B, C, XDONE, YDONE }
            input OrderInput { orderId String }
            event E1 { orderId String }
            event E2 { orderId String }
            service OrderService for (Order) {
                @transition(to: A) putA(OrderInput) Order
                @transition(to: $putB) putB(OrderInput) Order
                $outcomes
                $rows
                act(OrderInput) Order withEvents [E1 | E2]
            }
        """
        fun flow(calls: String) = """
            systems { Shop { service OrderService { commands: putA, putB, act } } }
            flow ManyFlow {
                view ManyView by Order.orderId { Order[].orderId }
                start Made { orderId String }
                when Made do prepare {
                    $calls
                    emits Prepared
                }
                ${if ("putA" in calls) "do putA { service Shop.OrderService\nresponse Order }" else ""}
                do putB { service Shop.OrderService
                    response Order }
                when Prepared do act { service Shop.OrderService
                    emits E1, E2 }
                end { one: E1
                    two: E2 }
            }
        """
        val two = "call putA\ncall putB"
        fun explored(zfl: String, zdl: String) = ExplorerFixtures.explore(zfl, zdl = zdl, enabled = setOf("E5")).starts.single().findings.map { it.message }
        fun walked(zfl: String, zdl: String) = walk(zfl, zdl).findings.filter { it.check == ZflWalkCheck.COMMAND_IN_WRONG_STATE }.map { it.detail }.distinct()

        val apart = zdl("@success(from: A, to: XDONE, events: E1)\n@success(from: B, to: YDONE, events: E2)", sharedRow)
        assertEquals(listOf("act reached while Order is A, where it cannot emit E2: only from B; B, where it cannot emit E1: only from A"), explored(flow(two), apart))
        assertEquals(listOf("act runs on a Order in A or B; it can emit E2 only from B and emit E1 only from A"), walked(flow(two), apart))

        // B is of no row: it is not there for what act emits
        val creating = zdl("@success(to: A, events: E1)\n@success(from: A, to: YDONE, events: E2)", "@transition(to: A)\n@transition(from: A, to: YDONE)")
        assertEquals(listOf("act runs on a Order in B; it leaves only none, A"), walked(flow("call putB"), creating))
        assertEquals(listOf("act runs on a Order in A or B; it can emit E1 only from none and it leaves only none, A"), walked(flow(two), creating))
    }
}
