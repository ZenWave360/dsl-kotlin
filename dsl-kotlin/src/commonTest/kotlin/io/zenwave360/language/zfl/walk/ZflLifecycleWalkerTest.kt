package io.zenwave360.language.zfl.walk

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.lint.ZflLinter
import io.zenwave360.language.zfl.semantic.Severity
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * spec:dsl-kotlin/state-machines#fv-r4 and spec:dsl-kotlin/state-machines#fv-r5: each variant of a flow is walked over the
 * lifecycles of its view, and an armed timer may fire before any later step.
 */
class ZflLifecycleWalkerTest {

    private val shopZdl = """
        @aggregate
        @lifecycle(field: status, initial: CREATED)
        entity Order {
            orderId String required unique
            status OrderStatus
        }
        enum OrderStatus { CREATED, CONFIRMED, CANCELLED }

        @aggregate
        @lifecycle(field: status, initial: AUTHORIZED)
        entity Payment {
            orderId String required unique
            status PaymentStatus
        }
        enum PaymentStatus { AUTHORIZED, DECLINED, CAPTURED, VOIDED, VOID_FAILED }

        @aggregate
        @lifecycle(field: status, initial: SENT)
        entity Notification {
            orderId String
            status NotificationStatus
        }
        enum NotificationStatus { SENT, FAILED }

        @aggregate
        entity Invoice {
            orderId String
        }

        input OrderInput { orderId String }

        service OrderService for (Order) {
            @transition(to: CREATED)
            placeOrder(OrderInput) Order
            @transition(from: CREATED, to: CONFIRMED)
            confirmOrder(OrderInput) Order
            @transition(from: [CREATED, CONFIRMED], to: CANCELLED)
            cancelOrder(OrderInput) Order
            @transition(from: CANCELLED, to: CREATED)
            reopenOrder(OrderInput) Order
        }

        service PaymentService for (Payment) {
            @transition(to: [AUTHORIZED, DECLINED])
            authorizePayment(OrderInput) Payment
            @transition(from: AUTHORIZED, to: CAPTURED)
            capturePayment(OrderInput) Payment
            @transition(from: AUTHORIZED, to: [VOIDED, VOID_FAILED])
            voidPayment(OrderInput) Payment
        }

        service NotificationService for (Notification) {
            @transition(to: [SENT, FAILED])
            notifyCustomer(OrderInput) Notification
        }

        service InvoiceService for (Invoice) {
            invoiceOrder(OrderInput) Invoice
        }
    """

    private fun flow(body: String, end: String) = """
        systems {
            Shop {
                service OrderService { commands: placeOrder, confirmOrder, cancelOrder }
                service PaymentService { commands: authorizePayment, capturePayment, voidPayment }
                service NotificationService { commands: notifyCustomer }
                service InvoiceService { commands: invoiceOrder }
            }
        }

        flow OrderFlow {
            view OrderView by Order.orderId {
                Order
                Payment.orderId
                Notification[].orderId
                Invoice.orderId
            }

            start PlaceOrder {
                orderId String
            }

            when PlaceOrder do placeOrder {
                service Shop.OrderService
                emits OrderPlaced
            }

            $body

            end {
                $end
            }
        }
    """

    private val authorize = """
        when OrderPlaced do authorizePayment {
            service Shop.PaymentService
            @outcome(authorized)
            emits PaymentAuthorized
            @outcome(declined)
            emits PaymentDeclined
        }
    """

    private val happy = authorize + """
        when PaymentAuthorized do confirmOrder {
            service Shop.OrderService
            emits OrderConfirmed
        }

        when OrderConfirmed do capturePayment {
            service Shop.PaymentService
            emits PaymentCaptured
        }

        when PaymentDeclined do cancelOrder {
            service Shop.OrderService
            emits OrderCancelled
        }
    """

