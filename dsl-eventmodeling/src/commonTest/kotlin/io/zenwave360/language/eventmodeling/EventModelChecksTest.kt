package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.Fixture.errors
import io.zenwave360.language.eventmodeling.Fixture.slice
import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.model.EventModelFinding
import kotlin.test.Test
import kotlin.test.assertEquals

/** spec:flows/event-modeling#em-r7, spec:flows/event-modeling#em-r8, spec:flows/event-modeling#em-r9 */
class EventModelChecksTest {

    private fun assertOne(at: String, message: String, findings: List<EventModelFinding>) {
        assertEquals(listOf(at to message), findings.map { it.at.replace("flows/a.em.yaml:", "") to it.message })
    }

    @Test
    fun aServiceThatTheModuleLacks() =
        assertOne("ERROR em.service-missing emlang 3:10-34", "Service 'OrdersService' is not in Shop.", slice("c: Shop/OrdersService.place"))

    @Test
    fun aCommandThatTheServiceLacks() =
        assertOne("ERROR em.command-missing emlang 3:10-39", "Command 'placeOrderr' is not in service OrderService of Shop.", slice("c: Shop/OrderService.placeOrderr"))

    @Test
    fun aViewThatTheServiceLacks() =
        assertOne("ERROR em.view-missing emlang 3:10-32", "View 'list' is not in service OrderService of Shop.", slice("v: Shop/OrderService.list"))

    @Test
    fun anEventThatTheModuleLacksIsOnlyMissing() =
        assertOne("ERROR em.event-missing emlang 4:10-24", "Event 'OrderSold' is not in Shop.", errors("c: Shop/OrderService.placeOrder", "e: Shop/OrderSold"))

    @Test
    fun anEventThatNothingEmits() =
        assertOne(
            "ERROR em.event-not-emitted emlang 4:10-27", "Neither command 'placeOrder' nor any flow after it emits 'OrderShipped'.",
            errors("c: Shop/OrderService.placeOrder", "e: Shop/OrderShipped"),
        )

    @Test
    fun theEventsOfWithEventsItsAlternativesAndTheOutcomesAreEmitted() {
        assertEquals(emptyList(), errors("c: Shop/OrderService.cancelOrder", "e: Shop/OrderCancelled", "e: Shop/OrderLost"))
        assertEquals(emptyList(), errors("c: Shop/OrderService.archiveOrder", "e: Shop/OrderArchived"))
    }

    @Test
    fun anEventIsCheckedAgainstTheClosestCommandBeforeItAndNotBeforeTheFirst() {
        assertEquals(
            listOf("em.event-not-emitted"),
            errors("e: Shop/OrderShipped", "t: Someone", "c: Shop/OrderService.placeOrder", "t: Someone", "c: Shop/OrderService.cancelOrder", "e: Shop/OrderPlaced").map { it.ruleId },
        )
        // a command that is wrong hides nothing of the one before
        assertEquals(listOf("em.command-missing"), errors("c: Shop/OrderService.placeOrder", "c: Shop/OrderService.nothing", "e: Shop/OrderShipped").map { it.ruleId })
    }

    @Test
    fun anEventBetweenTwoCommandsIsRightWhenTheSecondListensToIt() {
        assertEquals(emptyList(), errors("c: Shop/OrderService.cancelOrder", "e: Shop/OrderPlaced", "c: Shop/OrderService.countOrder", "e: Shop/OrderCounted"))
        assertEquals(
            listOf("em.event-not-emitted"),
            errors("c: Shop/OrderService.cancelOrder", "e: Shop/OrderPlaced", "c: Shop/OrderService.archiveOrder").map { it.ruleId },
        )
    }

    @Test
    fun theInputDataAgainstTheZdl() {
        val findings = slice("c: Shop/OrderService.placeOrder\n      props:\n        sku: Long\n        tags: String[]\n        colour: String\n        note: 3")
        assertEquals(
            listOf(
                "ERROR em.input-required emlang 3:10-38" to "Command 'placeOrder' also requires quantity.",
                "ERROR em.input-type emlang 5:9-12" to "'sku' of command 'placeOrder' is String, not Long.",
                "ERROR em.input-unknown emlang 7:9-15" to "Command 'placeOrder' does not take 'colour'.",
            ),
            findings.map { it.at.replace("flows/a.em.yaml:", "") to it.message },
        )
    }

