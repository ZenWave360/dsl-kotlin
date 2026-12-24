package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.explore.ExplorerFixtures.lineOf
import io.zenwave360.language.zfl.explore.ExplorerFixtures.parse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * spec:dsl-kotlin/flow-explorer#fx-r15, spec:dsl-kotlin/flow-explorer#fx-r16: `noop`, state and rule conditions, `call … returns` and
 * the race of `unless`. The number of states of each exploration is worked out by hand, in the comment beside it.
 */
class ZflNoopExplorerTest {

    private val stockZdl = """
        @aggregate
        @lifecycle(field: status, initial: RESERVED)
        entity Reservation { orderId String required unique  status ReservationStatus }
        enum ReservationStatus { RESERVED, RELEASED }
        input StockInput { orderId String }
        service StockService for (Reservation) {
            @transition(to: RESERVED)
            reserve(StockInput) Reservation
            @transition(from: RESERVED, to: RELEASED)
            release(StockInput) Reservation
            @transition(from: RESERVED, to: RELEASED)
            expire(StockInput) Reservation
        }
    """

    private val payZdl = """
        @aggregate
        @lifecycle(field: status, initial: STARTED)
        entity Payment { orderId String required unique  status PaymentStatus }
        enum PaymentStatus { STARTED, DONE }
        input PayInput { orderId String }
        service PayService for (Payment) {
            @transition(to: STARTED)
            pay(PayInput) Payment
            getPayment(PayInput) Payment? | PaymentLookupFailed | Found | Lost withEvents PaymentRead
        }
    """

    private val pay = """
        when Reserved do pay {
            service Pay.PayService
            emits Paid
        }
    """

    private val giveUp = """
        when Reserved do release {
            service Stock.StockService
            emits Released
        }
    """

    private val readsPayment = """
        call getPayment returns Payment
        on { Payment: not none } noop("payment owns the end")
    """

    private val bothEnds = "paid: Paid { Reservation: RESERVED }\nexpired: Expired { Reservation: RELEASED }"

    private fun flow(expire: String, body: String = pay, unless: String = "", getPayment: String = "", end: String = bothEnds) = """
        systems {
            Stock { service StockService { commands: reserve, release, expire } }
            Pay { service PayService { commands: pay, getPayment } }
        }
        flow F {
            view V by Reservation.orderId { Reservation Payment.orderId }
            start Go { orderId String }
            when Go do reserve {
                service Stock.StockService
                emits Reserved
            }
            $body
            timer after Reserved "10 minutes" $unless do expire {
                service Stock.StockService
                $expire
                emits Expired
            }
            do getPayment {
                service Pay.PayService
                $getPayment
            }
            end { $end }
        }
    """

    private fun explore(zfl: String, semantics: Semantics = Semantics(), enabled: Set<String> = emptySet()): ZflExploration =
        ZflFlowExplorer(semantics, enabled = enabled).explore(parse(zfl), mapOf("Stock" to ZdlParser().parseModel(stockZdl), "Pay" to ZdlParser().parseModel(payZdl)))

    private fun run(zfl: String, semantics: Semantics = Semantics(), enabled: Set<String> = emptySet()): ZflStartExploration =
        explore(zfl, semantics, enabled).starts.single().also(::hasNoDeadEnd)

    /** A complete exploration never stops at a state with work pending: some outcome of every step holds. */
    private fun hasNoDeadEnd(start: ZflStartExploration) {
        assertEquals(emptyList(), start.incomplete)
        val left = start.steps.map { it.from }.toSet()
        assertEquals(emptyList(), start.states.filter { !it.atRest && it.id !in left }.map { it.id })
    }

    // ---- noop and state conditions

    @Test
    fun aNoopConsumesTheTimerChangesNothingAndCarriesItsReason() {
        val zfl = flow(readsPayment)
        val start = run(zfl)
        // Go; reserve; then pay (P) or the timer (T): P, T, P then the timer in noop, T then pay
        assertEquals(6, start.states.size)
        assertEquals(5, start.steps.size)
        val noop = start.steps.single { it.noop != null }
        assertEquals(ZflStepNoop("payment owns the end", "Payment: not none", lineOf(zfl, "on { Payment: not none }")), noop.noop)
        assertEquals(ZflStepKind.TIMER, noop.kind)
        assertEquals(emptyMap(), noop.diff)
        assertEquals(emptyList(), noop.emits)
        assertEquals("STARTED", start.state(noop.from)!!.members["Payment"])
        assertTrue(start.state(noop.to)!!.atRest)
        assertTrue("noop:expire:1" in noop.flowNodes, "${noop.flowNodes}")
        assertTrue(noop.flowEdges.any { "noop:expire:1" in it }, "${noop.flowEdges}")
        // the expiry only happens while there is no payment, and the explorer invents no response of getPayment
        val expired = start.steps.single { "Expired" in it.emits }
        assertEquals("none", start.state(expired.from)!!.members["Payment"])
        assertTrue(start.steps.all { it.assumed.isEmpty() })
        // on the edge of the graph and on the trace of the result
        val json = """"noop":{"reason":"payment owns the end","condition":"Payment: not none","line":${noop.noop!!.line}}"""
        assertTrue(json in start.graphJson("F"), start.graphJson("F"))
        assertTrue(json in explore(zfl).toJson())
    }