    private val happyEnd = """
        completed: PaymentCaptured { Order: CONFIRMED, Payment: CAPTURED, Notification: none }
        cancelled: OrderCancelled { Order: CANCELLED, Payment: DECLINED }
    """

    private fun walk(zfl: String, walker: ZflLifecycleWalker = ZflLifecycleWalker(), zdl: String = shopZdl): ZflFlowWalk {
        val result = ZflLinter().lint(zfl, "flow.zfl")
        assertEquals(emptyList(), result.diagnostics.filter { it.severity == Severity.ERROR }.map { it.message })
        return walker.walk(result.model.flows.single(), mapOf("Shop" to ZdlParser().parseModel(zdl)))!!
    }

    /** The line, 1-based, of the first line of [text] that contains [fragment]. */
    private fun lineOf(text: String, fragment: String) = text.lines().indexOfFirst { fragment in it } + 1

    private fun ZflFlowWalk.variant(outcome: String, step: String? = null) =
        variants.single { it.outcome == outcome && (step == null || " $step " in it.title) }

    private fun ZflVariantWalk.member(name: String) = members.single { it.member == name }

    @Test
    fun eachVariantIsWalkedFromNoneThroughTheTransitionsOfItsCommands() {
        val walk = walk(flow(happy, happyEnd))
        assertEquals("OrderFlow", walk.flow)
        assertEquals(emptyList(), walk.findings)

        val completed = walk.variant("completed")
        assertEquals("from PlaceOrder → authorized to completed", completed.title)
        assertEquals("PaymentCaptured", completed.endEvent)
        assertEquals(1, completed.walks.size)
        val payment = completed.member("Payment")
        assertEquals(listOf("none", "AUTHORIZED", "CAPTURED"), payment.visited)
        assertEquals(
            listOf(ZflTakenTransition("authorizePayment", "none", "AUTHORIZED"), ZflTakenTransition("capturePayment", "AUTHORIZED", "CAPTURED")),
            payment.transitions,
        )
        assertEquals(listOf("CAPTURED"), payment.atRest)
        assertEquals(listOf("CAPTURED"), payment.expected)
        assertEquals(true, payment.reachesExpected)
        assertEquals(listOf("none"), completed.member("Notification").atRest)
        // an aggregate without @lifecycle is not walked
        assertTrue(completed.members.none { it.member == "Invoice" })

        // the @outcome picks the state among the transition's several `to`
        val cancelled = walk.variant("cancelled")
        assertEquals(listOf("DECLINED"), cancelled.member("Payment").atRest)
        assertNull(cancelled.member("Notification").expected)
        assertNull(cancelled.member("Notification").reachesExpected)
    }

    @Test
    fun aCommandRunInAStateNoneOfItsTransitionsLeavesIsAWarningAtItsPolicy() {
        val zfl = flow(
            happy.replace("when PaymentDeclined do cancelOrder", "when PaymentDeclined do voidPayment").replace("emits OrderCancelled", "emits PaymentVoided"),
            "completed: PaymentCaptured\ncancelled: PaymentVoided",
        )
        val variant = walk(zfl).variant("cancelled")
        val finding = variant.findings.single()
        assertEquals(ZflWalkCheck.COMMAND_IN_WRONG_STATE, finding.check)
        assertEquals(Severity.WARNING, finding.severity)
        assertEquals("voidPayment runs on Payment in DECLINED; it leaves only AUTHORIZED (in '${variant.title}').", finding.message)
        assertEquals(lineOf(zfl, "when PaymentDeclined do voidPayment"), finding.sourceRef?.line)
        assertEquals(listOf("DECLINED"), finding.states)
        assertTrue(variant.failing)
        // the state stays where it was
        assertEquals(listOf("DECLINED"), variant.member("Payment").atRest)
    }

