package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.lint.ZflFile
import io.zenwave360.language.eventmodeling.model.EventModelFinding

/** A finding with all that identifies it: `ERROR em.name emlang a.em.yaml:3:10-20`. */
val EventModelFinding.at: String get() = "$severity $ruleId $format $sourceRef-$endColumn"

fun check(text: String, zdls: List<ZdlFile>, zfls: List<ZflFile> = emptyList(), file: String = "a.em.yaml"): List<EventModelFinding> =
    EventModeling().check(file, text, zdls, zfls).findings

/** A module `Shop` with a person's commands and an automatic one, and a module `Bank`. */
object Fixture {
    const val SHOP = """
        config { id "urn:acme:shop" }
        apis { zdl client BankZdl "./bank.zdl" }

        @aggregate
        entity Order { total BigDecimal required, lines OrderLine[] { sku String } }

        input OrderInput { sku String required, quantity Integer required, tags String[], note String }
        input ShipInput { orderId String required, address String required }

        service OrderService for (Order) {
            placeOrder(OrderInput) Order withEvents OrderPlaced
            cancelOrder(id) Order withEvents [OrderCancelled | OrderLost]
            shipOrder(ShipInput) Order withEvents OrderShipped
            @listener(event: OrderPlaced)
            countOrder(id) withEvents OrderCounted
            @listener(zdl: BankZdl, event: PaymentTaken)
            confirmOrder(id) Order withEvents OrderConfirmed
            @success(events: [OrderArchived])
            archiveOrder(id) Order
            unknownInput(Elsewhere) Order
            listOrders() Order[]
            searchAnywhere() Elsewhere
            @transition(to: SEEN)
            seeOrder(id) Order
        }

        event OrderPlaced { orderId String }
        event OrderCancelled { orderId String }
        event OrderLost { orderId String }
        event OrderShipped { orderId String }
        event OrderCounted { orderId String }
        event OrderConfirmed { orderId String }
        event OrderArchived { orderId String }
    """

    const val BANK = """
        config { id "urn:acme:bank" }
        @aggregate
        entity Payment { amount BigDecimal }
        service PaymentService for (Payment) {
            takePayment(id) Payment withEvents PaymentTaken
            refund(id) Payment withEvents PaymentRefunded
        }
        event PaymentTaken { paymentId String }
        event PaymentRefunded { paymentId String }
    """

    val zdls get() = listOf(ZdlFile("models/shop.zdl", SHOP), ZdlFile("models/bank.zdl", BANK))

    /** The findings of the elements of one slice, whose first line is the third. */
    fun slice(vararg elements: String, zdls: List<ZdlFile> = this.zdls, zfls: List<ZflFile> = emptyList()): List<EventModelFinding> =
        check("slices:\n  A slice:\n" + elements.joinToString("\n") { "    - $it" }, zdls, zfls, "flows/a.em.yaml")

    /** The same, without what a command needs and no view shows. */
    fun errors(vararg elements: String, zdls: List<ZdlFile> = this.zdls, zfls: List<ZflFile> = emptyList()): List<EventModelFinding> =
        slice(*elements, zdls = zdls, zfls = zfls).filter { it.ruleId != "em.input-not-shown" }
}
