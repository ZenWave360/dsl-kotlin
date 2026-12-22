package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.explore.ExplorerFixtures.authorize
import io.zenwave360.language.zfl.explore.ExplorerFixtures.explore
import io.zenwave360.language.zfl.explore.ExplorerFixtures.flow
import io.zenwave360.language.zfl.explore.ExplorerFixtures.happy
import io.zenwave360.language.zfl.explore.ExplorerFixtures.happyEnd
import io.zenwave360.language.zfl.explore.ExplorerFixtures.lineOf
import io.zenwave360.language.zfl.explore.ExplorerFixtures.parse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** spec:dsl-kotlin/flow-explorer#fx-r19: the story of each check, on small fixtures. */
class ZflFindingStoriesTest {

    private fun story(zfl: String, check: String, subject: String? = null): ZflStory {
        val exploration = explore(zfl, enabled = setOf(check))
        val found = (exploration.starts.flatMap { it.findings } + exploration.findings).filter { subject == null || it.subject == subject }
        return found.first().story!!
    }

    private val race = """
        when PaymentAuthorized do capturePayment {
            service Shop.PaymentService
            emits PaymentCaptured
        }
        when PaymentAuthorized do cancelOrder {
            service Shop.OrderService
            emits OrderCancelled
        }
    """
    private val raceEnd = "completed: PaymentCaptured { Payment: CAPTURED }\ncancelled: OrderCancelled { Payment: VOIDED }"

    @Test
    fun e1TheFlowStopsWithNoEnd() {
        val s = story(flow(happy, "completed: PaymentCaptured"), "E1")
        assertEquals("the flow stops with no end reached, while Order CANCELLED, Payment DECLINED, Notification [SENT]", s.what)
        assertEquals("placeOrder → authorizePayment → cancelOrder", s.how)
        assertEquals("one of the ends: completed", s.expected)
    }

    @Test
    fun e2TwoEndsAreReached() {
        val zfl = flow(authorize + race, raceEnd)
        val s = story(zfl, "E2")
        assertTrue(s.what.startsWith("the flow reaches ") && "completed" in s.what && "cancelled" in s.what, s.what)
        assertTrue(s.how.startsWith("placeOrder → authorizePayment → "), s.how)
        assertEquals("one end only: the ends are exclusive", s.expected)
    }

    @Test
    fun e3AnEndWithAMemberInAWrongState() {
        val zfl = flow(authorize + race, raceEnd)
        val s = story(zfl, "E3")
        assertEquals("cancelled is reached while Payment is CAPTURED", s.what)
        assertTrue(s.how.startsWith("placeOrder → authorizePayment"), s.how)
        assertEquals("Payment in [VOIDED], as the end of line ${lineOf(zfl, "cancelled: OrderCancelled")} says", s.expected)
    }

    @Test
    fun e4ALoopWithNoWayToRest() {
        val found = ZflCheckFinding("E4", "m", 1, "s1", story = ZflStoryParts("b → c go round and round, and no state at rest can be reached from them", "a way out of the loop, to a state at rest"))
        val s = ZflFindingStories.tell("E4", found.message, found.story, emptyList(), false)
        assertEquals("right after the start", s.how)
        assertEquals("a way out of the loop, to a state at rest", s.expected)
        // and the check itself tells it
        fun state(id: String, rest: Boolean) = ZflExploredState(id, emptyMap(), emptyList(), emptyList(), emptyList(), rest, true)
        fun step(from: String, to: String, command: String, line: Int) =
            ZflExploredStep(from, to, ZflStepKind.DELIVERY, command, "E", line, emptyList(), emptyList(), emptyMap(), emptyList(), emptyList())
        val start = ZflStartExploration(
            "S", 1, ZflExplorationResult.EXPLORED, emptyList(),
            listOf(state("s0", false), state("s1", false), state("s2", false), state("s3", true)),
            listOf(step("s0", "s1", "a", 10), step("s1", "s2", "b", 20), step("s2", "s1", "c", 30), step("s0", "s3", "d", 40)),
            false, emptyList(), true, step("s0", "s0", "x", 1), mapOf("s1" to 0, "s2" to 1, "s3" to 3),
        )
        val told = ZflBuiltInChecks(parse(flow(happy, happyEnd)), setOf("E4")).check(start).single().story!!
        assertEquals("b → c go round and round, and no state at rest can be reached from them", told.what)
    }