    @Test
    fun atRestAMemberNotInAStateTheEndLineExpectsIsAWarningAtTheEndLine() {
        val zfl = flow(happy, "completed: PaymentCaptured { Order: CONFIRMED, Payment: [AUTHORIZED, VOIDED] }\ncancelled: OrderCancelled { Order: none }")
        val walk = walk(zfl)
        val completed = walk.variant("completed")
        val finding = completed.findings.single()
        assertEquals(ZflWalkCheck.END_STATE_NOT_EXPECTED, finding.check)
        assertEquals("At rest Payment is CAPTURED, but 'completed' expects AUTHORIZED or VOIDED (in '${completed.title}').", finding.message)
        assertEquals(lineOf(zfl, "completed: PaymentCaptured"), finding.sourceRef?.line)
        assertEquals(false, completed.member("Payment").reachesExpected)
        assertEquals(true, completed.member("Order").reachesExpected)

        val cancelled = walk.variant("cancelled")
        assertEquals("At rest Order is CANCELLED, but 'cancelled' expects none (in '${cancelled.title}').", cancelled.findings.single().message)

        // per end line, what the variants ending there reach
        val line = walk.endLines.first { it.outcome == "completed" }
        assertEquals(listOf("PaymentCaptured"), line.events)
        assertEquals(
            listOf(
                ZflEndMemberWalk("Order", listOf("CONFIRMED"), listOf("CONFIRMED"), emptyList()),
                ZflEndMemberWalk("Payment", listOf("AUTHORIZED", "VOIDED"), listOf("CAPTURED"), listOf(completed.variantId)),
            ),
            line.members,
        )
    }

    @Test
    fun aMemberWithBracketsIsCheckedForEveryInstanceAndNoneMeansNoInstance() {
        val notify = """
            when OrderConfirmed do notifyCustomer {
                service Shop.NotificationService
                @outcome(sent)
                emits CustomerNotified
                @outcome(failed)
                emits NotificationFailed
            }
            when CustomerNotified do notifyCustomer {
                service Shop.NotificationService
                emits CustomerNotifiedTwice
            }
        """
        val zfl = flow(
            happy.replace("when OrderConfirmed do capturePayment", "when PaymentCaptured do capturePayment") + notify,
            "completed: CustomerNotifiedTwice { Notification: SENT }\nnotificationFailed: NotificationFailed { Notification: SENT }\ncancelled: OrderCancelled { Notification: none }",
        )
        val walk = walk(zfl)
        // two runs, two instances: the second one's outcome is not said, so it may be SENT or FAILED, and SENT is expected
        val twice = walk.variant("completed")
        assertEquals(2, twice.walks.single().steps.count { it.command == "notifyCustomer" })
        assertEquals(listOf("SENT", "FAILED"), twice.member("Notification").atRest)
        assertEquals(emptyList(), twice.findings)
        val failed = walk.variant("notificationFailed")
        assertEquals("At rest a Notification is FAILED, but 'notificationFailed' expects SENT (in '${failed.title}').", failed.findings.single().message)
        assertEquals(emptyList(), walk.variant("cancelled").findings)
    }

    @Test
    fun aCommandOnABracketsMemberWithNoInstanceIsAWarning() {
        val zdl = shopZdl.replace(
            "notifyCustomer(OrderInput) Notification",
            "notifyCustomer(OrderInput) Notification\n@transition(from: FAILED, to: SENT)\nresendNotification(OrderInput) Notification",
        )
        val zfl = flow(
            happy + "\nwhen OrderCancelled do resendNotification { service Shop.NotificationService\n emits NotificationResent }",
            "completed: PaymentCaptured\ncancelled: NotificationResent",
        ).replace("commands: notifyCustomer", "commands: notifyCustomer, resendNotification")
        val model = ZflLinter().lint(zfl, "flow.zfl").model
        val walk = ZflLifecycleWalker().walk(model.flows.single(), mapOf("Shop" to ZdlParser().parseModel(zdl)))!!
        val variant = walk.variant("cancelled")
        assertEquals("resendNotification runs on a Notification in none; it leaves only FAILED (in '${variant.title}').", variant.findings.single().message)
    }