    @Test
    fun aNoopLeavesTheMembersAsTheCommandFoundThemEvenAfterACallThatMovedOne() {
        // release moves the reservation, the condition sees it, and the noop undoes the step
        val start = run(flow("call release\non { Reservation: RELEASED } noop", giveUpCalled, end = "released: Released\nexpired: Expired"))
        val noop = start.steps.single { it.kind == ZflStepKind.TIMER }
        assertEquals("Reservation: RELEASED", noop.noop!!.condition)
        assertEquals(emptyMap(), noop.diff)
        assertEquals(emptyList(), noop.emits)
        assertEquals("RESERVED", start.atRest.single().members["Reservation"])
    }

    private val giveUpCalled = """
        do release {
            service Stock.StockService
            emits Released
        }
    """

    @Test
    fun aNoopOfACalledCommandAnswersNothingAndTheCallerGoesOn() {
        val quiet = """
            when Reserved do pay {
                service Pay.PayService
                call release
                emits Paid
            }
            do release {
                service Stock.StockService
                on { Reservation: RESERVED } noop("kept")
                emits Released
            }
        """
        val paid = run(flow("on { Reservation: RESERVED } noop", quiet)).steps.filter { it.command == "pay" }
        assertTrue(paid.isNotEmpty() && paid.all { it.emits == listOf("Paid") && it.diff == mapOf("Payment" to "none→STARTED") && it.noop == null })
    }

    @Test
    fun aConditionAlsoGuardsEmitsAndCallAndTheLinesRunInOrder() {
        val guarded = """
            on { Payment: STARTED } emits LateExpired
            on { Payment: none } call audit
        """
        val audit = """
            do audit {
                service Pay.PayService
                emits Audited
            }
        """
        val start = run(flow(guarded, pay + audit, end = "$bothEnds\nlate: LateExpired"))
        val fired = start.steps.filter { it.kind == ZflStepKind.TIMER }.associate { start.state(it.from)!!.members.getValue("Payment") to it.emits.toSet() }
        assertEquals(mapOf("STARTED" to setOf("LateExpired"), "none" to setOf("Expired", "Audited")), fired)
    }

    @Test
    fun aConditionOnABracketsMemberHoldsForEveryInstanceAnyForOneAndNotForEach() {
        fun noops(condition: String, twoLines: Boolean): Boolean {
            val lines = """
                when OrderPlaced do notifyCustomer {
                    service Shop.NotificationService
                    @outcome(sent)
                    emits CustomerNotified
                }
                when CustomerNotified do notifyCustomer {
                    service Shop.NotificationService
                    @outcome(failed)
                    emits CustomerMissed
                }
            """
            // some command creates notifications, so there is none at the start
            val after = """
                when OrderConfirmed do notifyCustomer {
                    service Shop.NotificationService
                    @outcome(sent)
                    emits CustomerNotified
                }
            """
            val confirm = """
                when ${if (twoLines) "CustomerMissed" else "OrderPlaced"} do confirmOrder {
                    service Shop.OrderService
                    on { Notification: $condition } noop
                    emits OrderConfirmed
                }
            """
            val start = ExplorerFixtures.explore(ExplorerFixtures.flow((if (twoLines) lines else after) + confirm, "confirmed: OrderConfirmed")).starts.single()
            hasNoDeadEnd(start)
            val step = start.steps.single { it.command == "confirmOrder" }
            assertEquals(if (twoLines) "[FAILED, SENT]" else "none", start.state(step.from)!!.members["Notification"])
            return step.noop != null
        }
        val mixed = mapOf(
            "SENT" to false, "any SENT" to true, "not SENT" to false, "not any SENT" to false, "[SENT, FAILED]" to true, "none" to false, "not none" to true,
        )
        assertEquals(mixed, mixed.keys.associateWith { noops(it, twoLines = true) })
        val none = mapOf("SENT" to false, "any SENT" to false, "not SENT" to true, "not any SENT" to true, "none" to true, "not none" to false)
        assertEquals(none, none.keys.associateWith { noops(it, twoLines = false) })
    }

    @Test
    fun aConditionOnAMemberWithoutLifecycleIsExploredBothWaysAsAnAssumption() {
        val zdl = payZdl.replace("@lifecycle(field: status, initial: STARTED)", "").replace("@transition(to: STARTED)", "")
        val zdls = mapOf("Stock" to ZdlParser().parseModel(stockZdl), "Pay" to ZdlParser().parseModel(zdl))
        val start = ZflFlowExplorer(enabled = emptySet()).explore(parse(flow(readsPayment)), zdls).starts.single()
        hasNoDeadEnd(start)
        // Go; reserve; pay to run or done, with the timer armed, in noop or expired: 1 + 2 * 3 states
        assertEquals(7, start.states.size)
        val fired = start.steps.filter { it.kind == ZflStepKind.TIMER }
        assertEquals(setOf(listOf("condition: Payment: not none holds") to true, listOf("condition: Payment: not none does not hold") to false), fired.map { it.assumed to (it.noop != null) }.toSet())
        assertEquals(setOf(emptyList(), listOf("Expired")), fired.map { it.emits }.toSet())
        // with a member the explorer does track in the same condition, that one decides when it does not hold
        val mixed = ZflFlowExplorer(enabled = emptySet()).explore(parse(flow("call getPayment returns Payment\non { Reservation: RELEASED, Payment: not none } noop")), zdls).starts.single()
        assertTrue(mixed.steps.none { it.noop != null || it.assumed.isNotEmpty() })
    }

    // ---- what a noop undoes, and a call that does nothing

    private val pays = "do pay {\nservice Pay.PayService\nemits Paid\n}"

