package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zdl.statemachine.ZdlStateMachines
import io.zenwave360.language.zfl.explore.ExplorerFixtures.explore
import io.zenwave360.language.zfl.explore.ExplorerFixtures.parse
import io.zenwave360.language.zfl.walk.ZflLifecycleWalker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ZflCommandOutcomesRegressionTest {

    private fun zdl(initial: String, methods: String) = """
        @aggregate
        @lifecycle(field: status, initial: $initial)
        entity Payment {
            orderId String required unique
            status PaymentStatus
        }
        enum PaymentStatus { READY, PENDING, DONE }
        input PaymentInput { orderId String }
        event Accepted { orderId String }
        event Refused { orderId String }
        service PaymentService for (Payment) {
            $methods
        }
    """

    private fun flow(member: String = "Payment", event: String = "Refused") = """
        systems { Shop { service PaymentService { commands: advance } } }
        flow PaymentFlow {
            view PaymentView by Payment.orderId { $member }
            start Go { orderId String }
            when Go do advance {
                service Shop.PaymentService
                emits $event
            }
            end { done: $event }
        }
    """

    private val chained = zdl("READY", """
        @commitOn(Refusal)
        @success(from: PENDING, to: DONE, events: Accepted)
        @failure(from: READY, error: Refusal, events: Refused)
        @transition(from: READY, to: PENDING)
        @transition(from: PENDING, to: DONE)
        advance(PaymentInput) Payment | Refusal withEvents [Accepted | Refused]
    """)

    @Test
    fun explorerHonorsARejectionBeforeTakingTheFirstRowOfAChain() {
        val start = explore(flow(), zdl = chained).starts.single()
        assertEquals(setOf("READY"), start.atRest.map { it.members["Payment"] }.toSet())
        assertTrue(start.steps.none { it.kind == ZflStepKind.CONTINUATION })
    }

    @Test
    fun walkHonorsARejectionBeforeTakingTheFirstRowOfAChain() {
        val walk = ZflLifecycleWalker().walk(parse(flow()), mapOf("Shop" to ZdlParser().parseModel(chained)))!!
        assertEquals(setOf(listOf("READY")), walk.variants.flatMap { it.walks }.map { it.atRest.getValue("Payment") }.toSet())
    }

    @Test
    fun explorerRecognizesAnOutsideFromRejectionForACollectionMember() {
        val model = zdl("DONE", """
            @success(to: DONE, events: Accepted)
            @failure(from: DONE, error: AlreadyDone)
            @transition(from: READY, to: DONE)
            advance(PaymentInput) Payment | AlreadyDone withEvents Accepted
        """)
        val start = explore(flow(member = "Payment[]", event = "Accepted"), zdl = model, enabled = setOf("E5")).starts.single()
        assertEquals(emptyList(), start.findings.filter { it.check == "E5" }.map { it.message })
        assertTrue(start.steps.any { step -> step.assumed.any { it.startsWith("rejected: advance on") && "AlreadyDone" in it } })
    }

    @Test
    fun anUnspecifiedBranchPrefersAStateChangeOverAnExplicitSelfLoop() {
        val model = zdl("READY", """
            @success(to: DONE)
            @success(to: READY)
            @transition(from: READY, to: [DONE, READY])
            advance(PaymentInput) Payment
        """)
        val row = ZdlStateMachines.transitionsOf(ZdlParser().parseModel(model), "Payment").single()
        assertEquals(setOf("DONE"), outcomeChoices("READY", row.to, row.outcomes, emptyList())?.map { it.first }?.toSet())
    }
}