    @Test
    fun aListIsNotTheTypeOfItsItemsAndTheTypeOfAnIdIsNotChecked() {
        assertEquals(listOf("em.input-type"), errors("c: Shop/OrderService.placeOrder\n      props: { sku: String, quantity: Integer, tags: String }").map { it.ruleId })
        assertEquals(emptyList(), errors("c: Shop/OrderService.cancelOrder\n      props: { id: UUID }"))
    }

    @Test
    fun aCommandWithoutInputDataOrWithAnInputThatTheZdlDoesNotDefineHasNoneOfThose() {
        assertEquals(emptyList(), errors("c: Shop/OrderService.placeOrder", "c: Shop/OrderService.placeOrder\n      props: {}", "c: Shop/OrderService.unknownInput\n      props: { a: B }"))
    }

    @Test
    fun aViewThatChangesState() {
        assertOne("WARNING em.view-changes-state emlang 3:10-38", "'placeOrder' is a view, but it emits OrderPlaced.", slice("v: Shop/OrderService.placeOrder"))
        assertOne("WARNING em.view-changes-state emlang 3:10-36", "'seeOrder' is a view, but it has a @transition.", slice("v: Shop/OrderService.seeOrder"))
        assertEquals(emptyList(), slice("v: Shop/OrderService.listOrders"))
    }

    @Test
    fun whatNoEarlierViewShowsIsOneWarningPerCommand() {
        assertOne(
            "WARNING em.input-not-shown emlang 4:10-37", "Command 'shipOrder' needs orderId, address, which no earlier view shows. It is right if the person types it.",
            slice("t: Clerk/Orders", "c: Shop/OrderService.shipOrder", "v: Shop/OrderService.listOrders"),
        )
        assertOne(
            "WARNING em.input-not-shown emlang 5:10-37", "Command 'shipOrder' needs address, which no earlier view shows. It is right if the person types it.",
            slice("v: Shop/OrderService.listOrders", "t: Clerk/Orders", "c: Shop/OrderService.shipOrder"),
        )
        assertEquals(emptyList(), slice("v: Shop/OrderService.listOrders", "t: Clerk/Orders", "c: Shop/OrderService.cancelOrder"))
    }

    @Test
    fun whatNobodyAsksForNeedsNoView() {
        assertEquals(emptyList(), slice("c: Shop/OrderService.shipOrder"))
        assertEquals(emptyList(), slice("e: Shop/OrderPlaced", "c: Shop/OrderService.shipOrder"))
    }

    @Test
    fun aListOfIdsIsShownByAViewWithTheId() {
        val zdls = listOf(ZdlFile("models/shop.zdl", Fixture.SHOP.replace("orderId String required, address", "orderIds String[] required, address")))
        val findings = slice("v: Shop/OrderService.listOrders", "t: Clerk/Orders", "c: Shop/OrderService.shipOrder", zdls = zdls)
        assertEquals("Command 'shipOrder' needs address, which no earlier view shows. It is right if the person types it.", findings.single().message)
    }

    @Test
    fun aViewWhoseDataAreNotKnownSilencesTheWarning() {
        assertEquals(emptyList(), slice("v: Shop/OrderService.searchAnywhere", "t: Clerk/Orders", "c: Shop/OrderService.shipOrder"))
        assertEquals(listOf("em.view-missing"), slice("v: Shop/OrderService.nothing", "t: Clerk/Orders", "c: Shop/OrderService.shipOrder").map { it.ruleId })
    }

