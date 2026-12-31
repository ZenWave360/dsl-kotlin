package io.zenwave360.language.zfl.walk

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.lint.ZflLinter
import io.zenwave360.language.zfl.semantic.Severity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** spec:dsl-kotlin/flow-explorer#fx-r15: the lifecycle walk (spec:dsl-kotlin/state-machines#fv-r4) honours `noop` exits and state conditions. */
class ZflLifecycleWalkerNoopTest {

    private val stockZdl = """
        @aggregate
        @lifecycle(field: status, initial: RESERVED)
        entity Reservation { orderId String required unique  status ReservationStatus }
        enum ReservationStatus { RESERVED, CONFIRMED, RELEASED }
        input StockInput { orderId String }
        service StockService for (Reservation) {
            @transition(to: RESERVED)
            reserve(StockInput) Reservation
            @transition(from: RESERVED, to: CONFIRMED)
            confirm(StockInput) Reservation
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
            @transition(from: STARTED, to: DONE)
            settle(PayInput) Payment
            getPayment(PayInput) Payment?
        }
    """

    /** Go: reserve, pay, settle, confirm; the timer runs expire, with the lines [expire], before pay, settle or confirm (steps 1 to 3). */
    private fun walk(expire: String, confirm: String = "", more: String = ""): ZflVariantWalk {
        val zfl = """
            systems {
                Stock { service StockService { commands: reserve, confirm, release, expire } }
                Pay { service PayService { commands: pay, settle, getPayment } }
            }
            flow PayFlow {
                view PayView by Reservation.orderId { Reservation Payment.orderId }
                start Go { orderId String }
                rules { smallAmount "the amount is small" }
                when Go do reserve {
                    service Stock.StockService
                    emits Reserved
                }
                when Reserved do pay {
                    service Pay.PayService
                    emits Paid
                }
                when Paid do settle {
                    service Pay.PayService
                    emits Settled
                }
                when Settled do confirm {
                    service Stock.StockService
                    $confirm
                    emits Confirmed
                }
                timer after Reserved "5 minutes" do expire {
                    service Stock.StockService
                    $expire
                    emits Expired
                }
                do getPayment { service Pay.PayService }
                $more
                end {
                    paid: Confirmed
                    expired: Expired
                }
            }
        """
        val result = ZflLinter().lint(zfl, "flow.zfl")
        assertEquals(emptyList(), result.diagnostics.filter { it.severity == Severity.ERROR }.map { it.message })
        val zdls = mapOf("Stock" to ZdlParser().parseModel(stockZdl), "Pay" to ZdlParser().parseModel(payZdl))
        return ZflLifecycleWalker().walk(result.model.flows.single(), zdls)!!.variants.single { it.outcome == "paid" }
    }

    /** The step of the timer in each walk where it fires, by the step it fires before. */
    private fun ZflVariantWalk.expired(): Map<Int, List<ZflWalkStep>> =
        walks.filter { it.timer != null }.groupBy({ it.timer!!.beforeStep }, { walk -> walk.steps.single { it.command == "expire" } })

    @Test
    fun aTimerWhoseNoopConditionHoldsChangesNothing() {
        // pay creates the payment (step 1): before it expire releases the reservation, after it the noop owns the end
        val walk = walk("call getPayment returns Payment\non { Payment: not none } noop(\"payment owns the end\")")
        val expired = walk.expired()
        assertEquals(listOf("RELEASED"), expired.getValue(1).single().after)
        listOf(2, 3).forEach { before ->
            assertEquals(listOf("RESERVED"), expired.getValue(before).single().after)
            assertEquals(emptyList(), expired.getValue(before).single().transitions)
        }
        assertEquals(setOf(listOf("CONFIRMED"), listOf("RELEASED")), walk.walks.map { it.atRest.getValue("Reservation") }.toSet())
        // only the firing before pay leaves confirm a released reservation
        assertEquals(listOf(1), walk.findings.filter { it.check == ZflWalkCheck.COMMAND_IN_WRONG_STATE }.map { it.timer!!.beforeStep })
        // without the noop every firing releases it
        assertEquals(setOf(listOf("RELEASED")), walk("").expired().values.flatten().map { it.after }.toSet())
    }

