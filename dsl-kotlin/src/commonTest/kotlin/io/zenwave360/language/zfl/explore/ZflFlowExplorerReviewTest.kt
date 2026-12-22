package io.zenwave360.language.zfl.explore

import io.zenwave360.language.eventflow.view.ZflSequencePaths
import io.zenwave360.language.zfl.explore.ExplorerFixtures.authorize
import io.zenwave360.language.zfl.explore.ExplorerFixtures.explore
import io.zenwave360.language.zfl.explore.ExplorerFixtures.flow
import io.zenwave360.language.zfl.explore.ExplorerFixtures.happy
import io.zenwave360.language.zfl.explore.ExplorerFixtures.happyEnd
import io.zenwave360.language.zfl.explore.ExplorerFixtures.lineOf
import io.zenwave360.language.zfl.explore.ExplorerFixtures.parse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The review of the checks: verdicts, traces through the violating step, silence of siblings, atomic timers, endless loops, anchors. */
class ZflFlowExplorerReviewTest {

    private fun only(check: String) = setOf(check)

    @Test
    fun everyStateAtRestKeepsItsVerdictWhenSeveralStatesShareOneFinding() {
        val body = """
            when OrderPlaced do authorizePayment {
                service Shop.PaymentService
                @outcome(authorized)
                emits PaymentAuthorized
            }
            when PaymentAuthorized do capturePayment {
                service Shop.PaymentService
                emits PaymentCaptured
            }
            when PaymentCaptured do notifyCustomer {
                service Shop.NotificationService
                emits CustomerNotified
            }
        """
        val zfl = flow(body, "completed: CustomerNotified { Payment: VOIDED }")
        val start = explore(zfl, enabled = only("E3")).starts.single()
        assertEquals(1, start.findings.size)
        assertTrue(start.atRest.size >= 2)
        assertTrue(start.atRest.all { it.verdict == "bad" }, "${start.atRest.map { it.verdict }}")
    }

    @Test
    fun aStepFindingTraceEndsWithTheViolatingStep() {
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
        val found = explore(flow(body, "captured: PaymentCaptured"), enabled = only("E5")).starts.single().findings.single()
        val last = found.trace.last()
        assertEquals("capturePayment", last.step.command)
        assertEquals("E5", last.step.found.single().check)
        assertEquals(listOf(null, "placeOrder", "authorizePayment", "capturePayment"), found.trace.map { it.step.command })
    }

    @Test
    fun whenACalleeIsSilentTheCallersNextCallStillRuns() {
        val body = """
            when OrderPlaced do authorizePayment {
                service Shop.PaymentService
                @outcome(declined)
                emits PaymentDeclined
            }
            when PaymentDeclined do cancelOrder {
                service Shop.OrderService
                call capturePayment
                call notifyCustomer
                emits OrderCancelled
            }
            do capturePayment {
                service Shop.PaymentService
                emits PaymentCaptured
            }
            do notifyCustomer {
                service Shop.NotificationService
                emits CustomerNotified
            }
        """
        val start = explore(flow(body, "cancelled: OrderCancelled")).starts.single()
        // spec:dsl-kotlin/flow-explorer#fx-r15: capturePayment does nothing on a declined payment; the caller goes on
        val cancels = start.steps.filter { it.command == "cancelOrder" }
        assertEquals(setOf(setOf("CustomerNotified", "OrderCancelled")), cancels.map { it.emits.toSet() }.toSet())
        assertEquals(setOf("[SENT]", "[FAILED]"), start.atRest.map { it.members["Notification"] }.toSet())
        // what the silent chain would have emitted is not looked at by E7 either
        assertEquals(
            listOf("CustomerNotified is emitted and nothing consumes it"),
            explore(flow(body, "cancelled: OrderCancelled"), enabled = only("E7")).starts.single().findings.map { it.message },
        )
    }

    @Test
    fun aTimerIsDisarmedByAnUnlessEventOfTheSameStepInAnyOrder() {
        fun run(emits: String): ZflStartExploration {
            val body = """
                when OrderPlaced do authorizePayment {
                    service Shop.PaymentService
                    $emits
                }
            """
            val extra = """
                timer after PaymentAudited "1 minute" unless PaymentAuthorized do cancelOrder {
                    service Shop.OrderService
                    emits OrderExpired
                }
            """
            return explore(flow(body, "done: PaymentAuthorized", extra)).starts.single()
        }
        listOf("emits PaymentAuthorized, PaymentAudited", "emits PaymentAudited, PaymentAuthorized").forEach { emits ->
            val start = run(emits)
            assertTrue(start.steps.none { it.kind == ZflStepKind.TIMER }, emits)
            assertTrue(start.states.all { it.timers.isEmpty() }, emits)
        }
    }

    @Test
    fun theOutcomesOfARunAreBoundedWhileTheyAreGeneratedAndSaidToBeCut() {
        val zfl = flow(
            """
            when OrderPlaced do confirmOrder {
                service Shop.OrderService
                call authorizePayment
                call authorizePayment
                emits OrderConfirmed
            }
            do authorizePayment {
                service Shop.PaymentService
                @outcome(a)
                emits A
                @outcome(b)
                emits B
                @outcome(c)
                emits C
                @outcome(d)
                emits D
            }
            """,
            "done: OrderConfirmed",
        )
        val runner = ZflSequencePaths(parse(zfl), silentOutcomes = true, maxOutcomes = 3)
        val outcomes = runner.runOutcomes("confirmOrder", "OrderPlaced")
        assertTrue(outcomes.size <= 3, "${outcomes.size}")
        assertTrue(runner.outcomesTruncated)
        assertTrue(ZflSequencePaths(parse(zfl), silentOutcomes = true).runOutcomes("confirmOrder", "OrderPlaced").size > 3)
    }