    @Test
    fun aNoopKeepsACallToAnotherBoundedContextAndUndoesTheOnesToItsOwn() {
        // expire calls release, of its own context, and pay, of another one, and then does nothing
        val start = run(flow("call release\ncall pay\non { Reservation: RELEASED } noop(\"late\")", giveUpCalled + pays, end = "released: Released\nexpired: Expired\npaid: Paid"))
        val noop = start.steps.single { it.kind == ZflStepKind.TIMER }
        assertEquals("late", noop.noop!!.reason)
        assertEquals(mapOf("Payment" to "none→STARTED"), noop.diff)
        assertEquals(listOf("Paid"), noop.emits)
        assertEquals(mapOf("Reservation" to "RESERVED", "Payment" to "STARTED"), start.atRest.single().members)
        assertTrue("command:pay" in noop.flowNodes && "event:Paid" in noop.flowNodes && "event:Released" !in noop.flowNodes, "${noop.flowNodes}")
    }

    @Test
    fun aCallThatDoesNothingBringsNoneAndNoAnswerAndTheCallerGoesOn() {
        val twice = """
            when Reserved do pay {
                service Pay.PayService
                call release returns Reservation
                on Released emits FirstReleased
                on { Reservation: none } emits NothingReleased
                emits Paid
            }
            do release {
                service Stock.StockService
                emits response Released
            }
        """
        val zdls = mapOf("Stock" to ZdlParser().parseModel(stockZdl), "Pay" to ZdlParser().parseModel(payZdl))
        val ends = "paid: Paid\nexpired: Expired\nfirst: FirstReleased\nnothing: NothingReleased"
        val start = ZflFlowExplorer(enabled = emptySet()).explore(parse(flow("", twice, end = ends)), zdls).starts.single()
        hasNoDeadEnd(start)
        val byState = start.steps.filter { it.command == "pay" }.groupBy { start.state(it.from)!!.members.getValue("Reservation") }.mapValues { (_, steps) -> steps.map { it.emits.toSet() }.toSet() }
        // reserved: release answers; already released by the timer: outside its from, it brings none and answers nothing
        assertEquals(setOf("Released", "FirstReleased", "Paid"), byState.getValue("RESERVED").flatten().toSet())
        assertEquals(setOf(setOf("NothingReleased")), byState.getValue("RELEASED"))
        assertTrue(start.steps.filter { it.command == "pay" }.all { it.diff["Payment"] == "none→STARTED" })
    }

    @Test
    fun aConditionAfterACallWhoseRowsChainIsDecidedInTheStepThatReachesIt() {
        val zdl = stockZdl.replace("enum ReservationStatus { RESERVED, RELEASED }", "enum ReservationStatus { RESERVED, RELEASING, RELEASED }")
            .replace("@transition(from: RESERVED, to: RELEASED)\n            release", "@transition(from: RESERVED, to: RELEASING)\n            @transition(from: RELEASING, to: RELEASED)\n            release")
        val zfl = flow("noop", """
            when Reserved do pay {
                service Pay.PayService
                call release
                on { Reservation: RELEASED } noop("released")
                emits Paid
            }
            do release {
                service Stock.StockService
            }
        """)
        val start = ZflFlowExplorer(Semantics(rowChaining = RowChaining.STEPS), enabled = emptySet()).explore(parse(zfl), mapOf("Stock" to ZdlParser().parseModel(zdl), "Pay" to ZdlParser().parseModel(payZdl))).starts.single()
        hasNoDeadEnd(start)
        // the first row is saved in the step of pay; the next one, and then the condition, in a later step
        assertTrue(start.steps.any { it.command == "pay" && it.diff == mapOf("Reservation" to "RESERVED→RELEASING") && it.noop == null })
        val later = start.steps.filter { it.kind == ZflStepKind.CONTINUATION }
        assertTrue(later.isNotEmpty() && later.all { it.noop?.reason == "released" && it.emits.isEmpty() })
    }

    // ---- call … returns

    @Test
    fun aDeclaredFailureOfTheCallIsAnotherBranchWithoutTheStateRead() {
        val failing = "@failure\nresponse PaymentLookupFailed"
        val handled = run(flow("call getPayment returns Payment\non PaymentLookupFailed emits ExpiryFailed\non { Payment: not none } noop", getPayment = failing, end = "$bothEnds\nfailed: ExpiryFailed"))
        // with a payment: the noop, or the failure
        val paid = handled.steps.filter { it.kind == ZflStepKind.TIMER && handled.state(it.from)!!.members["Payment"] == "STARTED" }
        assertEquals(setOf(emptyList(), listOf("ExpiryFailed")), paid.map { it.emits }.toSet())
        assertEquals(listOf(true, false), paid.sortedBy { it.emits.size }.map { it.noop != null })
        // not handled: the flow goes on without the member, so no condition on it holds
        val unhandled = run(flow(readsPayment, getPayment = failing))
        val open = unhandled.steps.filter { it.kind == ZflStepKind.TIMER && unhandled.state(it.from)!!.members["Payment"] == "STARTED" }
        assertEquals(setOf(emptyList(), listOf("Expired")), open.map { it.emits }.toSet())
        // any other response is not a branch: the return type, or an event of a success
        assertEquals(listOf(6, 6), listOf("Payment", "PaymentRead").map { run(flow(readsPayment, getPayment = "response $it")).states.size })
    }

