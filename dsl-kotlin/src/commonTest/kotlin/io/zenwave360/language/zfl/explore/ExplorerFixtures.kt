package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.lint.ZflLinter
import io.zenwave360.language.zfl.semantic.Severity
import io.zenwave360.language.zfl.semantic.ZflFlow
import kotlin.test.assertEquals

/** Small hand-written ZFL and ZDL for the explorer tests (spec:dsl-kotlin/flow-explorer#fx-r2). */
internal object ExplorerFixtures {

    val shopZdl = """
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

        input OrderInput { orderId String }

        service OrderService for (Order) {
            @transition(to: CREATED)
            placeOrder(OrderInput) Order
            @transition(from: CREATED, to: CONFIRMED)
            confirmOrder(OrderInput) Order
            @transition(from: [CREATED, CONFIRMED], to: CANCELLED)
            cancelOrder(OrderInput) Order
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
    """

    fun flow(body: String, end: String, extra: String = "", view: String = "view OrderView by Order.orderId {\n Order\n Payment.orderId\n Notification[].orderId\n }") = """
        systems {
            Shop {
                service OrderService { commands: placeOrder, confirmOrder, cancelOrder }
                service PaymentService { commands: authorizePayment, capturePayment, voidPayment }
                service NotificationService { commands: notifyCustomer }
            }
        }

        flow OrderFlow {
            $view

            start PlaceOrder {
                orderId String
            }

            when PlaceOrder do placeOrder {
                service Shop.OrderService
                emits OrderPlaced
            }

            $body

            $extra

            end {
                $end
            }
        }
    """

    val authorize = """
        when OrderPlaced do authorizePayment {
            service Shop.PaymentService
            @outcome(authorized)
            emits PaymentAuthorized
            @outcome(declined)
            emits PaymentDeclined
        }
    """

    val happy = authorize + """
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

    val happyEnd = """
        completed: PaymentCaptured { Order: CONFIRMED, Payment: CAPTURED }
        cancelled: OrderCancelled { Order: CANCELLED, Payment: DECLINED }
    """

    fun parse(zfl: String): ZflFlow {
        val result = ZflLinter().lint(zfl, "flow.zfl")
        assertEquals(emptyList(), result.diagnostics.filter { it.severity == Severity.ERROR }.map { it.message })
        return result.model.flows.single()
    }

    fun explore(zfl: String, semantics: Semantics = Semantics(), zdl: String = shopZdl, checks: List<ZflExplorationCheck> = emptyList(), enabled: Set<String> = emptySet()): ZflExploration =
        ZflFlowExplorer(semantics, checks, enabled).explore(parse(zfl), mapOf("Shop" to ZdlParser().parseModel(zdl)))

    fun lineOf(text: String, fragment: String) = text.lines().indexOfFirst { fragment in it } + 1
}