    @Test
    fun e5ACommandOutsideEveryFrom() {
        val body = """
            when OrderPlaced do authorizePayment {
                service Shop.PaymentService
                @outcome(ok)
                emits PaymentOk
            }
            when PaymentOk do capturePayment {
                service Shop.PaymentService
                emits PaymentCaptured
            }
        """
        val s = story(flow(body, "captured: PaymentCaptured { Payment: CAPTURED }"), "E5")
        assertEquals("capturePayment runs while Payment is DECLINED", s.what)
        assertEquals("placeOrder → authorizePayment → capturePayment", s.how)
        assertEquals("Payment in one of AUTHORIZED", s.expected)
    }

    @Test
    fun e6WhatNoTraceReaches() {
        val zfl = flow(
            happy, happyEnd + "\nexpired: OrderExpired",
            """
            timer after NeverEmitted "1 minute" do cancelOrder {
                service Shop.OrderService
                emits OrderExpired
            }
            """,
        )
        val s = story(zfl, "E6", "end:expired")
        assertEquals("end expired is never reached", s.what)
        assertEquals("no trace of any start reaches it", s.how)
        assertEquals("a trace that reaches this end", s.expected)
    }

    @Test
    fun e7AnEventNobodyConsumesAndAResponseNobodyDeclares() {
        val orphan = flow(happy.replace("when OrderConfirmed do capturePayment", "when PaymentAuthorized do capturePayment"), happyEnd)
        val s = story(orphan, "E7", "emit:OrderConfirmed")
        assertEquals("OrderConfirmed is emitted by confirmOrder and nobody listens", s.what)
        assertEquals("placeOrder → authorizePayment → confirmOrder", s.how.substringBefore(" → capturePayment"))
        assertEquals("a `when OrderConfirmed`, or OrderConfirmed as an end", s.expected)

        val callee = """
            when PaymentAuthorized do confirmOrder {
                service Shop.OrderService
                call notifyCustomer
                on CustomerNotified emits OrderConfirmed
                on NotificationFailed emits OrderFailed
            }
            do notifyCustomer {
                service Shop.NotificationService
                response CustomerNotified
            }
        """
        val parsed = io.zenwave360.language.zfl.lint.ZflLinter().lint(flow(authorize + callee, "done: OrderConfirmed\ncancelled: PaymentDeclined"), "flow.zfl").model.flows.single()
        val on = ZflFlowExplorer(enabled = setOf("E7")).explore(parsed, mapOf("Shop" to ZdlParser().parseModel(ExplorerFixtures.shopZdl)))
            .starts.flatMap { it.findings }.single { it.subject == "on:NotificationFailed" }.story!!
        assertEquals("confirmOrder waits for NotificationFailed from notifyCustomer, which never answers it", on.what)
        assertTrue("CustomerNotified" in on.expected, on.expected)
    }

    @Test
    fun e8ACommandOnAMemberThatDoesNotExistYet() {
        val body = """
            when OrderPlaced do capturePayment {
                service Shop.PaymentService
                emits PaymentCaptured
            }
            when PaymentCaptured do authorizePayment {
                service Shop.PaymentService
                @outcome(authorized)
                emits PaymentAuthorized
            }
        """
        val s = story(flow(body, "captured: PaymentAuthorized"), "E8")
        assertEquals("OrderPlaced runs capturePayment on Payment before it exists", s.what)
        assertEquals("placeOrder → capturePayment", s.how)
        assertEquals("Payment created first: capturePayment leaves only AUTHORIZED", s.expected)
    }

    @Test
    fun theStoryIsInTheJsonAndMessageStaysAsItWas() {
        val zfl = flow(authorize + race, raceEnd)
        val json = Json.parseToJsonElement(explore(zfl, enabled = setOf("E3")).toJson()).jsonObject
        val finding = json["starts"]!!.jsonArray.single().jsonObject["findings"]!!.jsonArray.single().jsonObject
        assertEquals("cancelled reached with Payment CAPTURED; expected [VOIDED]", finding["message"]!!.jsonPrimitive.content)
        assertEquals(listOf("what", "how", "expected"), finding["story"]!!.jsonObject.keys.toList())
        assertEquals(explore(zfl, enabled = setOf("E3")).toJson(), explore(zfl, enabled = setOf("E3")).toJson())
    }

    @Test
    fun aJoinThatOnlyWaitsIsNotToldAsItsCommandRunning() {
        fun step(command: String, join: String?) = ZflTraceStep("s1", ZflExploredStep("s0", "s1", ZflStepKind.DELIVERY, command, "A", 1, emptyList(), emptyList(), emptyMap(), emptyList(), emptyList(), join = join))
        assertEquals("close (waits for B) → close", ZflFindingStories.how(listOf(step("close", "waits for B"), step("close", null))))
    }
}