    private val jobZdl = """
        @aggregate
        @lifecycle(field: status, initial: PENDING)
        entity Job {
            jobId String required unique
            status JobStatus
        }
        enum JobStatus { PENDING, FAILED }
        input JobInput { jobId String }
        service JobService for (Job) {
            @transition(from: [PENDING, FAILED], to: FAILED)
            runJob(JobInput) Job
        }
    """

    private val jobZfl = """
        systems { Shop { service JobService { commands: runJob } } }
        flow JobFlow {
            view JobView by Job.jobId { Job }
            start StartJob { jobId String }
            when StartJob, JobFailed do runJob {
                service Shop.JobService
                emits JobFailed
            }
            end { failed: JobFailed }
        }
    """

    @Test
    fun e4AnEndlessLoopOfPoliciesIsFoundWhereTheRetryBoundBlocksItAndTheStartStaysIncomplete() {
        val start = explore(jobZfl, zdl = jobZdl, enabled = only("E4")).starts.single()
        assertEquals(ZflExplorationResult.INCOMPLETE, start.result)
        val found = start.findings.single()
        assertEquals("E4", found.check)
        assertEquals(lineOf(jobZfl, "when StartJob, JobFailed do runJob"), found.line)
        assertTrue("runJob" in found.message)
        assertTrue(found.trace.isNotEmpty())
        assertEquals(1, start.blocked.size)
    }

    @Test
    fun e6ABlockIsReportedByItsOwnIdentityNotByTheNameOfItsCommand() {
        val body = happy + """
            when PaymentDeclined do capturePayment {
                service Shop.PaymentService
                emits PaymentRecaptured
            }
            when PaymentRecaptured do cancelOrder {
                service Shop.OrderService
                emits OrderCancelledTwice
            }
        """
        val zfl = flow(body, happyEnd)
        val found = explore(zfl, enabled = only("E6")).findings
        // cancelOrder runs, from its other block; this block never does
        val block = found.single { it.subject!!.startsWith("when:") }
        assertEquals(lineOf(zfl, "when PaymentRecaptured do cancelOrder"), block.line)
        assertTrue(found.none { it.subject == "do:cancelOrder" })
    }

    @Test
    fun e6RowsAreRecordedWhenRowsChainInStepsOrInOneStep() {
        val zdl = """
            @aggregate
            @lifecycle(field: status, initial: FAILED)
            entity Payment {
                orderId String required unique
                status PaymentStatus
            }
            enum PaymentStatus { FAILED, REQUESTED, AUTHORIZED }
            input OrderInput { orderId String }
            service PaymentService for (Payment) {
                @transition(from: FAILED, to: REQUESTED)
                @transition(from: REQUESTED, to: AUTHORIZED)
                reauthorizePayment(OrderInput) Payment
            }
        """
        val zfl = """
            systems { Shop { service PaymentService { commands: reauthorizePayment } } }
            flow RetryFlow {
                view RetryView by Payment.orderId { Payment }
                start Retry { orderId String }
                when Retry do reauthorizePayment {
                    service Shop.PaymentService
                    emits RetryDone
                }
                end { done: RetryDone }
            }
        """
        val chained = explore(zfl, Semantics(rowChaining = RowChaining.CHAINED), zdl, enabled = only("E6")).findings
        assertTrue(chained.none { it.subject!!.startsWith("row:") }, "${chained.map { it.subject }}")
        val steps = explore(zfl, Semantics(), zdl, enabled = only("E6")).findings
        assertTrue(steps.none { it.subject!!.startsWith("row:") }, "${steps.map { it.subject }}")
        val alternatives = explore(zfl, Semantics(rowChaining = RowChaining.ALTERNATIVES), zdl, enabled = only("E6")).findings
        assertTrue(alternatives.any { it.subject!!.startsWith("row:") })
    }

    @Test
    fun anchorsAreTheLinesOfTheCallTheOnAndTheEmitsAndE6AtZdlElementsCarriesTheZdlLineAndSystem() {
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
                emits PaymentCaptured
            }
        """
        val zfl = flow(silent, "cancelled: OrderCancelled")
        val e5 = explore(zfl, enabled = only("E5")).starts.single().findings.single()
        assertEquals(lineOf(zfl, "call capturePayment"), e5.line)

        val orphan = flow(happy.replace("when OrderConfirmed do capturePayment", "when PaymentAuthorized do capturePayment"), happyEnd)
        val e7 = explore(orphan, enabled = only("E7")).starts.single().findings.single { it.subject == "emit:OrderConfirmed" }
        assertEquals(lineOf(orphan, "emits OrderConfirmed"), e7.line)

        val voiding = happy + """
            when PaymentDeclined do voidPayment {
                service Shop.PaymentService
                emits PaymentVoidedAgain
            }
        """
        val e6 = explore(flow(voiding, happyEnd), enabled = only("E6")).findings
        val state = e6.single { it.subject == "state:Payment.VOIDED" }
        assertEquals("Shop", state.system)
        assertEquals(lineOf(ExplorerFixtures.shopZdl, "enum PaymentStatus"), state.line)
        val row = e6.single { it.subject!!.startsWith("row:") && "voidPayment" in it.subject!! }
        assertEquals("Shop", row.system)
        assertEquals(lineOf(ExplorerFixtures.shopZdl, "to: [VOIDED, VOID_FAILED]"), row.line)
        // an element of the flow has no system
        assertNull(e6.firstOrNull { it.subject!!.startsWith("end:") }?.system)
    }
}