    @Test
    fun aVariantThatAConditionTurnsIntoANoopIsNotWalked() {
        // once released, confirm is a noop and the variant does not go on to Confirmed: no walk with the firing
        val walk = walk("", confirm = "on { Reservation: RELEASED } noop")
        assertEquals(listOf(null), walk.walks.map { it.timer })
        assertEquals(emptyList(), walk.findings)
        assertTrue(!walk.boundReached)
        // the other way round, only a firing lets the variant go on
        assertEquals(listOf(1, 2, 3), walk("", confirm = "on { Reservation: RESERVED } noop").walks.map { it.timer?.beforeStep })
        // a condition that holds on every way: the variant cannot happen
        assertEquals(emptyList(), walk("", confirm = "on { Payment: DONE } noop").walks)
    }

    @Test
    fun aRuleGoesBothWays() {
        val expired = walk("on rules(smallAmount) noop").expired()
        assertEquals(setOf(listOf("RESERVED"), listOf("RELEASED")), expired.getValue(1).map { it.after }.toSet())
    }

    @Test
    fun aNoopKeepsACallToAnotherBoundedContextAndUndoesTheOnesToItsOwn() {
        val release = "do release {\nservice Stock.StockService\nemits Released\n}"
        val walk = walk("call release\ncall settle\non { Reservation: RELEASED } noop(\"late\")", more = release)
        // before settle (step 2): release is undone; settle is not, so its event runs confirm and settle of the variant finds the payment DONE
        val fired = walk.walks.single { it.timer?.beforeStep == 2 }
        val steps = fired.steps.filter { it.kind == ZflWalkStepKind.TIMER }
        assertEquals(listOf("expire" to listOf("RESERVED"), "release" to listOf("RESERVED"), "settle" to listOf("DONE"), "confirm" to listOf("CONFIRMED")), steps.map { it.command to it.after })
        assertEquals(mapOf("Reservation" to listOf("CONFIRMED"), "Payment" to listOf("DONE")), fired.atRest)
    }

    @Test
    fun aCallThatDoesNothingBringsNone() {
        // settle does nothing before the payment exists (step 1) or when it is DONE (step 3): the call brings none
        val expired = walk("call settle returns Payment\non { Payment: none } noop").expired()
        assertEquals(listOf("RESERVED"), expired.getValue(1).single().after)
        assertEquals(listOf("RELEASED"), expired.getValue(2).single().after)
        assertEquals(listOf("RESERVED"), expired.getValue(3).single().after)
    }

    /** Owner, 2026-12-22 (spec:dsl-kotlin/flow-explorer#fx-r16, FX-D16): "`call X returns M`, when X ends in a `noop`, brings M as it is, not `none`". */
    @Test
    fun aCallThatEndsInANoopBringsTheMemberAsItIs() {
        val release = "do release {\nservice Stock.StockService\nnoop\n}"
        // before pay (step 1) the reservation is RESERVED, so the condition on none does not hold and expire goes on
        assertEquals(listOf("RELEASED"), walk("call release returns Reservation\non { Reservation: none } noop", more = release).expired().getValue(1).single().after)
        assertEquals(listOf("RESERVED"), walk("call release returns Reservation\non { Reservation: RESERVED } noop", more = release).expired().getValue(1).single().after)
    }