    @Test
    fun theViewsAreThoseOfTheTimelineAndTheSameCommandInSeveralIsOneFinding() {
        val slices = "slices:\n  See:\n    - v: Shop/OrderService.listOrders\n  Cancel:\n    - t: Clerk/Orders\n    - c: Shop/OrderService.cancelOrder\n"
        fun missing(timelines: String) = check(slices + timelines, Fixture.zdls).map { it.at }
        val finding = "WARNING em.input-not-shown emlang a.em.yaml:6:10-39"
        assertEquals(emptyList(), missing(""))
        assertEquals(listOf(finding), missing("timelines:\n  A:\n    - Cancel\n    - See\n"))
        assertEquals(listOf(finding), missing("timelines:\n  A:\n    - Cancel\n  B:\n    - Cancel\n    - Cancel\n  C:\n    - See\n    - Cancel\n"))
    }

    @Test
    fun aTimelineThatNamesASliceThatDoesNotExist() {
        val finding = check("slices:\n  A:\ntimelines:\n  T:\n    - A\n    - Bee\n", emptyList()).single()
        assertEquals("ERROR em.slice-missing emlang a.em.yaml:6:7-10", finding.at)
        assertEquals("There is no slice 'Bee'.", finding.message)
    }

    @Test
    fun anAliasIsOneFindingAtItsAnchor() {
        assertEquals(listOf("ERROR em.event-missing emlang flows/a.em.yaml:3:13-25"), slice("e: &x Shop/Nothing", "e: *x").map { it.at })
    }

    @Test
    fun severalFindingsOfAModuleAreInTheOrderOfTheFile() {
        val lines = slice("e: Shop/B", "e: Shop/A", "c: Shop/OrderService.x").map { it.sourceRef.line }
        assertEquals(listOf(3, 4, 5), lines)
    }

    @Test
    fun aZdlWithSemanticProblemsIsStillUsed() {
        val zdl = ZdlFile("models/shop.zdl", Fixture.SHOP + "\n entity Broken { a NoSuchType }")
        assertEquals(emptyList(), errors("c: Shop/OrderService.placeOrder", "e: Shop/OrderPlaced", zdls = listOf(zdl)))
    }

    @Test
    fun aTriggerEndsTheEventsOfACommand() {
        assertEquals(emptyList(), errors("c: Shop/OrderService.placeOrder", "e: Shop/OrderPlaced", "t: Clerk/Orders", "e: Shop/OrderShipped"))
    }

    /** spec:flows/event-modeling#em-r8 */
    @Test
    fun anEventThatOnlyALaterViewReadsIsNotOfTheCommand() {
        val list = "v: Shop/OrderService.listOrders"
        val step = arrayOf("c: Shop/OrderService.placeOrder", "e: Shop/OrderPlaced")
        assertEquals(emptyList(), errors(*step, list, "e: Shop/OrderShipped", list))
        // without the earlier view, or without the later one
        assertEquals(listOf(5), errors(*step, "e: Shop/OrderShipped", list).map { it.sourceRef.line })
        assertEquals(listOf(6), errors(*step, list, "e: Shop/OrderShipped").map { it.sourceRef.line })
        assertEquals(listOf(4), errors("c: Shop/OrderService.placeOrder", "e: Shop/OrderShipped", list, "e: Shop/OrderPlaced", list).map { it.sourceRef.line })
    }

    @Test
    fun aViewBetweenThePersonAndTheCommandShowsItsData() {
        val findings = slice("t: Clerk/Orders", "v: Shop/OrderService.listOrders", "c: Shop/OrderService.shipOrder")
        assertEquals("Command 'shipOrder' needs address, which no earlier view shows. It is right if the person types it.", findings.single().message)
    }

    @Test
    fun theFieldsOfACopyAreInputAndAreShown() {
        val shop = Fixture.SHOP.replace("input ShipInput { orderId String required, address String required }",
            "input Address { address String required }\n @copy(Address) input ShipInput { orderId String required }\n @copy(ShipInput) output Shipment { sku String }")
            .replace("listOrders() Order[]", "listOrders() Order[]\n listShipments() Shipment[]")
        val zdls = listOf(ZdlFile("models/shop.zdl", shop))
        val ship = "c: Shop/OrderService.shipOrder\n      props: "
        assertEquals(emptyList(), errors("$ship{ orderId: String, address: String }", zdls = zdls))
        assertEquals(listOf("em.input-required"), errors("$ship{ orderId: String }", zdls = zdls).map { it.ruleId })
        assertEquals(emptyList(), slice("v: Shop/OrderService.listShipments", "t: Clerk/Orders", "c: Shop/OrderService.shipOrder", zdls = zdls))
    }