    @Test
    fun crossContextReadAtomicReadsInTheStepAndStaleInAStepOfItsOwn() {
        fun paidThenExpired(start: ZflStartExploration) =
            start.steps.filter { "Expired" in it.emits && start.state(it.from)!!.members["Payment"] == "STARTED" }
        val atomic = run(flow(readsPayment), Semantics(crossContextRead = CrossContextRead.ATOMIC))
        assertEquals(6, atomic.states.size)
        assertEquals(emptyList(), paidThenExpired(atomic))

        // Go; reserve; pay (P); the read of none (R); P then the read of STARTED; R then pay (RP); R then the expiry (T); P read then noop; RP then the
        // expiry on the snapshot, which T then pay reaches too
        val stale = run(flow(readsPayment), Semantics(crossContextRead = CrossContextRead.STALE))
        assertEquals(9, stale.states.size)
        assertEquals(9, stale.steps.size)
        val read = stale.steps.first { it.kind == ZflStepKind.TIMER }
        assertEquals(mapOf("Payment" to "none"), read.reads)
        assertEquals(emptyMap(), read.diff)
        assertEquals(emptyList(), read.emits)
        assertEquals(listOf("expire after reading Payment none"), stale.state(read.to)!!.continuations)
        assertEquals(false, stale.state(read.to)!!.atRest)
        // pay came between the read and the rest of the command, which decides on what it read
        val late = paidThenExpired(stale).single()
        assertEquals(ZflStepKind.CONTINUATION, late.kind)
        assertEquals(mapOf("Payment" to "none"), late.reads)
        assertEquals(mapOf("Reservation" to "RESERVED→RELEASED"), late.diff)
        assertEquals(mapOf("crossContextRead" to "stale"), explore(flow(readsPayment), Semantics(crossContextRead = CrossContextRead.STALE)).semantics)
    }

    @Test
    fun aStaleReadIsOnlyForAMemberOfAnotherBoundedContext() {
        val own = """
            when Reserved do pay {
                service Pay.PayService
                call getPayment returns Payment
                on { Payment: not none } noop
                emits Paid
            }
        """
        val start = run(flow("on { Reservation: RESERVED } noop", own), Semantics(crossContextRead = CrossContextRead.STALE))
        assertTrue(start.steps.all { it.reads.isEmpty() && it.kind != ZflStepKind.CONTINUATION })
    }

    // ---- unless

    @Test
    fun unlessRaceLetsACancelledTimerFireOnceMoreAndFalseDisarmsIt() {
        val zfl = flow("", unless = "unless Paid")
        // Go; reserve; pay, which cancels the timer (P, at rest); the timer (T); both, which T then pay and the late firing after P reach
        val race = run(zfl, Semantics(unlessRace = true))
        assertEquals(5, race.states.size)
        assertEquals(5, race.steps.size)
        val late = race.steps.single { it.kind == ZflStepKind.TIMER && it.assumed.isNotEmpty() }
        assertEquals(listOf("unlessRace: the timer fires after an unless event cancelled it"), late.assumed)
        assertEquals(listOf("expire after Reserved"), race.state(late.from)!!.cancelledTimers)
        assertEquals(emptyList(), race.state(late.from)!!.timers)
        // the cancelled timer usually does not fire, so the state is at rest too
        assertTrue(race.state(late.from)!!.atRest)
        assertEquals(emptyList(), race.state(late.to)!!.cancelledTimers)

        // the default disarms it
        val atomic = run(zfl)
        assertEquals(5, atomic.states.size)
        assertEquals(4, atomic.steps.size)
        assertTrue(atomic.steps.none { it.assumed.isNotEmpty() } && atomic.states.all { it.cancelledTimers.isEmpty() })
        assertEquals(mapOf("unlessRace" to "true"), explore(zfl, Semantics(unlessRace = true)).semantics)
    }

    @Test
    fun aLateFiringTheConditionsDoNotCoverIsE5AndANoopCoversIt() {
        val end = "released: Released\nexpired: Expired"
        val open = flow("", giveUp, "unless Released", end = end)
        fun e5(zfl: String, semantics: Semantics = Semantics(unlessRace = true)) = run(zfl, semantics, setOf("E5")).findings.map { it.line }
        assertTrue(lineOf(open, "timer after Reserved") in e5(open))
        assertTrue(lineOf(open, "timer after Reserved") !in e5(open, Semantics()))
        val covered = flow("on { Reservation: not RESERVED } noop(\"late fire\")", giveUp, "unless Released", end = end)
        assertTrue(lineOf(covered, "timer after Reserved") !in e5(covered))
    }

    // ---- rules

    private fun ruled(end: String, notify: String = "on rules(small) noop") = ExplorerFixtures.flow(
        """
            when OrderPlaced do confirmOrder {
                service Shop.OrderService
                on rules(small) noop("too small")
                emits OrderConfirmed
            }
            when OrderPlaced do notifyCustomer {
                service Shop.NotificationService
                $notify
                @outcome(sent)
                emits CustomerNotified
            }
        """,
        end, extra = "rules { small \"The order is small\" }",
    )

    @Test
    fun ruleChoicePerTraceKeepsTheBranchAndPerStepChoosesEachTime() {
        val zfl = ruled("confirmed: OrderConfirmed\nnotified: CustomerNotified")
        // PlaceOrder; placeOrder; then confirm or notify, held or not (4); then the other with the same branch: none, or both (2)
        val trace = ExplorerFixtures.explore(zfl).starts.single()
        assertEquals(8, trace.states.size)
        assertEquals(9, trace.steps.size)
        assertEquals(setOf(emptyList(), listOf("CustomerNotified", "OrderConfirmed")), trace.atRest.map { it.ends }.toSet())
        assertEquals(setOf("rules(small) holds", "rules(small) does not hold"), trace.steps.flatMap { it.assumed }.toSet())
        // each time on its own: the second one has two branches again (4 at rest)
        val step = ExplorerFixtures.explore(zfl, Semantics(ruleChoice = RuleChoice.PER_STEP))
        assertEquals(10, step.starts.single().states.size)
        assertEquals(13, step.starts.single().steps.size)
        assertEquals(4, step.starts.single().atRest.size)
        assertEquals(mapOf("ruleChoice" to "perStep"), step.semantics)
    }