    /** Owner, 2026-12-22 (spec:dsl-kotlin/flow-explorer#fx-r16, FX-D16): the events of a call a `noop` may undo "are emitted if the change stays, and never if it is undone". */
    @Test
    fun whatListensToACallRunsOnlyWhenNoNoopUndidIt() {
        /** The payment at rest when the timer fires before confirm: pay listens to the event of release. */
        fun payment(noop: String, emits: String = "emits Expired"): Set<List<String>> {
            val zfl = """
                systems { Stock { service StockService { commands: reserve, confirm, release, late } } Pay { service PayService { commands: pay } } }
                flow HeldFlow {
                    view V by Reservation.orderId { Reservation Payment.orderId }
                    start Go { orderId String }
                    when Go do reserve { service Stock.StockService emits Reserved }
                    when Reserved do confirm { service Stock.StockService emits Confirmed }
                    timer after Reserved "5 minutes" do late {
                        service Stock.StockService
                        call release
                        $noop
                        $emits
                    }
                    do release { service Stock.StockService emits Released }
                    when Released do pay { service Pay.PayService emits Paid }
                    end { confirmed: Confirmed ${if (emits.isEmpty()) "" else "expired: Expired"} paid: Paid }
                }
            """
            val result = ZflLinter().lint(zfl, "flow.zfl")
            assertEquals(emptyList(), result.diagnostics.filter { it.severity == Severity.ERROR }.map { it.message })
            val zdls = mapOf("Stock" to ZdlParser().parseModel(stockZdl), "Pay" to ZdlParser().parseModel(payZdl))
            val walk = ZflLifecycleWalker().walk(result.model.flows.single(), zdls)!!.variants.single { it.outcome == "confirmed" }
            return walk.walks.filter { it.timer?.beforeStep == 1 }.onEach { walk -> assertTrue(walk.steps.count { it.command == "pay" } <= 1) }.map { it.atRest.getValue("Payment") }.toSet()
        }
        assertEquals(setOf(listOf("none")), payment("on { Reservation: RELEASED } noop"))
        assertEquals(setOf(listOf("STARTED")), payment("on { Reservation: RESERVED } noop"))
        // each event once, though a command that emits nothing itself ends with what its call emits
        assertEquals(setOf(listOf("STARTED")), payment("", ""))
        // a call in a step of the variant, undone by the noop of the command between the two
        fun nested(noop: String) = walk("", confirm = "call nest", more = "do nest {\nservice Stock.StockService\ncall hold\n$noop\nemits response Nested\n}\ndo hold {\nservice Stock.StockService\nemits Held\n}\nwhen Held do refund { service Pay.PayService }")
            .walks.map { walk -> walk.steps.any { it.command == "refund" } }.toSet()
        assertEquals(setOf(false), nested("on { Payment: not none } noop"))
        assertEquals(setOf(true), nested("on { Payment: none } noop"))
    }

    /** How often what listens to Held runs in each walk, when confirm calls nest, with the lines [nest], and hold has the lines [hold]. */
    private fun heldHeard(nest: String, hold: String = "emits Held"): Set<Int> =
        walk("", confirm = "call nest", more = "do nest {\nservice Stock.StockService\n$nest\n}\ndo hold {\nservice Stock.StockService\n$hold\n}\nwhen Held do refund { service Pay.PayService }")
            .walks.map { walk -> walk.steps.count { it.command == "refund" } }.toSet()

    @Test
    fun aCommandOfAVariantThatEndsInACallAndANoopAsksItsCondition() {
        // nest emits nothing itself, so the variant shows it with the event of hold (spec:dsl-kotlin/flow-explorer#fx-r15)
        assertEquals(setOf(0), heldHeard("call hold\non { Payment: not none } noop"))
        assertEquals(setOf(1), heldHeard("call hold\non { Payment: none } noop"))
        // nor has it an `@outcome` of its own
        listOf("not none" to 0, "none" to 1).forEach { (payment, times) -> assertEquals(setOf(times), heldHeard("call hold\non { Payment: $payment } noop", hold = "@outcome(held)\nemits Held")) }
        // the same below another command that emits nothing
        val inner = "call inner\n}\ndo inner {\nservice Stock.StockService\ncall hold\n"
        assertEquals(setOf(0), heldHeard("${inner}on { Payment: not none } noop"))
        assertEquals(setOf(1), heldHeard("${inner}on { Payment: none } noop"))
    }

