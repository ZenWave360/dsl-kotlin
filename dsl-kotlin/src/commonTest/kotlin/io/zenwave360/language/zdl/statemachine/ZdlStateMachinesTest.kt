package io.zenwave360.language.zdl.statemachine

import io.zenwave360.language.zdl.ZdlParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** spec:dsl-kotlin/state-machines#fv-r3: a lifecycle is checked on its own, from the ZDL. */
class ZdlStateMachinesTest {

    private fun zdl(transitions: String, initial: String = "SCHEDULED") = """
        @aggregate
        @lifecycle(field: status, initial: $initial)
        entity Fulfillment {
            orderId String
            status FulfillmentStatus
        }

        enum FulfillmentStatus {
            SCHEDULED
            READY_TO_SHIP
            CANCELLED
        }

        input FulfillmentInput {
            orderId String
        }

        service FulfillmentService for (Fulfillment) {
$transitions
        }
    """.trimIndent()

    private val consistent = """
            @transition(to: SCHEDULED)
            scheduleFulfillment(FulfillmentInput) Fulfillment
            @transition(from: SCHEDULED, to: READY_TO_SHIP)
            markReadyToShip(FulfillmentInput) Fulfillment
            @transition(from: [SCHEDULED, READY_TO_SHIP], to: CANCELLED)
            cancelFulfillment(FulfillmentInput) Fulfillment
    """

    private fun warnings(text: String) = ZdlParser().parseModel(text).getProblems().filter { it["severity"] == "WARNING" }

    /** The line, 1-based, of the first line of [text] that contains [fragment]. */
    private fun lineOf(text: String, fragment: String) = text.lines().indexOfFirst { fragment in it } + 1

    @Test
    fun aConsistentLifecycleHasNoWarningsAndItsTerminalStatesAreInformation() {
        val model = ZdlParser().parseModel(zdl(consistent))
        assertEquals(emptyList(), model.getProblems().map { it["message"] })

        val machine = ZdlStateMachines.of(model).single()
        assertEquals("Fulfillment", machine.entity)
        assertEquals(listOf("SCHEDULED", "READY_TO_SHIP", "CANCELLED"), machine.states)
        assertEquals("SCHEDULED", machine.initial)
        assertEquals(
            listOf("scheduleFulfillment" to emptyList(), "markReadyToShip" to listOf("SCHEDULED"), "cancelFulfillment" to listOf("SCHEDULED", "READY_TO_SHIP")),
            machine.transitions.map { it.method to it.from },
        )
        assertEquals(emptyList(), machine.unreachable)
        assertEquals(listOf("CANCELLED"), machine.terminal)
        val terminal = machine.findings.single()
        assertEquals(ZdlStateMachineSeverity.INFO, terminal.severity)
        assertEquals("State CANCELLED of Fulfillment is terminal: no transition leaves it.", terminal.message)
    }

    @Test
    fun aStateNoTransitionReachesIsAWarningOnTheLifecycle() {
        val text = zdl(
            """
            @transition(to: SCHEDULED)
            scheduleFulfillment(FulfillmentInput) Fulfillment
            @transition(from: SCHEDULED, to: READY_TO_SHIP)
            markReadyToShip(FulfillmentInput) Fulfillment
            """
        )
        val warning = warnings(text).single()
        assertEquals("State CANCELLED of Fulfillment cannot be reached from SCHEDULED.", warning["message"])
        assertEquals(lineOf(text, "@lifecycle"), (warning["location"] as IntArray)[2])
        assertEquals(listOf("CANCELLED"), ZdlStateMachines.of(ZdlParser().parseModel(text)).single().unreachable)
    }

    @Test
    fun aCreatingTransitionMakesItsStatesReachable() {
        val text = zdl(
            """
            @transition(to: [SCHEDULED, CANCELLED])
            scheduleFulfillment(FulfillmentInput) Fulfillment
            @transition(from: SCHEDULED, to: READY_TO_SHIP)
            markReadyToShip(FulfillmentInput) Fulfillment
            """
        )
        assertEquals(emptyList(), warnings(text).map { it["message"] })
        assertEquals(listOf("READY_TO_SHIP", "CANCELLED"), ZdlStateMachines.of(ZdlParser().parseModel(text)).single().terminal)
    }

