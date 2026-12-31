package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.explore.ExplorerFixtures.parse
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * spec:dsl-kotlin/flow-explorer#fx-r16: only a `noop` undoes, and only what its own command changed in its own bounded context, where the
 * member, or the instance, still has the value the command left. The command `go` runs its lines while other steps run in between.
 */
class ZflNoopUndoTest {

    private fun stockZdl(box: String, many: Boolean) = """
        @aggregate
        @lifecycle(field: status, initial: RESERVED)
        entity Reservation { orderId String required unique  status ReservationStatus }
        enum ReservationStatus { RESERVED, RELEASING, RELEASED, CANCELLED }
        @aggregate
        @lifecycle(field: status, initial: FREE)
        entity Shelf { orderId String required unique  status ShelfStatus }
        enum ShelfStatus { FREE, USED }
        @aggregate
        @lifecycle(field: status, initial: $box)
        entity Box { orderId String required unique  status BoxStatus }
        enum BoxStatus { SHUT, OPEN }
        input StockInput { orderId String }
        service StockService for (Reservation) {
            ${if (many) "@transition(to: RESERVED)\nadd(StockInput) Reservation" else ""}
            @transition(from: RESERVED, to: RELEASING)
            @transition(from: RELEASING, to: RELEASED)
            slow(StockInput) Reservation
            @transition(from: RESERVED, to: RELEASED)
            release(StockInput) Reservation
            @transition(from: RELEASING, to: CANCELLED)
            cancel(StockInput) Reservation
            @transition(from: CANCELLED, to: RESERVED)
            restore(StockInput) Reservation
        }
        service ShelfService for (Shelf) {
            @transition(from: FREE, to: USED)
            use(StockInput) Shelf
            @transition(from: USED, to: FREE)
            clear(StockInput) Shelf
        }
        service BoxService for (Box) {
            @transition(from: SHUT, to: OPEN)
            go(StockInput) Box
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
            getPayment(PayInput) Payment?
        }
    """

    private fun other(command: String, body: String, on: String = "Go") = "when $on do $command {\nservice Stock.StockService\n$body\n}\n"

    /** With `rowChaining=steps`, the way a command stops in the middle here: its rows run in steps of their own (spec:dsl-kotlin/flow-explorer#fx-g9). */
    private fun explore(lines: String, others: String = "", box: String = "SHUT", many: Boolean = false, semantics: Semantics = Semantics(), end: String = "", nested: String = ""): ZflStartExploration {
        val body = if (many) other("seed", "call add\nemits Seeded") + other("go", "$lines\nemits Done", "Seeded") + "do add { service Stock.StockService }\n" else other("go", "$lines\nemits Done")
        // an event is an end when some command emits it
        val ends = listOf("Freed", "Slowed", "Used", "Paid", "Cancelled", "Restored", "Cleared", "UsedToo").filter { it in listOf("Freed", "Slowed", "Used", "Paid") || "emits $it" in others }
        val zfl = """
            systems {
                Stock {
                    service StockService { commands: go, slow, release, cancel, restore, add, seed, nest, more, useToo }
                    service ShelfService { commands: use, clear }
                }
                Pay { service PayService { commands: pay, getPayment } }
            }
            flow F {
                view V by Reservation.orderId { Reservation${if (many) "[].orderId" else ""} Shelf.orderId Box.orderId Payment.orderId }
                start Go { orderId String }
                $body
                do slow { service Stock.StockService  emits Slowed }
                do release { service Stock.StockService  emits Freed }
                do use { service Stock.ShelfService  emits Used }
                do pay { service Pay.PayService  emits Paid }
                do getPayment { service Pay.PayService }
                $nested
                $others
                end { done: Done
                    ${end.ifEmpty { "freed: ${ends.joinToString()}" }}
                }
            }
        """
        val start = ZflFlowExplorer(semantics.copy(rowChaining = RowChaining.STEPS), enabled = setOf("E3")).explore(parse(zfl), mapOf("Stock" to ZdlParser().parseModel(stockZdl(box, many)), "Pay" to ZdlParser().parseModel(payZdl))).starts.single()
        assertEquals(emptyList(), start.incomplete)
        val left = start.steps.map { it.from }.toSet()
        assertEquals(emptyList(), start.states.filter { !it.atRest && it.id !in left }.map { it.id })
        return start
    }

    private fun ZflStartExploration.rest(member: String) = atRest.map { it.members.getValue(member) }.toSet()