    @Test
    fun aRunsEventsPickTheStateWhenItHasNoOutcomeAndOtherwiseTheNextCommandNarrowsIt() {
        val zfl = flow(
            authorize.replace("@outcome(authorized)", "").replace("@outcome(declined)", "") + """
                when PaymentAuthorized do voidPayment {
                    service Shop.PaymentService
                    emits PaymentVoided
                    emits PaymentVoidFailed
                }
                when PaymentDeclined do capturePayment {
                    service Shop.PaymentService
                    emits PaymentCaptured
                }
            """,
            "voided: PaymentVoided { Payment: VOIDED }\nvoidFailed: PaymentVoidFailed { Payment: VOID_FAILED }\ncaptured: PaymentCaptured",
        )
        val walk = walk(zfl)
        // PaymentVoidFailed ends with VOID_FAILED and with no other state
        assertEquals(listOf("VOIDED"), walk.variant("voided").member("Payment").atRest)
        assertEquals(listOf("VOID_FAILED"), walk.variant("voidFailed").member("Payment").atRest)
        // PaymentDeclined names DECLINED, which capturePayment does not leave
        assertEquals(listOf("capturePayment runs on Payment in DECLINED; it leaves only AUTHORIZED"), walk.findings.map { it.detail })

        // `ok` names no state: AUTHORIZED or DECLINED, and capturePayment keeps the one it leaves
        val unnamed = walk(
            flow(
                authorize.replace("@outcome(authorized)\n            emits PaymentAuthorized", "@outcome(ok)\n            emits PaymentOk")
                    .replace("@outcome(declined)\n            emits PaymentDeclined", "") +
                    "\nwhen PaymentOk do capturePayment { service Shop.PaymentService\n emits PaymentCaptured }",
                "captured: PaymentCaptured { Payment: CAPTURED }",
            )
        )
        val captured = unnamed.variants.single()
        assertEquals(emptyList(), captured.findings)
        assertEquals(listOf("none", "AUTHORIZED", "DECLINED", "CAPTURED"), captured.member("Payment").visited)
        assertEquals(listOf("CAPTURED"), captured.member("Payment").atRest)
    }

    @Test
    fun theOtherPoliciesOfAnEventRunBeforeTheInstanceIsAtRest() {
        val zfl = flow(
            happy + """
                when OrderConfirmed do notifyCustomer {
                    service Shop.NotificationService
                    @outcome(sent)
                    emits CustomerNotified
                }
            """,
            "completed: PaymentCaptured { Payment: CAPTURED, Notification: SENT }\nnotified: CustomerNotified { Payment: CAPTURED }\ncancelled: OrderCancelled",
        )
        val walk = walk(zfl)
        assertEquals(emptyList(), walk.findings)
        val completed = walk.variant("completed")
        val steps = completed.walks.single().steps
        assertEquals(ZflWalkStepKind.PENDING, steps.last().kind)
        assertEquals("notifyCustomer", steps.last().command)
        assertEquals(listOf("SENT"), completed.member("Notification").atRest)
        assertEquals(listOf("CAPTURED"), walk.variant("notified").member("Payment").atRest)
    }

    private val timer = """
        timer after OrderPlaced "10 minutes" unless PaymentAuthorized, PaymentDeclined do cancelOrder {
            service Shop.OrderService
            emits OrderExpired
        }
    """

