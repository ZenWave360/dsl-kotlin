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
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * spec:dsl-kotlin/flow-explorer#fx-r6: the eight checks, each anchored on the line the table says, with the shortest trace.
 */
class ZflExplorationChecksTest {

    private fun only(check: String) = setOf(check)

    private fun findings(zfl: String, check: String, semantics: Semantics = Semantics(), zdl: String = ExplorerFixtures.shopZdl): List<ZflExplorationFinding> =
        explore(zfl, semantics, zdl, enabled = only(check)).let { it.starts.flatMap { start -> start.findings } + it.findings }

    @Test
    fun e1AStateAtRestWithNoEndIsStuckAnchoredOnTheLastStepOfTheTrace() {
        val zfl = flow(happy, "completed: PaymentCaptured")
        val found = findings(zfl, "E1")
        assertEquals(1, found.size)
        assertEquals("E1", found.single().check)
        assertEquals(lineOf(zfl, "when PaymentDeclined do cancelOrder"), found.single().line)
        assertEquals(listOf(null, "placeOrder", "authorizePayment", "cancelOrder"), found.single().trace.map { it.step.command })
        assertEquals(emptyList(), findings(flow(happy, happyEnd), "E1"))
        // the state at rest it is about is a bad one
        val start = explore(zfl, enabled = only("E1")).starts.single()
        assertEquals(ZflExplorationResult.VIOLATIONS, start.result)
        assertEquals(setOf("bad", "good"), start.atRest.map { it.verdict }.toSet())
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
    fun e2AndE3TheD1ShapeCancelledIsReachedAtRestWithThePaymentCapturedAndCompletedToo() {
        val zfl = flow(authorize + race, raceEnd)
        val e3 = findings(zfl, "E3").single()
        assertEquals(lineOf(zfl, "cancelled: OrderCancelled"), e3.line)
        assertEquals("Payment", e3.subject)
        assertEquals("cancelled reached with Payment CAPTURED; expected [VOIDED]", e3.message)
        val e2 = findings(zfl, "E2").single()
        assertTrue(e2.line in listOf(lineOf(zfl, "completed: PaymentCaptured"), lineOf(zfl, "cancelled: OrderCancelled")))
        assertTrue("OrderCancelled" in e2.message && "PaymentCaptured" in e2.message || "cancelled" in e2.message && "completed" in e2.message, e2.message)
        // both are findings of the state at rest, which is bad
        val start = explore(zfl, enabled = setOf("E2", "E3")).starts.single()
        assertEquals(1, start.atRest.count { it.verdict == "bad" && it.ends.size == 2 })
        assertEquals(emptyList(), findings(flow(happy, happyEnd), "E2"))
        assertEquals(emptyList(), findings(flow(happy, happyEnd), "E3"))
    }

    @Test
    fun e3ChecksEveryInstanceOfABracketsMemberAndNoneCounts() {
        val notify = """
            when OrderConfirmed do notifyCustomer {
                service Shop.NotificationService
                @outcome(sent)
                emits CustomerNotified
            }
        """
        val body = happy.replace("when OrderConfirmed do capturePayment", "when PaymentCaptured do capturePayment") + notify
        val zfl = flow(body, "completed: CustomerNotified { Notification: FAILED }\ncancelled: OrderCancelled { Notification: none }")
        val e3 = findings(zfl, "E3")
        assertEquals(listOf("Notification"), e3.map { it.subject })
        assertEquals("completed reached with Notification SENT; expected [FAILED]", e3.single().message)
        // no instance exists on the cancelled path, and none is expected there
        assertTrue(e3.none { it.line == lineOf(zfl, "cancelled: OrderCancelled") })
    }

    @Test
    fun e4ACycleFromWhichNoStateAtRestIsReachableAnchoredOnItsFirstCommand() {
        fun state(id: String, rest: Boolean) = ZflExploredState(id, emptyMap(), emptyList(), emptyList(), emptyList(), rest, true)
        fun step(from: String, to: String, command: String, line: Int) =
            ZflExploredStep(from, to, ZflStepKind.DELIVERY, command, "E", line, emptyList(), emptyList(), emptyMap(), emptyList(), emptyList())
        val start = ZflStartExploration(
            "S", 1, ZflExplorationResult.EXPLORED, emptyList(),
            listOf(state("s0", false), state("s1", false), state("s2", false), state("s3", true)),
            listOf(step("s0", "s1", "a", 10), step("s1", "s2", "b", 20), step("s2", "s1", "c", 30), step("s0", "s3", "d", 40)),
            false, emptyList(), true, step("s0", "s0", "x", 1), mapOf("s1" to 0, "s2" to 1, "s3" to 3),
        )
        val found = ZflBuiltInChecks(parse(flow(happy, happyEnd)), only("E4")).check(start)
        assertEquals(1, found.size)
        assertEquals("E4", found.single().check)
        assertEquals(20, found.single().line)
        assertEquals("s1", found.single().state)
        assertTrue("b → c" in found.single().message)
        // every state reaches a state at rest: no finding
        val fine = start.copy(steps = start.steps + step("s1", "s3", "e", 50))
        assertEquals(emptyList(), ZflBuiltInChecks(parse(flow(happy, happyEnd)), only("E4")).check(fine))
        assertEquals(emptyList(), findings(flow(happy, happyEnd), "E4"))
    }

    @Test
    fun e5ACommandOutsideEveryFromIsAWarningOnTheStepAnchoredOnItsWhen() {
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
        val zfl = flow(body, "captured: PaymentCaptured { Payment: CAPTURED }")
        val found = findings(zfl, "E5").single()
        assertEquals(lineOf(zfl, "when PaymentOk do capturePayment"), found.line)
        assertEquals("Payment", found.subject)
        assertTrue("capturePayment reached while Payment is DECLINED" in found.message, found.message)
        // it is not a bad state at rest: a finding of a step
        val start = explore(zfl, enabled = only("E5")).starts.single()
        assertTrue(start.atRest.none { it.verdict == "bad" })
        assertEquals(emptyList(), findings(flow(happy, happyEnd), "E5"))
    }

    @Test
    fun e6WhatNoTraceReachedAnchoredOnTheElementAndWithNoTrace() {
        val extra = """
            timer after NeverEmitted "1 minute" do cancelOrder {
                service Shop.OrderService
                emits OrderExpired
            }
        """
        // capturePayment runs on a declined payment and does nothing, so PaymentRecaptured is never emitted
        val body = happy + """
            when PaymentDeclined do capturePayment {
                service Shop.PaymentService
                emits PaymentRecaptured
            }
            when PaymentRecaptured do voidPayment {
                service Shop.PaymentService
                emits PaymentVoidedAgain
            }
        """
        val zfl = flow(body, happyEnd + "\nexpired: OrderExpired", extra)
        val exploration = explore(zfl, enabled = only("E6"))
        val subjects = exploration.findings.map { it.subject }
        assertTrue(subjects.any { it!!.startsWith("when:") }, "$subjects")
        assertEquals(lineOf(zfl, "when PaymentRecaptured do voidPayment"), exploration.findings.single { it.subject!!.startsWith("when:") }.line)
        assertTrue("state:Payment.VOIDED" in subjects)
        assertTrue("end:expired" in subjects)
        assertTrue(subjects.any { it!!.startsWith("timer:") })
        assertTrue(exploration.findings.all { it.trace.isEmpty() && it.check == "E6" })
        assertEquals(lineOf(zfl, "timer after NeverEmitted"), exploration.findings.single { it.subject!!.startsWith("timer:") }.line)
        assertEquals(ZflExplorationResult.VIOLATIONS, exploration.result)

        // nothing to say when every element was reached
        assertEquals(emptyList(), explore(retryZfl, zdl = retryZdl, enabled = only("E6")).findings)
        // and nothing while a start is incomplete
        val capped = explore(zfl, Semantics(stateCap = 2), enabled = only("E6"))
        assertEquals(emptyList(), capped.findings)
        assertTrue(capped.notes.any { it.startsWith("E6 was not evaluated") })
    }

    private val callee = """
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

    @Test
    fun e7AnOnThatHandlesAResponseTheCalleeDoesNotDeclareAndAnEventNobodyConsumes() {
        val zfl = flow(authorize + callee, "done: OrderConfirmed\ncancelled: PaymentDeclined")
        // the analyser reports this as an error already; the explorer still says where it is reached
        val parsed = io.zenwave360.language.zfl.lint.ZflLinter().lint(zfl, "flow.zfl").model.flows.single()
        val explored = ZflFlowExplorer(enabled = only("E7")).explore(parsed, mapOf("Shop" to ZdlParser().parseModel(ExplorerFixtures.shopZdl)))
        val on = explored.starts.flatMap { it.findings }.single { it.subject == "on:NotificationFailed" }
        assertEquals(lineOf(zfl, "on NotificationFailed"), on.line)
        assertTrue("does not declare" in on.message)
        // the declared response is fine
        assertTrue(explored.starts.flatMap { it.findings }.none { it.subject == "on:CustomerNotified" })

        val orphan = flow(happy.replace("when OrderConfirmed do capturePayment", "when PaymentAuthorized do capturePayment"), happyEnd)
        val unconsumed = findings(orphan, "E7").single { it.subject == "emit:OrderConfirmed" }
        assertEquals(lineOf(orphan, "emits OrderConfirmed"), unconsumed.line)
        assertEquals(emptyList(), findings(flow(happy, happyEnd), "E7"))
    }

    @Test
    fun e8AnEventThatTriggersACommandWithAFromOnAMemberThatDoesNotExistYet() {
        // some command of the flow creates the payment, so it starts as none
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
        val zfl = flow(body, "captured: PaymentAuthorized")
        val found = findings(zfl, "E8").single()
        assertEquals(lineOf(zfl, "when OrderPlaced do capturePayment"), found.line)
        assertEquals("Payment", found.subject)
        // it is E8, not E5
        assertEquals(emptyList(), findings(zfl, "E5"))
        assertEquals(emptyList(), findings(flow(happy, happyEnd), "E8"))
    }

    @Test
    fun theDefaultSetIsEveryCheckASubsetIsPickedByIdAndNoneExploresWithoutChecking() {
        val zfl = flow(happy, "completed: PaymentCaptured")
        val all = ZflFlowExplorer().explore(parse(zfl), mapOf("Shop" to ZdlParser().parseModel(ExplorerFixtures.shopZdl)))
        assertEquals(setOf("E1", "E6", "E7"), (all.starts.flatMap { it.findings } + all.findings).map { it.check }.toSet())
        assertEquals(ZflExplorationResult.VIOLATIONS, all.result)
        val json = Json.parseToJsonElement(all.toJson()).jsonObject
        assertEquals("violations", json.getValue("result").jsonPrimitive.content)
        assertTrue(json.getValue("findings").jsonArray.isNotEmpty())
        assertEquals("run", json.getValue("starts").jsonArray.single().jsonObject.getValue("checks").jsonPrimitive.content)

        val subset = explore(zfl, enabled = setOf("E3"))
        assertEquals(emptyList(), subset.starts.single().findings)
        assertEquals(ZflExplorationResult.OK, subset.starts.single().result)
        assertEquals(ZflExplorationResult.EXPLORED, explore(zfl).starts.single().result)
        assertEquals(setOf("E1", "E2"), ZflExplorationChecks.of(listOf("E1", "E2")))
        assertFailsWith<IllegalArgumentException> { ZflExplorationChecks.of(listOf("E9")) }
    }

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
    fun aCleanFlowIsOkWithEveryStateAtRestGoodAndTheLoopIsAnInformation() {
        val exploration = ZflFlowExplorer().explore(parse(retryZfl), mapOf("Shop" to ZdlParser().parseModel(retryZdl)))
        assertEquals(ZflExplorationResult.OK, exploration.result)
        val start = exploration.starts.single()
        assertEquals(ZflExplorationResult.OK, start.result)
        assertTrue(start.atRest.all { it.verdict == "good" })
        assertTrue(exploration.notes.contains("Information: runJob loops with no bound in the model; explored up to 2"), "${exploration.notes}")
        val summary = Json.parseToJsonElement(exploration.toJson()).jsonObject.getValue("starts").jsonArray.single().jsonObject.getValue("summary").jsonObject
        assertEquals("0", summary.getValue("bad").jsonPrimitive.content)
        assertEquals(start.atRest.size.toString(), summary.getValue("good").jsonPrimitive.content)
    }

    @Test
    fun anIncompleteStartIsNeverOkEvenWithNothingFound() {
        val exploration = explore(flow(happy, happyEnd), Semantics(stateCap = 3), enabled = ZflExplorationChecks.ALL)
        assertEquals(ZflExplorationResult.INCOMPLETE, exploration.starts.single().result)
        assertEquals(ZflExplorationResult.INCOMPLETE, exploration.result)
    }
}
