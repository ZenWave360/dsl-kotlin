package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.explore.ExplorerFixtures.explore
import io.zenwave360.language.zfl.explore.ExplorerFixtures.parse
import io.zenwave360.language.zfl.walk.ZflLifecycleWalker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * spec:dsl-kotlin/command-outcomes#co-r9 and spec:dsl-kotlin/command-outcomes#co-r10: the walk and the explorer take a command's branch
 * from its outcomes, and a rejection declared outside `from` is not E5.
 */
class ZflOutcomesExplorerTest {

    private fun zdl(outcomes: String, initial: String = "AUTHORIZED") = """
        @aggregate
        @lifecycle(field: status, initial: $initial)
        entity Payment {
            orderId String required unique
            status PaymentStatus
        }
        enum PaymentStatus { AUTHORIZED, VOIDED, VOID_FAILED }

        input PaymentInput { orderId String }

        event VoidAccepted { orderId String }
        event GatewayDown { orderId String }

        service PaymentService for (Payment) {
            $outcomes
            @transition(from: AUTHORIZED, to: [VOIDED, VOID_FAILED])
            voidPayment(PaymentInput) Payment | VoidRejected | AlreadyVoided withEvents [VoidAccepted | GatewayDown]
        }
    """

    private val outcomes = """
            @commitOn(VoidRejected)
            @success(to: VOIDED, returns: Payment, events: VoidAccepted)
            @failure(to: VOID_FAILED, error: VoidRejected, events: GatewayDown)
            @failure(from: VOIDED, error: AlreadyVoided)
    """

    /** Event names that do not name the states, so only the outcomes can tell which `to` each one goes with. */
    private val zfl = """
        systems { Shop { service PaymentService { commands: voidPayment } } }
        flow VoidFlow {
            view VoidView by Payment.orderId { Payment }
            start Go { orderId String }
            when Go do voidPayment {
                service Shop.PaymentService
                emits VoidAccepted
                emits GatewayDown
            }
            end {
                voided: VoidAccepted { Payment: VOIDED }
                failed: GatewayDown { Payment: VOID_FAILED }
            }
        }
    """

    @Test
    fun outcomesPickTheStateOfEachBranchWithoutAssumptions() {
        val start = explore(zfl, zdl = zdl(outcomes)).starts.single()
        assertEquals(emptyList(), start.findings.map { it.message })
        assertEquals(setOf("VOIDED", "VOID_FAILED"), start.atRest.map { it.members["Payment"] }.toSet())
        assertTrue(start.steps.none { step -> step.assumed.any { it.startsWith("open") || it.startsWith("namedByEvent") } }, start.steps.flatMap { it.assumed }.toString())
    }

    @Test
    fun eachStepCarriesTheOutcomeItTook() {
        val start = explore(zfl, zdl = zdl(outcomes)).starts.single()
        assertEquals(setOf("voidPayment success", "voidPayment failure (VoidRejected)"), start.steps.flatMap { it.outcomes }.toSet())
        assertTrue(start.steps.none { step -> step.assumed.any { it.startsWith("outcome:") } })
    }

    @Test
    fun aDeclaredRejectionEmitsItsEventsAndNoOtherBranchIsExplored() {
        val rejection = outcomes.replace("@failure(from: VOIDED, error: AlreadyVoided)", "@failure(from: VOIDED, error: AlreadyVoided, events: GatewayDown)")
        val start = explore(zfl, zdl = zdl(rejection, initial = "VOIDED"), enabled = setOf("E5")).starts.single()
        // the GatewayDown branch emits it; the VoidAccepted branch is not what the ZDL declares for a VOIDED payment
        val rejected = start.steps.filter { "voidPayment rejected (AlreadyVoided)" in it.outcomes }
        assertEquals(setOf(listOf("GatewayDown")), rejected.map { it.emits }.toSet())
    }

    @Test
    fun withoutOutcomesTheSameFlowGuesses() {
        val start = explore(zfl, zdl = zdl("")).starts.single()
        assertTrue(start.steps.any { step -> step.assumed.any { it.startsWith("open") } }, start.steps.flatMap { it.assumed }.toString())
    }

    @Test
    fun theWalkTakesTheSameBranches() {
        val walk = ZflLifecycleWalker().walk(parse(zfl), mapOf("Shop" to ZdlParser().parseModel(zdl(outcomes))))!!
        assertEquals(emptyList(), walk.findings.map { it.message })
    }

    @Test
    fun aDeclaredRejectionOutsideFromIsNotE5() {
        val declared = explore(zfl, zdl = zdl(outcomes, initial = "VOIDED"), enabled = setOf("E5")).starts.single()
        assertEquals(emptyList(), declared.findings.map { it.message })
        assertTrue(declared.steps.any { step -> step.assumed.any { it.startsWith("rejected: voidPayment on Payment in VOIDED (AlreadyVoided)") } })

        val undeclared = explore(zfl, zdl = zdl(outcomes.replace("@failure(from: VOIDED, error: AlreadyVoided)", ""), initial = "VOIDED"), enabled = setOf("E5")).starts.single()
        assertTrue(undeclared.findings.any { it.check == "E5" }, undeclared.findings.map { it.message }.toString())
    }
    /** A branch that emits nothing takes the outcome that declares no events, never a state change that would emit one (the Arcadia reservation timer). */
    @Test
    fun aSilentBranchTakesTheOutcomeWithNoEvents() {
        val zdl = """
            @aggregate
            @lifecycle(field: status, initial: AUTHORIZED)
            entity Payment {
                orderId String required unique
                status PaymentStatus
            }
            enum PaymentStatus { AUTHORIZED, VOIDED }

            input PaymentInput { orderId String }
            output NoneResult { orderId String }
            output StartedResult { orderId String }

            event VoidAccepted { orderId String }

            service PaymentService for (Payment) {
                getStatus(PaymentInput) NoneResult | StartedResult

                @success(to: VOIDED, events: VoidAccepted)
                @failure(from: AUTHORIZED)
                @transition(from: AUTHORIZED, to: VOIDED)
                voidPayment(PaymentInput) Payment withEvents VoidAccepted
            }
        """
        val zfl = """
            systems { Shop { service PaymentService { commands: voidPayment, getStatus } } }
            flow VoidFlow {
                view VoidView by Payment.orderId { Payment }
                start Go { orderId String }
                when Go do voidPayment {
                    service Shop.PaymentService
                    call getStatus
                    on NoneResult emits VoidAccepted
                }
                do getStatus {
                    service Shop.PaymentService
                    response NoneResult
                    response StartedResult
                }
                end {
                    voided: VoidAccepted { Payment: VOIDED }
                }
            }
        """
        val start = explore(zfl, zdl = zdl).starts.single()
        val voidSteps = start.steps.filter { it.command == "voidPayment" }
        assertTrue(voidSteps.none { it.emits.isEmpty() && it.diff["Payment"]?.endsWith("VOIDED") == true }, voidSteps.map { it.diff to it.outcomes }.toString())
        assertTrue(voidSteps.any { it.emits.isEmpty() && "voidPayment rejected" in it.outcomes }, voidSteps.map { it.diff to it.outcomes }.toString())
    }
}
