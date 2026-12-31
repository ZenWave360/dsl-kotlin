package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.lint.ZflFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The event model of Pista Aberta, a booking application, against its own ZDLs and ZFLs. */
class PistaAbertaTest {

    private val file = "pista-aberta/eventmodeling/emlang/booking.em.yaml"
    private val zdls = listOf("accounts", "analytics", "bookings", "facilities", "notifications")
        .map { "pista-aberta/models/$it-domain-model.zdl" }.map { ZdlFile(it, readTestFile(it)) }
    private val zfls = listOf("account-erasure", "block-slots", "booking-lifecycle")
        .map { "pista-aberta/business-flows/$it-flow.zfl" }.map { ZflFile(it, readTestFile(it)) }

    private fun findings(text: String, zfls: List<ZflFile> = this.zfls, zdls: List<ZdlFile> = this.zdls) = check(text, zdls, zfls, file).map {
        "${it.at.replace(" emlang $file:", " ")} ${it.message}"
    }

    private val notShown = listOf(
        "WARNING em.input-not-shown 14:10-61 Command 'activateSlotTemplate' needs templateId, validFrom, which no earlier view shows. It is right if the person types it.",
        "WARNING em.input-not-shown 21:10-45 Command 'bookSlot' needs acceptedUsageRulesVersion, which no earlier view shows. It is right if the person types it.",
        "WARNING em.input-not-shown 36:10-52 Command 'bookAssistedSlot' needs unitId, startsAt, acceptedUsageRulesVersion, which no earlier view shows. It is right if the person types it.",
    )

    @Test
    fun theWholeModelWithItsFlows() = assertEquals(notShown, findings(readTestFile(file)))

    /** Its automatic commands are single reactions: the `@listener` of the ZDL says it all. */
    @Test
    fun theWholeModelWithoutThem() = assertEquals(notShown, findings(readTestFile(file), emptyList()))

    @Test
    fun theExampleOfTheBriefWithItsInputData() {
        val text = """
            slices:
              Open slots for booking:
                - t: Municipal manager/Slot templates
                - c: Facilities/SlotTemplateService.activateSlotTemplate
                - e: Facilities/SlotTemplateActivated
              Find a free slot:
                - e: Facilities/SlotTemplateActivated
                - v: Bookings/SlotAvailabilityService.getSlotAvailability
              Book a slot:
                - t: Citizen/Free slots
                - c: Bookings/MyBookingsService.bookSlot
                  props:
                    unitId: String
                    startsAt: LocalDateTime
                    partySize: Integer
                    acceptedUsageRulesVersion: Integer
                - e: Bookings/BookingConfirmed
                - v: Bookings/MyBookingsService.listMyBookings
              Cancel a booking:
                - t: Citizen/My bookings
                - c: Bookings/MyBookingsService.cancelBooking
                  props:
                    id: String
                - e: Bookings/BookingCancelled
                - v: Bookings/MyBookingsService.listMyBookings
            timelines:
              Citizen:
                - Open slots for booking
                - Find a free slot
                - Book a slot
                - Cancel a booking
        """.trimIndent()
        assertEquals(
            listOf(
                "WARNING em.input-not-shown 4:10-61 Command 'activateSlotTemplate' needs templateId, validFrom, which no earlier view shows. It is right if the person types it.",
                "WARNING em.input-not-shown 11:10-45 Command 'bookSlot' needs acceptedUsageRulesVersion, which no earlier view shows. It is right if the person types it.",
            ),
            findings(text),
        )
    }

    /** The findings with line [line] changed, but for the data that no view shows. */
    private fun idsWith(line: Int, from: String, to: String): List<String> {
        val lines = readTestFile(file).lines().toMutableList()
        assertTrue(from in lines[line - 1])
        lines[line - 1] = lines[line - 1].replace(from, to)
        return (findings(lines.joinToString("\n")) - notShown).map { it.split(" ").take(3).joinToString(" ") }
    }

    /** spec:flows/event-modeling#em-r8: what is not known gives no finding. */
    @Test
    fun oneMistakeIsOneFinding() {
        assertEquals(listOf("ERROR em.event-missing 64:10-35"), idsWith(64, "BookingModified", "BookingModifiedd"))
        assertEquals(listOf("ERROR em.command-missing 65:10-63"), idsWith(65, "recordBookingModification", "recordBookingModificationn"))
    }

    @Test
    fun aZdlHalfWrittenIsOneFinding() {
        val halfWritten = zdls.map { if ("bookings" in it.path) ZdlFile(it.path, readTestFile(it.path) + "\nentity Half {{{") else it }
        assertEquals(listOf("em.input-not-shown", "em.zdl-invalid"), findings(readTestFile(file), zdls = halfWritten).map { it.split(" ")[1] })
    }
}