    @Test
    fun whatListensToACallOfACommandThatEmitsNothingRunsOnce() {
        assertEquals(setOf(1), heldHeard("call hold"))
        assertEquals(setOf(1), heldHeard("call hold\nemits response Nested"))
    }

    @Test
    fun aVariantThatFollowsAnEventANoopUndoesIsNotWalked() {
        // confirm ends with what hold emits, which is how the variant goes on: where a noop takes that back it does not
        fun walks(condition: String): Int {
            val zfl = """
                systems { Stock { service StockService { commands: reserve, hold, nest, confirm } } }
                flow GoneFlow {
                    view V by Reservation.orderId { Reservation }
                    start Go { orderId String }
                    when Go do reserve { service Stock.StockService call nest }
                    do nest { service Stock.StockService call hold on { Reservation: $condition } noop }
                    do hold { service Stock.StockService emits Held }
                    when Held do confirm { service Stock.StockService emits Confirmed }
                    end { confirmed: Confirmed }
                }
            """
            val result = ZflLinter().lint(zfl, "flow.zfl")
            assertEquals(emptyList(), result.diagnostics.filter { it.severity == Severity.ERROR }.map { it.message })
            return ZflLifecycleWalker().walk(result.model.flows.single(), mapOf("Stock" to ZdlParser().parseModel(stockZdl)))!!.variants.single().walks.size
        }
        assertEquals(listOf(1, 0), listOf("RELEASED", "none").map(::walks))
    }

    /** Go: reserve, which goes on only past [condition]; the view has a `[]` member that nothing creates. */
    private fun many(condition: String): ZflVariantWalk {
        val zfl = """
            systems { Stock { service StockService { commands: confirm } } }
            flow ManyFlow {
                view V by Payment.orderId { Payment Reservation[].orderId }
                start Go { orderId String }
                when Go do check {
                    service Stock.StockService
                    on { Reservation: $condition } noop
                    emits Checked
                }
                when Checked do reserve {
                    service Stock.StockService
                    emits Reserved
                }
                end { reserved: Reserved }
            }
        """
        val zdls = mapOf("Stock" to ZdlParser().parseModel(stockZdl), "Pay" to ZdlParser().parseModel(payZdl))
        return ZflLifecycleWalker().walk(ZflLinter().lint(zfl, "flow.zfl").model.flows.single(), zdls)!!.variants.single()
    }

    @Test
    fun anyAsksForAnInstanceAndNoneNeedsNoOne() {
        // no reservation yet: no instance holds anything (spec:dsl-kotlin/flow-explorer#fx-r15), while without `any` the member is none
        assertEquals(1, many("any none").walks.size)
        assertEquals(1, many("any RESERVED").walks.size)
        assertEquals(0, many("not any none").walks.size)
        assertEquals(0, many("not any RESERVED").walks.size)
        assertEquals(0, many("none").walks.size)
    }

    @Test
    fun aTimerWhoseCallDoesNothingDoesNotGoOnWithItsAnswer() {
        // release answers Freed only where it leaves RESERVED: a timer that finds the reservation CONFIRMED gets no answer (spec:dsl-kotlin/flow-explorer#fx-r16)
        val zfl = """
            systems { Stock { service StockService { commands: reserve, confirm, release, expire } } Pay { service PayService { commands: pay } } }
            flow LateFlow {
                view V by Reservation.orderId { Reservation Payment.orderId }
                start Go { orderId String }
                when Go do reserve { service Stock.StockService emits Reserved }
                when Reserved do confirm { service Stock.StockService emits Confirmed }
                when Confirmed do audit { service Stock.StockService emits Audited }
                timer after Reserved "5 minutes" do late {
                    service Stock.StockService
                    call release
                    on Freed emits Expired
                }
                do release { service Stock.StockService response Freed }
                when Expired do pay { service Pay.PayService emits Paid }
                end { audited: Audited paid: Paid }
            }
        """
        val model = ZflLinter().lint(zfl, "flow.zfl")
        assertEquals(emptyList(), model.diagnostics.filter { it.severity == Severity.ERROR }.map { it.message })
        val answering = stockZdl.replace("release(StockInput) Reservation", "release(StockInput) Freed").replace("service StockService", "output Freed { orderId String }\n        service StockService")
        val zdls = mapOf("Stock" to ZdlParser().parseModel(answering), "Pay" to ZdlParser().parseModel(payZdl))
        val walk = ZflLifecycleWalker().walk(model.model.flows.single(), zdls)!!.variants.single { it.outcome == "audited" }
        fun fired(before: Int) = walk.walks.filter { it.timer?.beforeStep == before }.map { it.atRest.getValue("Payment") }.toSet()
        // before confirm release answers, and pay runs; after it release does nothing
        assertEquals(setOf(listOf("STARTED")), fired(1))
        assertEquals(setOf(listOf("none")), fired(2))
    }

