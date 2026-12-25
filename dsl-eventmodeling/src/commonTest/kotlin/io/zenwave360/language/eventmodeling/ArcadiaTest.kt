package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.lint.ZflFile
import kotlin.test.Test
import kotlin.test.assertEquals

/** Arcadia Editions, a shop whose checkout is one step for the customer and a saga behind it, against its own ZDLs and ZFL. */
class ArcadiaTest {

    private val zdls = listOf("catalog-inventory", "catalog-products", "fulfillment-shipping", "notifications-consumer", "orders-checkout", "payments-processing")
        .map { "arcadia-monolith/models/$it-domain-model.zdl" }.map { ZdlFile(it, readTestFile(it)) }
    private val zfls = "arcadia-monolith/business-flows/place-order-flow.zfl".let { listOf(ZflFile(it, readTestFile(it))) }

    private fun findings(name: String, zfls: List<ZflFile>, zdls: List<ZdlFile> = this.zdls): List<String> {
        val file = "arcadia-monolith/eventmodeling/emlang/$name.em.yaml"
        return check(readTestFile(file), zdls, zfls, file).map { "${it.at.replace(" emlang $file:", " ")} ${it.message}" }
    }

    private val typed = listOf(9, 14, 19).map {
        "WARNING em.input-not-shown $it:10-65 Command 'startOrderCheckout' needs customerId, customerEmail, paymentMethodId, items, shippingAddress, " +
            "which no earlier view shows. It is right if the person types it."
    }

    @Test
    fun theStepsOfTheCustomerStandForTheSaga() {
        assertEquals(typed, findings("customer-order", zfls))
        // the listeners of the ZDLs say the same as the ZFL, and either is enough
        assertEquals(typed, findings("customer-order", emptyList()))
        val withoutListeners = zdls.map { zdl -> ZdlFile(zdl.path, readTestFile(zdl.path).replace(Regex("@listener\\([^)]*\\)"), "")) }
        assertEquals(typed, findings("customer-order", zfls, withoutListeners))
        val notEmitted = findings("customer-order", emptyList(), withoutListeners) - typed
        assertEquals(listOf("PaymentCaptured", "OrderCancelled"), notEmitted.map { it.substringAfter("emits '").removeSuffix("'.") })
    }

    @Test
    fun theWarehouse() = assertEquals(emptyList(), findings("warehouse", zfls))
}