    @Test
    fun anArmedTimerFiresBeforeEachLaterStepUntilDisarmed() {
        val zfl = flow(happy + timer, happyEnd + "\nexpired: OrderExpired { Order: CANCELLED }")
        val walk = walk(zfl)
        val completed = walk.variant("completed")
        // the variant's own walk, then the timer firing before authorizePayment: PaymentAuthorized disarms it
        assertEquals(listOf(null, ZflTimerFiring("cancelOrder", "authorizePayment", 1)), completed.walks.map { it.timer })
        val early = completed.walks[1]
        assertEquals(listOf("placeOrder", "cancelOrder", "authorizePayment", "confirmOrder", "capturePayment"), early.steps.map { it.command })
        assertEquals(ZflWalkStepKind.TIMER, early.steps[1].kind)
        assertEquals(
            listOf(
                "confirmOrder runs on Order in CANCELLED; it leaves only CREATED (in '${completed.title}', cancelOrder firing before authorizePayment).",
                "At rest Order is CANCELLED, but 'completed' expects CONFIRMED (in '${completed.title}', cancelOrder firing before authorizePayment).",
            ),
            completed.findings.map { it.message },
        )
        assertEquals(lineOf(zfl, "when PaymentAuthorized do confirmOrder"), completed.findings.first().sourceRef?.line)

        // the variant in which the timer fires as OrderPlaced's policy: authorizePayment still runs before rest
        val expired = walk.variant("expired")
        assertEquals(listOf(null, null), expired.walks.map { it.timer }, "one walk per outcome of authorizePayment")
        assertTrue(expired.walks.all { walk -> walk.steps.any { it.command == "authorizePayment" && it.kind == ZflWalkStepKind.PENDING } })
    }

    @Test
    fun aTimerWithoutUnlessFiresBeforeEveryLaterStep() {
        val walk = walk(flow(happy + timer.replace("unless PaymentAuthorized, PaymentDeclined ", ""), happyEnd + "\nexpired: OrderExpired"))
        val firings = walk.variant("completed").walks.mapNotNull { it.timer }
        assertEquals(listOf("authorizePayment", "confirmOrder", "capturePayment"), firings.map { it.before })
    }

    @Test
    fun theWalksOfAVariantStopAtTheBoundAndSaySo() {
        val walk = walk(flow(happy + timer, happyEnd + "\nexpired: OrderExpired"), ZflLifecycleWalker(maxWalksPerVariant = 1))
        assertEquals(1, walk.maxWalksPerVariant)
        val completed = walk.variant("completed")
        assertEquals(1, completed.walks.size)
        assertTrue(completed.boundReached)
        val bound = completed.findings.single()
        assertEquals(ZflWalkCheck.BOUND_REACHED, bound.check)
        assertEquals(Severity.INFO, bound.severity)
        assertEquals("The walks of this variant stopped at their bound, 1: the other timer firings and outcomes are not checked (in '${completed.title}').", bound.message)
        assertFalse(completed.failing)
    }

    @Test
    fun theSameFindingInSeveralVariantsIsOneDiagnosticNamingOneVariant() {
        val zfl = flow(happy + timer.replace("unless PaymentAuthorized, PaymentDeclined ", ""), happyEnd + "\nexpired: OrderExpired")
        val walk = walk(zfl)
        val diagnostics = zflWalkDiagnostics(listOf(walk))
        val cancelTwice = diagnostics.single { it.message.startsWith("cancelOrder runs on Order in CANCELLED") }
        val variants = walk.findings.filter { it.detail == "cancelOrder runs on Order in CANCELLED; it leaves only CREATED, CONFIRMED" }.map { it.variantTitle }.distinct()
        assertTrue(variants.size > 1, variants.toString())
        assertTrue(cancelTwice.message.endsWith("; and in ${variants.size - 1} other variant${if (variants.size > 2) "s" else ""})."), cancelTwice.message)
    }

    /** `authorizePayment` as in Arcadia: a creating row and a row from the state the first one reaches. */
    private val NL = "\n"

    private val twoRowsZdl = shopZdl
        .replace("enum PaymentStatus { AUTHORIZED,", "enum PaymentStatus { AUTHORIZATION_REQUESTED, AUTHORIZED,")
        .replace(
            "@transition(to: [AUTHORIZED, DECLINED])" + NL + "            authorizePayment",
            "@transition(to: AUTHORIZATION_REQUESTED)" + NL + "@transition(from: AUTHORIZATION_REQUESTED, to: [AUTHORIZED, DECLINED])" + NL + "authorizePayment",
        )