    @Test
    fun aNoopLeavesTheValueAnotherStepGaveToAMemberItsCommandChanged() {
        val start = explore("call slow\non { Reservation: not RESERVED } noop", other("cancel", "emits Cancelled"), end = "cancelled: Cancelled { Reservation: [CANCELLED, RESERVED] }\nfreed: Slowed")
        // cancel comes between the two rows, or finds the reservation RESERVED and does nothing
        assertEquals(setOf("CANCELLED", "RESERVED"), start.rest("Reservation"))
        assertEquals(setOf("CANCELLED"), start.atRest.filter { "Cancelled" in it.ends }.map { it.members["Reservation"] }.toSet())
    }

    @Test
    fun aNoopLeavesTheInstancesAnotherStepCreatedOrChanged() {
        val created = explore("call slow\non { Reservation: any RELEASED } noop", other("more", "call add", "Seeded"), many = true)
        assertEquals(setOf("[RESERVED, RESERVED]"), created.rest("Reservation"))
        val cancelled = explore("call slow\non { Reservation: not none } noop", other("cancel", "emits Cancelled", "Seeded"), many = true)
        assertEquals(setOf("[CANCELLED]", "[RESERVED]"), cancelled.rest("Reservation"))
    }

    @Test
    fun aStepThatFindsNoRowUndoesNothingOfTheStepsBefore() {
        // the box is OPEN, so go finds no row after its second step: the shelf was USED, and Used said so, in the first
        val start = explore("call use\ncall slow\non { Reservation: RESERVED } emits Paid", box = "OPEN", end = "used: Used { Shelf: USED }\nfreed: Slowed, Paid")
        assertEquals(emptyList(), start.findings.map { it.message })
        assertEquals(setOf("USED"), start.rest("Shelf"))
    }

    @Test
    fun theEventsHeldForANoopAreEmittedWhenItsCommandFindsNoRowInstead() {
        val start = explore("call use\ncall slow\non { Payment: DONE } noop", box = "OPEN")
        assertEquals(setOf("USED"), start.rest("Shelf"))
        assertEquals(1, start.steps.flatMap { it.emits }.count { it == "Used" })
        // and while they wait, the state says so (spec:dsl-kotlin/flow-explorer#fx-r17)
        val waiting = start.states.flatMap { it.chosen }.single()
        assertEquals(listOf("use"), waiting.held)
        assertEquals(listOf("use: Shelf FREE→USED", "slow: Reservation RESERVED→RELEASING"), waiting.changes)
        assertEquals(mapOf("Reservation" to "RESERVED", "Shelf" to "FREE"), waiting.undo)
    }

    @Test
    fun aNoopOfACommandCalledUndoesOnlyWhatThatOneDid() {
        val nested = "do nest {\nservice Stock.StockService\ncall slow\non { Reservation: RELEASED } noop\n}"
        val start = explore("call use\ncall nest", nested = nested)
        assertEquals(setOf("USED") to setOf("RESERVED"), start.rest("Shelf") to start.rest("Reservation"))
        assertEquals(setOf("Used", "Done"), start.steps.flatMap { it.emits }.toSet())
    }

    // ---- the invariants, over random lines and random steps in between

    private val own = setOf("go", "slow", "release", "use")

    /** What the steps of `go` did on the way to a state: its changes in order, and its events. */
    private data class Ledger(val changes: List<Triple<String, String, String>> = emptyList(), val events: Set<String> = emptySet(), val noop: Boolean = false)

    private val forward = setOf(
        Triple("Shelf", "FREE", "USED"), Triple("Box", "SHUT", "OPEN"), Triple("Payment", "none", "STARTED"),
        Triple("Reservation", "RESERVED", "RELEASING"), Triple("Reservation", "RELEASING", "RELEASED"), Triple("Reservation", "RESERVED", "RELEASED"),
    )