    @Test
    fun twoTransitionsOfOneMethodThatLeaveTheSameStateAreAWarningOnTheSecond() {
        val text = zdl(
            consistent + """
            @transition(from: SCHEDULED, to: READY_TO_SHIP)
            @transition(from: [SCHEDULED, CANCELLED], to: CANCELLED)
            reschedule(FulfillmentInput) Fulfillment
            """
        )
        val warning = warnings(text).single()
        assertEquals("reschedule has two transitions that leave SCHEDULED.", warning["message"])
        assertEquals(lineOf(text, "@transition(from: [SCHEDULED, CANCELLED]"), (warning["location"] as IntArray)[2])
    }

    @Test
    fun twoCreatingTransitionsOfOneMethodAreAWarning() {
        val text = zdl(consistent + "\n@transition(to: SCHEDULED)\n@transition(to: CANCELLED)\nimportFulfillment(FulfillmentInput) Fulfillment")
        assertEquals(listOf("importFulfillment has two transitions that leave no state (create)."), warnings(text).map { it["message"] })
    }

    @Test
    fun aStateOutsideTheEnumInAnEarlierTransitionIsAWarningAndInTheLastOneTheValidatorsError() {
        val text = zdl(
            consistent + """
            @transition(to: DRAFT)
            @transition(from: SCHEDULED, to: SHIPPED)
            importFulfillment(FulfillmentInput) Fulfillment
            """
        )
        val problems = ZdlParser().parseModel(text).getProblems()
        val warning = problems.single { it["severity"] == "WARNING" }
        assertEquals("importFulfillment: DRAFT is not a state of Fulfillment (FulfillmentStatus).", warning["message"])
        assertEquals(lineOf(text, "@transition(to: DRAFT)"), (warning["location"] as IntArray)[2])
        assertEquals(listOf("SHIPPED is not a valid state value"), problems.filter { it["severity"] == null }.map { it["message"] })
    }

    @Test
    fun aWrongFieldOrInitialStaysTheValidatorsErrorAndIsNotRepeated() {
        val wrongInitial = ZdlParser().parseModel(zdl(consistent, initial = "DRAFT")).getProblems()
        assertEquals(listOf("DRAFT is not a valid value of enum FulfillmentStatus"), wrongInitial.map { it["message"] })

        val wrongField = ZdlParser().parseModel(zdl(consistent).replace("field: status", "field: state")).getProblems()
        assertTrue(wrongField.any { it["message"] == "state is not a field of this entity" }, wrongField.toString())
        assertTrue(wrongField.none { it["severity"] == "WARNING" }, wrongField.toString())
    }

    @Test
    fun anEntityWithoutLifecycleHasNoStateMachine() {
        val model = ZdlParser().parseModel(zdl(consistent).replace("@lifecycle(field: status, initial: SCHEDULED)", ""))
        assertEquals(emptyList(), ZdlStateMachines.of(model))
    }

    @Test
    fun aStateThatOnlyAPairLeftOutLeadsToCannotBeReached() {
        fun machine(outcomes: String) = ZdlStateMachines.of(ZdlParser().parseModel("""
            @aggregate
            @lifecycle(field: status, initial: PLACED)
            entity Order { status OrderStatus }
            enum OrderStatus { PLACED, SHIPPED, CANCELLED, RETURN_REQUESTED }
            service OrderService for (Order) {
                $outcomes
                @transition(from: [PLACED, SHIPPED], to: [CANCELLED, RETURN_REQUESTED])
                cancelOrder(id) Order
            }
        """)).single()
        // spec:dsl-kotlin/command-outcomes#co-r6: nothing leads to SHIPPED, the only state that RETURN_REQUESTED comes from
        assertEquals(listOf("SHIPPED", "RETURN_REQUESTED"), machine("@success(from: PLACED, to: CANCELLED)\n@success(from: SHIPPED, to: RETURN_REQUESTED)").unreachable)
        assertEquals(listOf("SHIPPED"), machine("").unreachable)
        // a `to` with no outcome is a gap, not a pair left out
        assertEquals(listOf("SHIPPED"), machine("@success(to: CANCELLED)").unreachable)
    }
}