    @Test
    fun aFindingThatOnlyAnAssumedRuleBranchReachesSaysSo() {
        val stuck = ExplorerFixtures.explore(ruled("confirmed: OrderConfirmed"), enabled = setOf("E1")).starts.single().findings
        assertTrue(stuck.isNotEmpty())
        assertTrue(stuck.all { it.message.endsWith("; only on assumed rule branches: rules(small) holds") }, "${stuck.map { it.message }}")
        // found whatever the rule says: it does not depend on it
        val wrong = ExplorerFixtures.explore(ruled("placed: OrderPlaced { Notification: FAILED }"), enabled = setOf("E3")).starts.single().findings.single()
        assertEquals(-1, wrong.message.indexOf("assumed"), wrong.message)
    }

    // ---- E5 and E6

    @Test
    fun aNoopThatCoversTheStateKeepsE5Away() {
        fun e5(expire: String) = run(flow(expire, giveUp, end = "released: Released\nexpired: Expired"), enabled = setOf("E5")).findings.map { it.message }
        assertTrue(e5("").any { it.startsWith("expire reached while Reservation is RELEASED") })
        assertTrue(e5("on { Reservation: RELEASED } noop").none { it.startsWith("expire reached") })
    }

    @Test
    fun e6FindsANoopNoTraceReachesAndACommandThatNeverPassesItsConditions() {
        val never = flow("on { Payment: DONE } noop(\"done\")")
        val found = explore(never, enabled = setOf("E6")).findings
        assertEquals("noop(\"done\") on Payment: DONE in expire is never reached", found.single { it.subject!!.startsWith("noop:") }.message)
        assertEquals(lineOf(never, "on { Payment: DONE }"), found.single { it.subject!!.startsWith("noop:") }.line)
        assertTrue(found.none { it.subject!!.startsWith("noops:") })

        val always = explore(flow("on { Reservation: RESERVED } noop"), enabled = setOf("E6")).findings
        assertEquals("expire never does anything: its noop conditions hold in every state it is reached in", always.single { it.subject == "noops:expire" }.message)
        assertTrue(always.none { it.subject!!.startsWith("noop:") })
        assertTrue(explore(flow(readsPayment), enabled = setOf("E6")).findings.none { it.subject!!.startsWith("noop") })
    }

    @Test
    fun theNewSwitchesAreOverriddenByNameAndTheirDefaultsAreTheSpecs() {
        val defaults = Semantics.DEFAULT.values()
        assertEquals(listOf("false", "atomic", "perTrace"), listOf("unlessRace", "crossContextRead", "ruleChoice").map { defaults[it] })
        val changed = mapOf("unlessRace" to "true", "crossContextRead" to "stale", "ruleChoice" to "perStep")
        assertEquals(changed, Semantics.of(changed).differences())
        assertFailsWith<IllegalArgumentException> { Semantics.of(mapOf("unlessRace" to "maybe")) }
        assertFailsWith<IllegalArgumentException> { Semantics.of(mapOf("crossContextRead" to "fresh")) }
    }

    @Test
    fun aTraceStepOnItsOwnIsWrittenAsInTheResult() {
        val exploration = explore(flow(readsPayment))
        val steps = exploration.starts.single().let { start -> start.atRest.flatMap { start.traceTo(it.id) } }
        assertTrue(steps.any { it.step.noop != null })
        val json = exploration.toJson()
        steps.forEach { assertTrue(it.toJsonObject().toString() in json, "${it.toJsonObject()}") }
    }

    // ---- the state graph JSON (spec:dsl-kotlin/flow-explorer#fx-r17)

    private fun graph(json: String) = Json.parseToJsonElement(json).jsonObject