    /** Follows every way through [start], with what `go` did on it, and returns how many times a `noop` undid something. */
    private fun check(start: ZflStartExploration, stale: Boolean, case: String): Int {
        val states = start.states.associateBy { it.id }
        val steps = start.steps.groupBy { it.from }
        val seen = mutableSetOf("s0" to Ledger())
        val queue = ArrayDeque(seen)
        var undone = 0
        while (queue.isNotEmpty()) {
            val (at, ledger) = queue.removeFirst()
            val before = states.getValue(at)
            if (before.atRest && !ledger.noop) {
                assertEquals(ledger.changes.any { it.first == "Shelf" }, "Used" in ledger.events, "$case: Used of a change that stays, at $at")
                assertEquals(ledger.changes.any { it.third == "RELEASED" }, "Slowed" in ledger.events || "Freed" in ledger.events, "$case: Slowed or Freed of a change that stays, at $at")
            }
            steps[at].orEmpty().forEach { step ->
                val changes = step.diff.map { (member, diff) -> Triple(member, diff.substringBefore("→"), diff.substringAfter("→")) }
                val next = when {
                    step.command !in own -> ledger
                    step.noop == null -> {
                        assertTrue(changes.all { it in forward }, "$case: only a noop undoes, but ${step.command} did $changes")
                        ledger.copy(changes = ledger.changes + changes, events = ledger.events + step.emits)
                    }
                    else -> {
                        val after = states.getValue(step.to).members
                        listOf("Reservation", "Shelf", "Box").forEach { member ->
                            val expected = ledger.changes.filter { it.first == member }.foldRight(before.members.getValue(member)) { (_, from, to), now -> if (now == to) from else now }
                            assertEquals(expected, after[member], "$case: $member after the noop at $at, where go did ${ledger.changes}")
                            if (expected != before.members[member]) undone++
                        }
                        if (before.members["Payment"] != "none") assertEquals(before.members["Payment"], after["Payment"], "$case: another bounded context")
                        val events = ledger.events + step.emits
                        // an event emitted at a stale read is out already
                        if (!stale) assertEquals(emptySet(), events - "Paid", "$case: events of what the noop undid")
                        ledger.copy(events = events, noop = true)
                    }
                }
                if (seen.add(step.to to next)) queue += step.to to next
            }
        }
        return undone
    }

    @Test
    fun whateverRunsInBetweenANoopUndoesItsOwnChangesAndNothingElse() {
        val random = Random(20261221)
        val calls = listOf("call use", "call slow", "call slow", "call release", "call pay", "call getPayment returns Payment")
        val noops = listOf("Reservation: RELEASED", "Reservation: not RESERVED", "Reservation: CANCELLED", "Shelf: USED", "Shelf: FREE", "Payment: none", "Payment: not none").map { "on { $it } noop" }
        val others = listOf(
            other("cancel", "emits Cancelled"), other("cancel", "emits Cancelled") + other("restore", "emits Restored", "Cancelled"), other("useToo", "call use\nemits UsedToo"), other("clear", "emits Cleared").replace("StockService", "ShelfService"),
        )
        var undone = 0
        repeat(60) { round ->
            val lines = (List(random.nextInt(2, 5)) { calls.random(random) }.let { it.take(1) + (it.drop(1) + noops.random(random)).shuffled(random) } + listOf(noops.random(random)).take(random.nextInt(2))).joinToString("\n")
            val between = others.shuffled(random).take(random.nextInt(4)).let { picked -> if (others[1] in picked) picked - others[0] else picked }.joinToString("")
            val box = if (random.nextBoolean()) "SHUT" else "OPEN"
            val stale = random.nextInt(3) == 0
            val start = explore(lines, between, box, semantics = Semantics(crossContextRead = if (stale) CrossContextRead.STALE else CrossContextRead.ATOMIC))
            undone += check(start, stale, "round $round, box $box, stale $stale\n$lines\n$between")
            ZflStateGraphJsonTest.assertDistinct(start)
        }
        assertTrue(undone > 40, "only $undone")
    }

    @Test
    fun whateverRunsInBetweenANoopKeepsEveryInstanceOfTheOthers() {
        val between = listOf(other("more", "call add", "Seeded"), other("cancel", "emits Cancelled", "Seeded"), other("release2", "call add\ncall add", "Seeded"))
        (0 until 8).forEach { picked ->
            listOf("call slow\non { Reservation: not none } noop", "call use\ncall slow\ncall use\non { Reservation: not none } noop", "call release\ncall slow\non { Reservation: not none } noop").forEach { lines ->
                val chosen = between.filterIndexed { index, _ -> picked shr index and 1 == 1 }
                val start = explore(lines, chosen.joinToString(""), many = true)
                val count = 1 + listOf(1, 0, 2).filterIndexed { index, _ -> picked shr index and 1 == 1 }.sum()
                start.atRest.forEach { state ->
                    val instances = state.memberStates.getValue("Reservation")
                    assertEquals(count, instances.size, "$lines\n$chosen: $instances")
                    assertTrue(instances.all { it == "RESERVED" || it == "CANCELLED" }, "$lines\n$chosen: $instances")
                    assertEquals("FREE", state.members["Shelf"])
                }
                start.steps.filter { it.noop != null }.forEach { step ->
                    fun cancelled(id: String) = start.states.single { it.id == id }.memberStates.getValue("Reservation").count { it == "CANCELLED" }
                    assertEquals(cancelled(step.from), cancelled(step.to))
                }
            }
        }
    }
}
