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

    private fun findings(name: String, zfls: List<ZflFile>, zdls: List<ZdlFile> = this.zdls): List<String> = findingsOf("emlang", "$name.em.yaml", zfls, zdls)

    private fun findingsOf(format: String, name: String, zfls: List<ZflFile> = this.zfls, zdls: List<ZdlFile> = this.zdls): List<String> {
        val file = "arcadia-monolith/eventmodeling/$format/$name"
        return check(readTestFile(file), zdls, zfls, file).map { "${it.at.replace(" $format $file:", " ")} ${it.message}" }
    }

    private val typed = listOf(9, 14, 19).map { typedAt("$it:10-65") }

    private fun typedAt(place: String) =
        "WARNING em.input-not-shown $place Command 'startOrderCheckout' needs customerId, customerEmail, paymentMethodId, items, shippingAddress, " +
            "which no earlier view shows. It is right if the person types it."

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

    /** spec:flows/event-modeling#em-r17, spec:flows/event-modeling#em-r18: the same as in Emlang, which writes the service too. */
    @Test
    fun inMermaid() {
        // the fences are one timeline: the order that the first one shows has the data for the others
        assertEquals(listOf(typedAt("13:11-44")), findingsOf("mermaid", "customer-order.md"))
        // each ending in a file, as each is a timeline of Emlang
        val endings = readTestFile("arcadia-monolith/eventmodeling/mermaid/customer-order.md").split("\n## ").drop(1)
        assertEquals(List(3) { listOf("WARNING em.input-not-shown mermaid a.md:9:11-44") }, endings.map { ending -> check("## $ending", zdls, zfls, "a.md").map { it.at } })
        assertEquals(emptyList(), findingsOf("mermaid", "warehouse.mmd"))
        // all the endings of the order, each from its one command
        assertEquals(listOf(typedAt("6:11-44")), findingsOf("mermaid", "customer-order-all-endings.mmd"))
        assertEquals(listOf(typedAt("6:11-44")), findingsOf("mermaid", "customer-order-all-endings.mmd", emptyList()))
    }

    @Test
    fun mistakesInMermaid() {
        val file = "arcadia-monolith/eventmodeling/mermaid/warehouse.mmd"
        val text = readTestFile(file).replaceFirst("PickingWaveCreated", "FulfillmentReadyToShip").replace("carrierCode: String, trackingNumber: String", "carrier: String, trackingNumber: Long")
        assertEquals(
            listOf("ERROR em.event-not-emitted 9:11-53", "ERROR em.input-required 18:11-46", "ERROR em.input-unknown 18:61-68", "ERROR em.input-type 18:78-92"),
            check(text, zdls, zfls, file).map { it.at.replace(" mermaid $file:", " ") }.sorted().sortedBy { it.substringAfter(':').substringBefore('-').toInt() },
        )
    }
}