    /** One: first, close; Two: second, close. Both emit Started, so the two run the same close; [toFirst] and [toSecond] say what it finds. */
    private fun similar(toFirst: String, toSecond: String, first: String = "", close: String = ""): List<ZflVariantWalk> {
        val zdl = """
            @aggregate
            @lifecycle(field: status, initial: DRAFT)
            entity Doc { orderId String required unique  status DocStatus }
            enum DocStatus { DRAFT, LEFT, RIGHT }
            input DocInput { orderId String }
            service DocService for (Doc) {
                @transition(to: $toFirst)
                first(DocInput) Doc
                @transition(to: $toSecond)
                second(DocInput) Doc
                @transition(from: DRAFT, to: DRAFT)
                close(DocInput) Doc
            }
        """
        val zfl = """
            systems { Docs { service DocService { commands: first, second, close } } }
            flow DocFlow {
                view V by Doc.orderId { Doc }
                start One { orderId String }
                start Two { orderId String }
                rules { smallAmount "the amount is small" }
                when One do first { service Docs.DocService $first emits Started }
                when Two do second { service Docs.DocService emits Started }
                when Started do close { service Docs.DocService $close emits Closed }
                end { closed: Closed }
            }
        """
        val result = ZflLinter().lint(zfl, "flow.zfl")
        assertEquals(emptyList(), result.diagnostics.filter { it.severity == Severity.ERROR }.map { it.message })
        return ZflLifecycleWalker().walk(result.model.flows.single(), mapOf("Docs" to ZdlParser().parseModel(zdl)))!!.variants
    }

    @Test
    fun theSameCommandInStatesThatDifferOnlyInTheirOrderIsWalkedInEach() {
        val variants = similar(toFirst = "[LEFT, RIGHT]", toSecond = "[RIGHT, LEFT]")
        assertEquals(listOf(listOf("LEFT", "RIGHT"), listOf("RIGHT", "LEFT")), variants.map { it.walks.single().steps.last().before })
        assertEquals(listOf(listOf("LEFT", "RIGHT"), listOf("RIGHT", "LEFT")), variants.map { it.findings.single().states })
        assertEquals(variants.map { it.variantId to it.title }, variants.map { variant -> variant.findings.single().let { it.variantId to it.variantTitle } })
        assertEquals(2, variants.map { it.variantId }.distinct().size)
    }

    @Test
    fun theSameCommandInTheSameStatesIsWalkedApartWhenARuleWasNotTheSame() {
        // the document is DRAFT either way after first, but close goes on only where the amount was not small; first has a variant per line
        fun walks(close: String) = similar("DRAFT", "DRAFT", first = "on rules(smallAmount) emits Started", close = close).map { variant -> variant.walks.first().steps.first().command to variant.walks.size }
        assertEquals(listOf("first" to 1, "first" to 1, "second" to 1), walks(close = "on rules(smallAmount) noop"))
        // where close does not ask, both are walks
        assertEquals(listOf("first" to 2, "first" to 2, "second" to 1), walks(close = ""))
    }
}
