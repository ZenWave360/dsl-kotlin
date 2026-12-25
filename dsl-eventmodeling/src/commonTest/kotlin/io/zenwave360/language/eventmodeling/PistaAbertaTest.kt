package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.lint.ZflFile
import kotlin.test.Test
import kotlin.test.assertEquals

/** The event model of Pista Aberta, a booking application, against its own ZDLs and ZFLs. */
class PistaAbertaTest {

    private val file = "pista-aberta/eventmodeling/emlang/booking.em.yaml"
    private val zdls = listOf("accounts", "analytics", "bookings", "facilities", "notifications")
        .map { "pista-aberta/models/$it-domain-model.zdl" }.map { ZdlFile(it, readTestFile(it)) }
    private val zfls = listOf("account-erasure", "block-slots", "booking-lifecycle")
        .map { "pista-aberta/business-flows/$it-flow.zfl" }.map { ZflFile(it, readTestFile(it)) }

    private fun findings(text: String, zfls: List<ZflFile> = this.zfls) = check(text, zdls, zfls, file).map {
        "${it.at.replace(" emlang $file:", " ")} ${it.message}"
    }

    private val notShown = listOf(
        "WARNING em.input-not-shown 14:10-61 Command 'activateSlotTemplate' needs templateId, validFrom, which no earlier view shows. It is right if the person types it.",
        "WARNING em.input-not-shown 21:10-45 Command 'bookSlot' needs acceptedUsageRulesVersion, which no earlier view shows. It is right if the person types it.",
        "WARNING em.input-not-shown 36:10-52 Command 'bookAssistedSlot' needs unitId, startsAt, acceptedUsageRulesVersion, which no earlier view shows. It is right if the person types it.",
    )
    private val inNoFlow = listOf(
        "WARNING em.belongs-in-zfl 62:10-50 Command 'recordBooking' reacts to an event of another module, and no ZFL runs it on 'BookingConfirmed'.",
        "WARNING em.belongs-in-zfl 65:10-62 Command 'recordBookingModification' reacts to an event of another module, and no ZFL runs it on 'BookingModified'.",
    )

    @Test
    fun theWholeModelWithItsFlows() = assertEquals(notShown + inNoFlow, findings(readTestFile(file)))

    @Test
    fun withoutTheFlowsEveryAutomaticCommandBelongsInOne() {
        val expected = notShown +
            "WARNING em.belongs-in-zfl 54:10-60 Command 'sendNotification' reacts to an event of another module, and no ZFL runs it on 'BookingCancelled'." +
            inNoFlow +
            "WARNING em.belongs-in-zfl 68:10-62 Command 'recordBookingCancellation' reacts to an event of another module, and no ZFL runs it on 'BookingCancelled'."
        assertEquals(expected, findings(readTestFile(file), emptyList()))
    }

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
}