    /** spec:flows/event-modeling#em-r19 */
    @Test
    fun aViewShowsWhatItsQueryReturns() {
        fun found(view: String, props: String) = slice("v: Shop/$view\n      props: $props").map { "${it.severity} ${it.ruleId} ${it.sourceRef.column}-${it.endColumn} ${it.message}" }
        assertEquals(emptyList(), found("OrderService.listOrders", "{ total: BigDecimal, id: UUID, orderId: String, sku: String, lines: [{ sku: String }] }"))
        assertEquals(emptyList(), found("OrderService.listOrders", "{ orders: [{ total: BigDecimal, lines: 'OrderLine[]' }] }"))
        assertEquals(emptyList(), found("listOrders", "{ orders: 'Order[]' }"))
        assertEquals(listOf("WARNING em.output-unknown 16-21 View 'listOrders' does not return 'owner'."), found("listOrders", "{ owner: String }"))
        assertEquals(listOf("WARNING em.output-unknown 27-32 View 'listOrders' does not return 'owner'."), found("listOrders", "{ orders: [{ owner: String }] }"))
        assertEquals(listOf("WARNING em.output-type 16-21 'total' of view 'listOrders' is BigDecimal, not Integer."), found("listOrders", "{ total: Integer }"))
        assertEquals(listOf("WARNING em.output-type 16-21 'lines' of view 'listOrders' is OrderLine[], not OrderLine."), found("listOrders", "{ lines: OrderLine }"))
        assertEquals(listOf("WARNING em.output-type 16-21 'total' of view 'listOrders' is BigDecimal, not { … }[]."), found("listOrders", "{ total: [{ a: B }] }"))
        assertEquals(listOf("WARNING em.output-unknown 26-27 View 'listOrders' does not return 'a'."), found("listOrders", "{ lines: [{ a: B }] }"))
        assertEquals(emptyList(), found("searchAnywhere", "{ anything: String }"))
        // the array has no name in a view of one only
        assertEquals(listOf("em.view-changes-state", "em.output-unknown"), slice("v: Shop/seeOrder\n      props: { orders: [{ total: BigDecimal }] }").map { it.ruleId })
    }

    /** spec:flows/event-modeling#em-r6 */
    @Test
    fun aModelBeforeItsZdlsIsNotWrong() {
        val command = "c: Shop/OrderService.placeOrder"
        assertEquals(listOf("INFO em.module-missing"), slice(command, zdls = emptyList()).map { "${it.severity} ${it.ruleId}" })
        assertEquals(listOf("ERROR em.module-missing"), slice(command, zdls = Fixture.zdls.drop(1)).map { "${it.severity} ${it.ruleId}" })
    }

    /** spec:flows/event-modeling#em-r19: it is said at the datum, and one that the ZDL does not require may be written either way. */
    @Test
    fun aDatumThatTheZdlRequiresIsNotOptional() {
        fun found(props: String) = errors("c: Shop/OrderService.placeOrder\n      props: $props").map { it.at.substringBefore(" emlang") + " " + it.message }
        assertEquals(listOf("ERROR em.input-required Command 'placeOrder' requires 'sku', which is optional here."), found("{ sku?: String, quantity: Integer }"))
        assertEquals(listOf("em.input-required 16", "em.input-required 10").sorted(), errors("c: Shop/OrderService.placeOrder\n      props: { sku?: String }").map { "${it.ruleId} ${it.sourceRef.column}" }.sorted())
        assertEquals(emptyList(), found("{ sku: String, quantity: Integer, note?: String }") + found("{ sku: String, quantity: Integer, note: String }"))
        assertEquals(emptyList(), slice("v: Shop/listOrders\n      props: { total?: BigDecimal }"))
    }
}