    @Test
    fun everyEdgeOfTheGraphCarriesWhatATraceStepCarriesAndNoNodeLooksLikeAnother() {
        val start = run(flow(readsPayment))
        val graph = graph(start.graphJson("F"))
        val edges = graph["edges"]!!.jsonArray.map { it.jsonObject }
        assertEquals(start.steps.size, edges.size)
        edges.forEachIndexed { i, edge ->
            assertEquals(start.steps[i].diff.mapValues { it.value }, edge["diff"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content })
            assertEquals(start.steps[i].flowNodes, edge["flowNodes"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(start.steps[i].flowEdges, edge["flowEdges"]!!.jsonArray.map { it.jsonPrimitive.content })
        }
        val noop = edges.single { "noop" in it }
        assertEquals("payment owns the end", noop["noop"]!!.jsonObject["reason"]!!.jsonPrimitive.content)
        assertEquals(0, noop["diff"]!!.jsonObject.size)
        assertTrue(noop["flowNodes"]!!.jsonArray.any { it.jsonPrimitive.content.startsWith("noop:") })
        // the keys an edge had before are still there
        listOf("from", "to", "kind", "emits").forEach { assertTrue(it in edges.first(), it) }
        val nodes = graph["nodes"]!!.jsonArray.map { it.jsonObject.filterKeys { key -> key != "id" } }
        assertEquals(nodes.size, nodes.toSet().size)
        // the same input gives the same text
        assertEquals(start.graphJson("F"), run(flow(readsPayment)).graphJson("F"))
    }

    @Test
    fun aNodeTellsTheSpentTimersTheRetriesAndTheRuleBranchesToo() {
        val start = run(flow("", unless = "unless Paid"), Semantics(unlessRace = true))
        val nodes = graph(start.graphJson("F"))["nodes"]!!.jsonArray.map { it.jsonObject }
        assertTrue(nodes.any { "spentTimers" in it }, "a timer fired")
        assertTrue(nodes.any { "cancelledTimers" in it }, "a timer an unless cancelled that may still fire")
        val spent = nodes.first { "spentTimers" in it }["spentTimers"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("expire after Reserved"), spent)
        assertEquals(nodes.size, nodes.map { it.filterKeys { key -> key != "id" } }.toSet().size)
    }

    @Test
    fun theGraphListsTheMembersOfTheViewWithTheirLifecycleStatesInEnumOrder() {
        val members = graph(run(flow(readsPayment)).graphJson("F"))["members"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("Reservation", "Payment"), members.map { it["name"]!!.jsonPrimitive.content })
        assertEquals(listOf("false", "false"), members.map { it["many"]!!.jsonPrimitive.content })
        assertEquals(listOf("RESERVED", "RELEASED"), members[0]["states"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("STARTED", "DONE"), members[1]["states"]!!.jsonArray.map { it.jsonPrimitive.content })
        // every node's members are keyed by the same names
        val nodes = graph(run(flow(readsPayment)).graphJson("F"))["nodes"]!!.jsonArray
        assertTrue(nodes.all { it.jsonObject["members"]!!.jsonObject.keys.toList() == listOf("Reservation", "Payment") })
    }

    // ---- a noop after a step that ended (spec:dsl-kotlin/flow-explorer#fx-r16, FX-D15: it undoes its own bounded context)

    private val slowZdl = """
        @aggregate
        @lifecycle(field: status, initial: RESERVED)
        entity Reservation { orderId String required unique  status ReservationStatus }
        enum ReservationStatus { RESERVED, RELEASING, RELEASED }
        @aggregate
        @lifecycle(field: status, initial: FREE)
        entity Shelf { orderId String required unique  status ShelfStatus }
        enum ShelfStatus { FREE, USED }
        input StockInput { orderId String }
        service StockService for (Reservation) {
            @transition(from: RESERVED, to: RELEASING)
            @transition(from: RELEASING, to: RELEASED)
            slow(StockInput) Reservation
            @transition(from: RESERVED, to: RELEASED)
            release(StockInput) Reservation
        }
        service ShelfService for (Shelf) {
            @transition(from: FREE, to: USED)
            use(StockInput) Shelf
        }
    """

    /** With `rowChaining=steps`, the way a command stops in the middle here: its rows run in steps of their own (spec:dsl-kotlin/flow-explorer#fx-g9). */
    private fun slow(lines: String, semantics: Semantics = Semantics(), more: String = "", enabled: Set<String> = emptySet()): ZflStartExploration {
        val zfl = """
            systems {
                Stock { service StockService { commands: go, slow, release } service ShelfService { commands: use } }
                Pay { service PayService { commands: pay, getPayment } }
            }
            flow F {
                view V by Reservation.orderId { Reservation Shelf.orderId Payment.orderId }
                start Go { orderId String }
                when Go do go {
                    service Stock.StockService
                    $lines
                    emits Done
                }
                do slow {
                    service Stock.StockService
                    emits Slowed
                }
                do release {
                    service Stock.StockService
                    emits Freed
                }
                do use {
                    service Stock.ShelfService
                    emits Used
                }
                do pay {
                    service Pay.PayService
                    emits Paid
                }
                do getPayment { service Pay.PayService }
                $more
                end { done: Done freed: Freed, Slowed, Used paid: Paid }
            }
        """
        return ZflFlowExplorer(semantics.copy(rowChaining = RowChaining.STEPS), enabled = enabled).explore(parse(zfl), mapOf("Stock" to ZdlParser().parseModel(slowZdl), "Pay" to ZdlParser().parseModel(payZdl)))
            .starts.single().also(::hasNoDeadEnd)
    }

    @Test
    fun aNoopUndoesWhatItsCommandDidInTheStepsBeforeToo() {
        // slow goes RESERVED, RELEASING, RELEASED in two steps, and then the noop takes both back
        val start = slow("call slow\non { Reservation: RELEASED } noop(\"late\")")
        assertEquals(listOf("RESERVED", "RELEASING", "RESERVED"), start.states.map { it.members.getValue("Reservation") })
        val noop = start.steps.single { it.noop != null }
        assertEquals(mapOf("Reservation" to "RELEASING→RESERVED"), noop.diff)
        assertEquals(emptyList(), start.steps.flatMap { it.emits })
        // where the condition does not hold it goes on as before
        val goesOn = slow("call slow\non { Reservation: RESERVED } noop")
        assertEquals("RELEASED", goesOn.atRest.single().members["Reservation"])
        assertEquals(setOf("Slowed", "Done"), goesOn.steps.flatMap { it.emits }.toSet())
    }

    @Test
    fun aNoopUndoesACallThatEndedBeforeTheOneWithSeveralRowsAndItsEvents() {
        val start = slow("call use\ncall pay\ncall slow\non { Reservation: RELEASED } noop")
        val rest = start.atRest.single()
        // the call to another bounded context stays, with its event
        assertEquals(mapOf("Reservation" to "RESERVED", "Shelf" to "FREE", "Payment" to "STARTED"), rest.members)
        assertEquals(listOf("Paid"), start.steps.flatMap { it.emits })
        val kept = slow("call use\ncall slow\non { Reservation: RESERVED } noop")
        assertEquals("USED", kept.atRest.single().members["Shelf"])
        assertEquals(setOf("Used", "Slowed", "Done"), kept.steps.flatMap { it.emits }.toSet())
    }

    @Test
    fun aNoopLeavesWhatOtherStepsChangedSinceItsCommandStarted() {
        val start = slow("call slow\non { Reservation: RELEASED } noop", more = "when Go do use2 {\nservice Stock.StockService\ncall use\n}")
        assertEquals(setOf("USED"), start.atRest.map { it.members.getValue("Shelf") }.toSet())
        assertEquals(setOf("RESERVED"), start.atRest.map { it.members.getValue("Reservation") }.toSet())
    }

    @Test
    fun aNoopAfterAStaleReadUndoesTheCallsToItsOwnContext() {
        val stale = Semantics(crossContextRead = CrossContextRead.STALE)
        // after the read
        val after = slow("call getPayment returns Payment\ncall release\non { Reservation: RELEASED } noop", stale)
        assertEquals(listOf("RESERVED"), after.atRest.map { it.members.getValue("Reservation") })
        assertEquals(emptyList(), after.steps.flatMap { it.emits })
        // before it
        val before = slow("call release\ncall getPayment returns Payment\non { Payment: none } noop", stale)
        assertEquals(listOf("RESERVED"), before.atRest.map { it.members.getValue("Reservation") })
        assertEquals(emptyMap(), slow("call getPayment returns Payment\non { Payment: none } noop", stale).steps.last().diff)
    }

    // ---- decided by the owner, 2026-12-22 (spec:dsl-kotlin/flow-explorer#fx-r16, FX-D16)

    /** "`call X returns M`, when X ends in a `noop`, brings M as it is, not `none`: a `noop` means "I do nothing", not "M does not exist"." */
    @Test
    fun aCallThatEndsInANoopBringsTheMemberAsItIs() {
        val end = "failed: Failed\npaid: Paid\nexpired: Expired"
        // the example of the decision: a Reservation RESERVED, and one that release would have moved
        listOf("getReservation", "release").forEach { callee ->
            val zfl = flow("call $callee returns Reservation\non { Reservation: none } emits Failed\non { Reservation: not RESERVED } emits Failed", end = end)
                .replace("release, expire }", "release, expire, getReservation }").replace("do getPayment {", "do $callee {\nservice Stock.StockService\nnoop\n}\ndo getPayment {")
            val start = run(zfl)
            assertEquals(setOf("Reserved", "Paid", "Expired"), start.steps.flatMap { it.emits }.toSet(), callee)
        }
        // of another bounded context, read in the step or in one of its own: none only while there is no payment
        CrossContextRead.entries.forEach { read ->
            val start = run(flow("call getPayment returns Payment\non { Payment: none } emits Failed", getPayment = "noop", end = end), Semantics(crossContextRead = read))
            val decided = start.steps.filter { "Failed" in it.emits || "Expired" in it.emits }
            assertEquals(setOf("none" to "Failed", "STARTED" to "Expired"), decided.map { (it.reads["Payment"] ?: start.state(it.from)!!.members.getValue("Payment")) to it.emits.single() }.toSet(), read.label)
        }
    }

    /**
     * "With `unlessRace=true`, a state whose only work left is the late firing of a cancelled timer is at rest: the checks at rest run
     * there, and again where the flow rests after that firing."
     */
    @Test
    fun theChecksAtRestRunBeforeAndAfterTheLateFiringOfACancelledTimer() {
        // once the timer released the reservation pay does nothing, so only a late firing leaves it RELEASED with Paid
        val unlessExpired = pay.replace("emits Paid", "on { Reservation: RELEASED } noop\nemits Paid")
        fun checked(paid: String, semantics: Semantics) =
            run(flow("", unlessExpired, "unless Paid", end = "paid: Paid { Reservation: $paid }\nexpired: Expired { Reservation: RELEASED }"), semantics, setOf("E3"))
        /** By state of the reservation, the verdicts in the JSON of the two points; and where the findings are, as their traces end. */
        fun points(paid: String): Pair<List<String>, List<String>> {
            val start = checked(paid, Semantics(unlessRace = true))
            val late = start.steps.single { step -> step.assumed.any { it.startsWith("unlessRace") } }
            val nodes = graph(start.graphJson("F"))["nodes"]!!.jsonArray.map { it.jsonObject }.associateBy { it["id"]!!.jsonPrimitive.content }
            val (before, after) = listOf(late.from, late.to).map(nodes::getValue)
            assertEquals(listOf("expire after Reserved"), before["cancelledTimers"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(null, after["cancelledTimers"])
            assertEquals(listOf("true", "true"), listOf(before, after).map { it["atRest"]!!.jsonPrimitive.content })
            val result = graph(explore(flow("", unlessExpired, "unless Paid"), Semantics(unlessRace = true)).toJson())["starts"]!!.jsonArray.single().jsonObject
            assertTrue(result["atRest"]!!.jsonArray.map { it.jsonObject["state"]!!.jsonPrimitive.content }.containsAll(listOf(late.from, late.to)))
            val found = start.findings.map { finding -> finding.trace.last().state.let { if (it == late.from) "before" else if (it == late.to) "after" else it } }
            return listOf(before, after).map { it["verdict"]!!.jsonPrimitive.content } to found
        }
        assertEquals(listOf("bad", "good") to listOf("before"), points(paid = "RELEASED"))
        assertEquals(listOf("good", "bad") to listOf("after"), points(paid = "RESERVED"))
        // with the default the timer is disarmed: there is only the point before
        assertEquals(listOf(1, 0), listOf("RELEASED", "RESERVED").map { checked(it, Semantics()).findings.size })
    }

    /**
     * "With `crossContextRead=stale`, an event that a call to the command's own context emitted before the read stays emitted when a
     * later `noop` undoes that call's change. It is a known limit of that option; the default has no such case."
     */
    @Test
    fun knownLimitAnEventEmittedBeforeAStaleReadStaysWhenANoopUndoesItsChange() {
        val lines = "call release\ncall getPayment returns Payment\non { Payment: none } noop"
        val stale = slow(lines, Semantics(crossContextRead = CrossContextRead.STALE))
        assertEquals("RESERVED", stale.atRest.single().members["Reservation"])
        // the limit: Freed is out, though the reservation was not released in the end
        assertEquals(listOf("Freed"), stale.steps.flatMap { it.emits })
        val atomic = slow(lines)
        assertEquals("RESERVED", atomic.atRest.single().members["Reservation"])
        assertEquals(emptyList(), atomic.steps.flatMap { it.emits })
    }

    /**
     * "While a `noop` may still undo a finished call to the command's own context, that call's events wait until the command ends. They
     * are emitted if the change stays, and never if it is undone. This is the exception to "each command emits at its own last row"."
     */
    @Test
    fun theEventsOfACallANoopMayStillUndoWaitUntilTheCommandEnds() {
        /** The events of each step of go: use, with the first row of slow; then the second row, and the end. */
        fun emitted(noop: String) = slow("call use\ncall slow\n$noop").let { start -> start.steps.filter { it.command != null }.map { it.emits.toSet() } to start.atRest.single().members["Shelf"] }
        assertEquals(listOf(emptySet(), setOf("Used", "Slowed", "Done")) to "USED", emitted("on { Reservation: RESERVED } noop"))
        assertEquals(listOf(emptySet<String>(), emptySet()) to "FREE", emitted("on { Reservation: RELEASED } noop"))
        // with no noop to come, use emits at its own last row
        assertEquals(listOf(setOf("Used"), setOf("Slowed", "Done")) to "USED", emitted(""))
    }

    @Test
    fun aNoopThatDoesNotApplyAfterACallChangesNothingForTheCaller() {
        // nest, which declares Freed, answers what release emits, with the line and without it (spec:dsl-kotlin/flow-explorer#fx-r15)
        fun steps(line: String) = slow("call nest\non Freed emits Paid", more = "do nest {\nservice Stock.StockService\non { Payment: DONE } response Freed\ncall release\n$line\n}")
            .steps.map { Triple(it.command, it.emits, it.diff) }
        val without = steps("")
        assertEquals(listOf(setOf("Freed", "Paid")), without.filter { it.first == "go" }.map { it.second.toSet() })
        assertEquals(without, steps("on { Reservation: RESERVED } noop"))
        assertEquals(without, steps("on { Reservation: RESERVED } noop\non { Payment: DONE } noop"))
        // and one that applies gives no answer, and takes back what release did
        assertEquals(listOf(Triple("go", listOf("Done"), emptyMap<String, String>())), steps("on { Reservation: RELEASED } noop").filter { it.first == "go" })
    }

    // ---- what is never reached

    @Test
    fun e6FindsAnOnConditionLineThatNeverHolds() {
        val zfl = flow("on { Payment: DONE } emits Never\non { Payment: DONE } call getPayment\non { Payment: STARTED } emits Sometimes", end = "$bothEnds\nnever: Never\nsometimes: Sometimes")
        val found = explore(zfl, enabled = setOf("E6")).findings.filter { it.subject!!.startsWith("condition:") }
        assertEquals(
            listOf("on { Payment: DONE } emits Never in expire is never reached" to lineOf(zfl, "emits Never"), "on { Payment: DONE } call getPayment in expire is never reached" to lineOf(zfl, "call getPayment")),
            found.map { it.message to it.line },
        )
    }

    @Test
    fun e6FindsARowThatIsOnlyTakenToBeUndone() {
        val zfl = flow("call undo\non { Reservation: RELEASED } noop", giveUp.replace("do release", "do other"), end = "other: Released\nexpired: Expired") .replace("do getPayment", "do undo {\nservice Stock.StockService\ncall release2\n}\ndo release2 { service Stock.StockService }\ndo getPayment")
        val zdl = stockZdl.replace("release(StockInput) Reservation", "release2(StockInput) Reservation").replace("@transition(from: RESERVED, to: RELEASED)\n            expire(StockInput)", "expire(StockInput)")
        val found = ZflFlowExplorer(enabled = setOf("E6")).explore(parse(zfl), mapOf("Stock" to ZdlParser().parseModel(zdl), "Pay" to ZdlParser().parseModel(payZdl))).findings.map { it.message }
        assertTrue("Reservation state RELEASED is never reached" in found, "$found")
        assertTrue("Reservation: the @transition of release2 from RESERVED to RELEASED is never taken" in found, "$found")
    }

    @Test
    fun theNoopOfAnOnLineCrossesItsNodeOfTheGraph() {
        val start = run(flow("call getPayment\non Found noop(\"found\")\non Lost noop(\"lost\")\non rules(r) noop(\"rule\")", getPayment = "response Found\nresponse Lost").replace("start Go", "rules { r \"a rule\" }\nstart Go"))
        val steps = start.steps.filter { it.noop != null }.associateBy { it.noop!!.reason }
        assertEquals(setOf<String?>("found", "lost"), steps.keys)
        assertTrue("noop:expire:2" in steps.getValue("found").flowNodes, "${steps.getValue("found").flowNodes}")
        assertTrue(steps.getValue("lost").flowEdges.any { "noop:expire:3" in it }, "${steps.getValue("lost").flowEdges}")
    }
}