    private fun twoRows(second: String, end: String) = flow(
        """
        when OrderPlaced do authorizePayment {
            service Shop.PaymentService
            emits PaymentAuthorizationRequested
        }
        when PaymentAuthorizationRequested do authorizePayment {
            service Shop.PaymentService
            $second
        }
        """,
        end,
    )

    @Test
    fun rowsOfOneMethodAreAlternativesChosenByTheCurrentStateNotAChain() {
        val walk = walk(twoRows("emits PaymentAuthorized", "authorized: PaymentAuthorized { Payment: AUTHORIZED }"), zdl = twoRowsZdl)
        val payment = walk.variant("authorized").member("Payment")
        // the creating row applies once, while Payment does not exist; the second run takes the row from AUTHORIZATION_REQUESTED
        assertEquals(listOf("none", "AUTHORIZATION_REQUESTED", "AUTHORIZED"), payment.visited)
        assertEquals(
            listOf(
                ZflTakenTransition("authorizePayment", "none", "AUTHORIZATION_REQUESTED"),
                ZflTakenTransition("authorizePayment", "AUTHORIZATION_REQUESTED", "AUTHORIZED"),
            ),
            payment.transitions,
        )
        assertEquals(emptyList(), walk.findings)
    }

    @Test
    fun theRowWhoseToTheEventNamesWinsAndOtherwiseEveryToStaysPossible() {
        val declined = walk(twoRows("emits PaymentDeclined", "declined: PaymentDeclined { Payment: DECLINED }"), zdl = twoRowsZdl)
        assertEquals(listOf("DECLINED"), declined.variant("declined").member("Payment").atRest)
        assertEquals(emptyList(), declined.findings)

        val unnamed = walk(twoRows("emits SomethingHappened", "done: SomethingHappened"), zdl = twoRowsZdl)
        assertEquals(listOf("AUTHORIZED", "DECLINED"), unnamed.variant("done").member("Payment").atRest)
    }

    @Test
    fun aMemberOutsideEveryFromOfAMethodKeepsItsStateAndIsAFinding() {
        val zfl = twoRows("emits PaymentAuthorized", "authorized: PaymentAuthorized { Payment: AUTHORIZED }")
            .replace("emits PaymentAuthorized", "emits PaymentAuthorized$NL}${NL}when PaymentAuthorized do authorizePayment {${NL}service Shop.PaymentService${NL}emits PaymentRechecked")
            .replace("authorized: PaymentAuthorized {", "authorized: PaymentRechecked {")
        val variant = walk(zfl, ZflLifecycleWalker(maxCommandVisits = 3), twoRowsZdl).variant("authorized")
        val finding = variant.findings.single()
        assertEquals(ZflWalkCheck.COMMAND_IN_WRONG_STATE, finding.check)
        assertEquals("authorizePayment runs on Payment in AUTHORIZED; it leaves only none, AUTHORIZATION_REQUESTED (in '${variant.title}').", finding.message)
        assertEquals(listOf("AUTHORIZED"), variant.member("Payment").atRest)
    }

    @Test
    fun aFlowWithoutViewIsNotWalked() {
        val zfl = flow(happy, "completed: PaymentCaptured\ncancelled: OrderCancelled").replace(Regex("view OrderView[^}]*[}]"), "")
        val model = ZflLinter().lint(zfl, "flow.zfl").model
        assertNull(ZflLifecycleWalker().walk(model.flows.single(), mapOf("Shop" to ZdlParser().parseModel(shopZdl))))
    }

    @Test
    fun theWalkSerializes() {
        val walk = walk(flow(happy + timer, happyEnd + "\nexpired: OrderExpired"))
        val json = Json.encodeToString(ZflFlowWalk.serializer(), walk)
        assertEquals(walk, Json.decodeFromString(ZflFlowWalk.serializer(), json))
    }
}
