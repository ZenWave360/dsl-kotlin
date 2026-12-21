package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zfl.explore.ExplorerFixtures.authorize
import io.zenwave360.language.zfl.explore.ExplorerFixtures.explore
import io.zenwave360.language.zfl.explore.ExplorerFixtures.flow
import io.zenwave360.language.zfl.explore.ExplorerFixtures.happy
import io.zenwave360.language.zfl.explore.ExplorerFixtures.happyEnd
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The explorer runs one delivery per `when` occurrence and one firing per `timer` block, with the body of that block
 * (spec:dsl-kotlin/flow-explorer#fx-s2), emits what synchronous callees emit, and stops the subtree of a silent run
 * (spec:dsl-kotlin/flow-explorer#fx-s6).
 */
class ZflFlowExplorerOccurrencesTest {

    private val retryZdl = """
        @aggregate
        @lifecycle(field: status, initial: PENDING)
        entity Job {
            jobId String required unique
            status JobStatus
        }
        enum JobStatus { PENDING, FAILED, ABANDONED }
        input JobInput { jobId String }
        service JobService for (Job) {
            @transition(from: [PENDING, FAILED], to: [FAILED, ABANDONED])
            runJob(JobInput) Job
        }
    """

    private val retryZfl = """
        systems { Shop { service JobService { commands: runJob } } }
        flow JobFlow {
            view JobView by Job.jobId { Job }
            start StartJob { jobId String }
            when StartJob, JobFailed do runJob {
                service Shop.JobService
                @outcome(failed)
                emits JobFailed
                @outcome(abandoned)
                emits JobAbandoned
            }
            end { abandoned: JobAbandoned { Job: ABANDONED } }
        }
    """

    @Test
    fun pastTheRetryBoundOnlyTheOutcomesThatLeaveTheCycleRun() {
        val start = explore(retryZfl, zdl = retryZdl).starts.single()
        assertEquals(ZflExplorationResult.EXPLORED, start.result)
        assertTrue(start.atRest.isNotEmpty() && start.atRest.all { it.members["Job"] == "ABANDONED" })
        // two runs may fail; the third can only abandon
        assertEquals(3, start.atRest.maxOf { rest -> start.traceTo(rest.id).count { it.step.command == "runJob" } })
        val third = start.steps.filter { it.command == "runJob" && it.from != "s1" && it.from != "s2" && it.from != "s0" }
        assertTrue(third.all { it.emits == listOf("JobAbandoned") })
    }

    @Test
    fun overlappingWhenBlocksOfOneCommandEachRunTheirOwnBodyAndATimerDoesNotRemoveTheOrdinaryConsumer() {
        val body = """
            when OrderPlaced do notifyCustomer {
                service Shop.NotificationService
                emits FirstNotice
            }
            when OrderPlaced do notifyCustomer {
                service Shop.NotificationService
                emits SecondNotice
            }
            when OrderPlaced do cancelOrder {
                service Shop.OrderService
                emits OrderCancelledNow
            }
        """
        val extra = """
            timer after OrderPlaced "1 minute" do cancelOrder {
                service Shop.OrderService
                emits OrderExpired
            }
        """
        val start = explore(flow(body, "done: FirstNotice", extra)).starts.single()
        assertEquals(setOf("FirstNotice", "SecondNotice", "OrderCancelledNow", "OrderExpired"), start.steps.flatMap { it.emits }.toSet() - "OrderPlaced")
        assertEquals(3, start.state("s1")!!.pending.size)
        assertEquals(setOf(listOf("FirstNotice"), listOf("SecondNotice")), start.steps.filter { it.from == "s1" && it.command == "notifyCustomer" }.map { it.emits }.toSet())
    }

    @Test
    fun theEventsOfASynchronousCalleeAreEmittedWithTheCallers() {
        val called = """
            when OrderPlaced do confirmOrder {
                service Shop.OrderService
                call notifyCustomer
                emits OrderConfirmed
            }
            do notifyCustomer {
                service Shop.NotificationService
                emits CustomerNotified
            }
            when CustomerNotified do capturePayment {
                service Shop.PaymentService
                emits PaymentCaptured
            }
        """
        val start = explore(flow(called, "captured: PaymentCaptured")).starts.single()
        assertEquals(listOf("OrderConfirmed", "CustomerNotified"), start.steps.first { it.command == "confirmOrder" }.emits)
        // CustomerNotified has a consumer, and it ran
        assertTrue(start.steps.any { it.command == "capturePayment" && it.trigger == "CustomerNotified" })
        assertTrue(start.atRest.any { "PaymentCaptured" in it.ends })
    }

    @Test
    fun aSilentCalleeStopsItsWholeSubtreeAndTheCallerGoesOnToEmit() {
        val silent = """
            when OrderPlaced do authorizePayment {
                service Shop.PaymentService
                @outcome(declined)
                emits PaymentDeclined
            }
            when PaymentDeclined do cancelOrder {
                service Shop.OrderService
                call capturePayment
                emits OrderCancelled
            }
            do capturePayment {
                service Shop.PaymentService
                call notifyCustomer
                emits PaymentCaptured
            }
            do notifyCustomer {
                service Shop.NotificationService
                emits CustomerNotified
            }
        """
        val nested = explore(flow(silent, "cancelled: OrderCancelled")).starts.single()
        val cancel = nested.steps.single { it.command == "cancelOrder" }
        // spec:dsl-kotlin/flow-explorer#fx-r15: the caller keeps its change and goes on, the callee emits nothing
        assertEquals(listOf("OrderCancelled"), cancel.emits)
        assertEquals(mapOf("Order" to "CREATED→CANCELLED"), cancel.diff)
        assertEquals(listOf("outsideFrom: capturePayment on Payment in DECLINED; no state change, no event"), cancel.assumed)
        // notifyCustomer is called by the silent capturePayment: it does not run
        assertEquals("none", nested.atRest.single().members["Notification"])
        assertTrue("command:notifyCustomer" !in cancel.flowNodes, "${cancel.flowNodes}")
        assertEquals(listOf("OrderCancelled"), nested.atRest.single().ends)
    }

    @Test
    fun aTimerFiresTheBodyOfItsOwnBlockAndAnAtTimerCrossesItsPolicyNode() {
        val timers = """
            timer after OrderPlaced "1 minute" do cancelOrder {
                service Shop.OrderService
                emits OrderExpired
            }
            timer after OrderPlaced "2 minutes" do cancelOrder {
                service Shop.OrderService
                emits OrderTimedOut
            }
        """
        val start = explore(flow(authorize, "expired: OrderExpired\ntimedOut: OrderTimedOut", timers)).starts.single()
        assertEquals(setOf(listOf("OrderExpired"), listOf("OrderTimedOut")), start.steps.filter { it.kind == ZflStepKind.TIMER }.map { it.emits }.filter { it.isNotEmpty() }.toSet())

        val at = """
            timer at Notification.orderId do cancelOrder {
                service Shop.OrderService
                emits OrderExpired
            }
        """
        val fired = explore(flow(happy, happyEnd + "\nexpired: OrderExpired", at)).starts.single().steps.first { it.kind == ZflStepKind.TIMER }
        assertTrue(fired.flowNodes.any { it.startsWith("policy:") && it.contains("cancelOrder") }, "${fired.flowNodes}")
        assertTrue(fired.flowEdges.any { it.startsWith("from[policy:") && it.contains("to[command:cancelOrder]") }, "${fired.flowEdges}")
    }

    @Test
    fun eventsOfOneEmitsLineAreEmittedTogetherAndSeparateLinesAreAlternatives() {
        val body = """
            when OrderPlaced do authorizePayment {
                service Shop.PaymentService
                emits PaymentAuthorized, PaymentAudited
            }
        """
        val together = explore(flow(body, "done: PaymentAuthorized")).starts.single()
        assertEquals(listOf("PaymentAuthorized", "PaymentAudited"), together.steps.single { it.command == "authorizePayment" }.emits)
        val lines = body.replace("emits PaymentAuthorized, PaymentAudited", "emits PaymentAuthorized\n emits PaymentAudited")
        val alternatives = explore(flow(lines, "done: PaymentAuthorized")).starts.single()
        assertEquals(setOf(listOf("PaymentAuthorized"), listOf("PaymentAudited")), alternatives.steps.filter { it.command == "authorizePayment" }.map { it.emits }.toSet())
    }

    @Test
    fun aStartWithAnAfterPatternTimeIsATimerOfTheOtherStartsAndOtherTimeTextsArePlainStarts() {
        val extra = """
            @time("10 minutes after OrderPlaced and not PaymentAuthorized or PaymentDeclined")
            start OrderExpiredStart {
                orderId String
            }
            @time("24 hours before the slot starts")
            start SlotReminder {
                orderId String
            }
            when OrderExpiredStart do cancelOrder {
                service Shop.OrderService
                emits OrderExpired
            }
        """
        val zfl = flow(happy, happyEnd + "\nexpired: OrderExpired", extra)
        val exploration = explore(zfl)
        assertEquals(listOf("PlaceOrder", "OrderExpiredStart", "SlotReminder"), exploration.starts.map { it.start })
        val placing = exploration.starts[0]
        val fired = placing.steps.filter { it.kind == ZflStepKind.TIMER }
        assertTrue(fired.isNotEmpty())
        assertTrue(fired.all { it.timer == "OrderExpiredStart" && it.trigger == "OrderPlaced" && it.emits == listOf("OrderExpiredStart") })
        placing.steps.filter { "PaymentAuthorized" in it.emits || "PaymentDeclined" in it.emits }.forEach { assertEquals(emptyList(), placing.state(it.to)!!.timers) }
        assertTrue(placing.atRest.any { "OrderExpired" in it.ends })
        // explored on its own the start is plain: it runs at once
        assertTrue(exploration.starts[1].steps.none { it.kind == ZflStepKind.TIMER })
        assertTrue(explore(zfl, Semantics(legacyTime = LegacyTime.OFF)).starts[0].steps.none { it.kind == ZflStepKind.TIMER })
    }

    @Test
    fun callsDeeperThanCallDepthAndOutcomesPastTheCapMakeTheStartIncompleteByName() {
        val called = """
            when OrderPlaced do confirmOrder {
                service Shop.OrderService
                call notifyCustomer
                emits OrderConfirmed
            }
            do notifyCustomer {
                service Shop.NotificationService
                emits CustomerNotified
            }
        """
        assertEquals(ZflExplorationResult.EXPLORED, explore(flow(called, "done: OrderConfirmed")).starts.single().result)
        val shallow = explore(flow(called, "done: OrderConfirmed"), Semantics(callDepth = 1)).starts.single()
        assertEquals(ZflExplorationResult.INCOMPLETE, shallow.result)
        assertEquals("callDepth", shallow.incomplete.single().kind)

        val three = """
            when OrderPlaced do authorizePayment {
                service Shop.PaymentService
                @outcome(a)
                emits OutcomeA
                @outcome(b)
                emits OutcomeB
                @outcome(c)
                emits OutcomeC
            }
        """
        val cut = explore(flow(three, "done: OutcomeA"), Semantics(stateCap = 2)).starts.single()
        assertTrue(cut.incomplete.any { it.kind == "outcomes" }, "${cut.incomplete}")
    }

    @Test
    fun anAtTimerIsArmedBeforeTheEventsOfTheCreatingStepCancelIt() {
        val at = """
            timer at Order.orderId unless OrderPlaced do cancelOrder {
                service Shop.OrderService
                emits OrderExpired
            }
        """
        val start = explore(flow(happy, happyEnd + "\nexpired: OrderExpired", at)).starts.single()
        assertTrue(start.steps.none { it.kind == ZflStepKind.TIMER })
        assertTrue(start.states.all { it.timers.isEmpty() })
    }

    @Test
    fun aVerdictIsAPropertyOfAStateAtRestAndAFindingOnAnotherStateIsNotABadRestState() {
        val onStep = ZflExplorationCheck { listOf(ZflCheckFinding("X1", "on a step", 1, "s1")) }
        val exploration = explore(flow(happy, happyEnd), checks = listOf(onStep))
        val judged = exploration.starts.single()
        assertEquals(ZflExplorationResult.VIOLATIONS, judged.result)
        assertEquals(listOf("good", "good"), judged.atRest.map { it.verdict })
        assertNull(judged.state("s1")!!.verdict)
        val summary = Json.parseToJsonElement(exploration.toJson()).jsonObject.getValue("starts").jsonArray.single().jsonObject.getValue("summary").jsonObject
        assertEquals("2", summary.getValue("good").jsonPrimitive.content)
        assertEquals("0", summary.getValue("bad").jsonPrimitive.content)
        val nodes = Json.parseToJsonElement(judged.graphJson("OrderFlow")).jsonObject.getValue("nodes").jsonArray
        assertEquals(listOf("good", "good"), nodes.filter { it.jsonObject.getValue("atRest").jsonPrimitive.content == "true" }.map { it.jsonObject.getValue("verdict").jsonPrimitive.content })

        val atRest = ZflExplorationCheck { start -> listOf(ZflCheckFinding("X2", "rest", 1, start.atRest.first().id)) }
        val bad = explore(flow(happy, happyEnd), checks = listOf(atRest)).starts.single()
        assertEquals(listOf("bad", "good"), bad.atRest.map { it.verdict })
    }
}
