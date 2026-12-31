package io.zenwave360.language.zdl.view

import io.zenwave360.language.zdl.ZdlParser
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** spec:dsl-kotlin/zdl-diagrams#zd-r1 */
class ZdlCommandToMermaidClassDiagramTransformerTest {

    private val transformer = ZdlCommandToMermaidClassDiagramTransformer()

    private fun domain(zdl: String) = ZdlDomain(ZdlParser().parseModel(zdl.trimIndent()))

    private fun transform(zdl: String) = transformer.transform(domain(zdl))

    private fun links(mermaid: String) = mermaid.lines().map { it.trim() }.filter { "-->" in it || "..>" in it || "<--" in it }

    /** The `class` block of [id], without its label line. */
    private fun block(mermaid: String, id: String) = mermaid.substringAfter("class $id {\n").substringBefore("    }\n").lines().map { it.trim() }.filter { it.isNotEmpty() }

    private val bookings = domain(
        """
        config { id "urn:gal.pistaaberta:bookings" }
        apis { zdl client FacilitiesZdl "./facilities.zdl" zdl client UserAccountsZdl "./accounts.zdl" }
        @aggregate entity Booking { reference String status BookingStatus }
        enum BookingStatus { CONFIRMED CANCELLED }
        enum BookingChannel { ONLINE ASSISTED }
        input BookSlotInput { unitId String channel BookingChannel guest GuestInput { name String } }
        output BookingRejected { reason String }
        event BookingConfirmed { reference String }
        service MyBookingsService for (Booking) {
            @calls(zdl: FacilitiesZdl, command: FacilityCatalogService.getBookingTerms)
            @calls(zdl: UserAccountsZdl, command: AccountService.checkBookingHolder)
            @calls(command: SlotOccupancyService.occupySeats)
            @calls(command: SlotOccupancyService.releaseSeats)
            bookSlot(BookSlotInput) Booking | BookingRejected | BookingSlotFull withEvents BookingConfirmed
        }
        service SlotOccupancyService for (Booking) { occupySeats(id) releaseSeats() }
        """,
    )
    private val facilities = domain(
        """
        config { id "urn:gal.pistaaberta:sports-facilities" }
        input GetBookingTermsInput { unitId String }
        output BookingTermsResult { allowed Boolean }
        service FacilityCatalogService for (Facility) { getBookingTerms(GetBookingTermsInput) BookingTermsResult }
        """,
    )

    @Test
    fun aCommandSaysAllThatItTakesCallsReturnsAndPublishesInTheOrderOfExecution() {
        val diagram = ZdlCommandToMermaidClassDiagramTransformer { client -> facilities.takeIf { client == "FacilitiesZdl" } }
            .transform(bookings, "MyBookingsService", "bookSlot")!!.mermaid

        assertTrue(diagram.startsWith(MermaidLight.FRONT_MATTER + "classDiagram\n    direction LR\n"))
        assertEquals(listOf("<<input>>", "unitId String", "channel BookingChannel", "guest GuestInput"), block(diagram, "input"))
        assertEquals(listOf("<<service>>", "bookSlot(BookSlotInput) Booking"), block(diagram, "service"))
        // The module and the signature of a client whose ZDL was read, those of one that was not, and those of the same ZDL.
        assertEquals(listOf("<<sports-facilities>>", "getBookingTerms(GetBookingTermsInput) BookingTermsResult"), block(diagram, "called_0"))
        assertEquals(listOf("<<user-accounts>>", "checkBookingHolder"), block(diagram, "called_1"))
        assertEquals(listOf("<<bookings>>", "occupySeats(id)", "releaseSeats()"), block(diagram, "called_2"))
        assertEquals(listOf("<<output>>", "reference String", "status BookingStatus"), block(diagram, "output"))
        assertEquals(listOf("<<errors>>", "BookingRejected", "BookingSlotFull"), block(diagram, "errors"))
        assertEquals(listOf("<<event>>", "reference String"), block(diagram, "event_0"))
        assertEquals(
            listOf(
                "input --> service",
                "service ..> called_0 : 1. calls",
                "service ..> called_1 : 2. calls",
                "service ..> called_2 : 3, 4. calls",
                "service --> output : returns",
                "service --> errors : or fails with",
                "service --> event_0 : publishes",
            ),
            links(diagram).take(7),
        )
    }

    @Test
    fun theEnumsAndEntitiesOfTheFieldsHaveTheirStereotype() {
        val diagram = transform(
            """
            @aggregate entity Order { status Status lines Line[] customer Customer }
            entity Line { sku String size Size }
            @aggregate entity Customer { name String tier Tier }
            enum Status { NEW PAID }
            enum Size { S L }
            enum Tier { GOLD }
            input PlaceInput { size Size lines Line[] address Address { city String } }
            service Orders for (Order) { place(PlaceInput) Order }
            """,
        ).single().mermaid

        // Left of the service, the types of the input; right of it, those of the output. Size and Line are used on both.
        val types = Regex("class (type_\\d+)\\[\"(\\w+)\"\\]").findAll(diagram).associate { it.groupValues[1] to it.groupValues[2] }
        assertEquals(listOf("Address", "Customer", "Line", "Line", "Size", "Size", "Status"), types.values.sorted())
        val stereotypes = types.map { (id, name) -> name to block(diagram, id).first() }.toSet()
        assertEquals(
            setOf("Address" to "<<embedded>>", "Customer" to "<<aggregate>>", "Line" to "<<entity>>", "Size" to "<<enumeration>>", "Status" to "<<enumeration>>"),
            stereotypes,
        )
        fun named(link: String) = types.entries.fold(link) { text, (id, name) -> text.replace(Regex("\\b$id\\b"), name) }
        assertEquals(
            setOf(
                "Size <-- input : size", "Line \"*\" <-- input : lines", "Address <-- input : address", "Size <-- Line : size",
                "output --> Status : status", "output --> \"*\" Line : lines", "output --> Customer : customer", "Line --> Size : size",
            ),
            links(diagram).map(::named).filter { "service" !in it }.toSet(),
        )
        // The root of another aggregate is not followed.
        assertFalse(diagram.contains("GOLD"))
    }

    @Test
    fun theArrowsToATypeWithSeveralOwnersGoLast() {
        val diagram = transform(
            """
            entity Booking { channel Channel status Status }
            enum Channel { ONLINE }
            enum Status { CONFIRMED }
            event Booked { channel Channel }
            service Bookings for (Booking) { book() Booking withEvents Booked }
            """,
        ).single().mermaid

        assertEquals(listOf("status", "channel", "channel"), links(diagram).drop(2).map { it.substringAfter(" : ") })
    }

    @Test
    fun theAnnotationsOfTheCommandAreAboveItsSignature() {
        val diagram = transform(
            """
            @aggregate @lifecycle(field: status, initial: CONFIRMED) entity Booking { status Status }
            enum Status { CONFIRMED }
            rules (Booking) { ownBookingsOnly "x" oneSlot "y" }
            service Bookings for (Booking) {
                @ui(onSuccess: "redirect:bookingsList")
                @post("/{id}/modifications")
                @transition(from: CONFIRMED, to: CONFIRMED)
                @rules(oneSlot)
                @rules(ownBookingsOnly)
                @calls(command: Bookings.check)
                @audited
                modify(id) Booking
                @ui(onFailure: { BookingRejected: "redirect:bookingsList", BookingSlotFull: "redirect:bookingsList", Other: "<b>x</b>" })
                check()
            }
            """,
        )
        fun decoded(text: String) = Regex("#(\\d+);").replace(text) { it.groupValues[1].toInt().toChar().toString() }
        val lines = block(diagrams(diagram, "modify"), "service")

        assertEquals(
            listOf(
                "<<service>>", "@ui(onSuccess: \"redirect:bookingsList\")", "@post(\"/{id}/modifications\")", "@transition(from: CONFIRMED, to: CONFIRMED)",
                "@rules(oneSlot)", "@rules(ownBookingsOnly)", "@audited", "modify(id) Booking",
            ),
            lines.map(::decoded),
        )
        // Only the signature has a plain parenthesis: with one, Mermaid puts a line among the methods.
        assertEquals(1, lines.count { "(" in it })
        val long = decoded(block(diagrams(diagram, "check"), "service")[1])
        assertEquals(80, long.length)
        assertTrue(long.startsWith("@ui(onFailure: { BookingRejected: \"redirect:bookingsList\"") && long.endsWith("…"), long)
    }

    private fun diagrams(all: List<CommandClassDiagram>, command: String) = all.single { it.command == command }.mermaid

    @Test
    fun aTypeThatRefersToItselfIsDrawnOnce() {
        val diagram = transform("entity Node { name String next Node } service Nodes for (Node) { find(id) Node }").single().mermaid

        assertFalse(diagram.contains("type_"))
        assertContains(links(diagram), "output --> output : next")
    }

    @Test
    fun aQueryHasTheSameDiagram() {
        val diagram = transform("input Filter { name String } output Row { name String } service Rows for (Row) { list(Filter) Row[] }").single().mermaid

        assertEquals(listOf("<<service>>", "list(Filter) Row#91;#93;"), block(diagram, "service"))
        assertEquals(listOf("input --> service", "service --> output : returns"), links(diagram))
    }

    @Test
    fun whatACommandDoesNotHaveIsNotDrawn() {
        val diagrams = transform(
            """
            input CancelInput { reason String }
            entity Order { id Long }
            service Orders for (Order) { findOrder() Order cancel(CancelInput) ping() }
            """,
        )

        assertEquals(listOf(listOf("service --> output : returns"), listOf("input --> service"), emptyList()), diagrams.map { links(it.mermaid) })
        assertEquals(listOf("findOrder() Order", "cancel(CancelInput)", "ping()"), diagrams.map { block(it.mermaid, "service").last() })
        for (stereotype in listOf("<<input>>", "<<output>>", "<<errors>>", "<<event>>")) assertFalse(diagrams.last().mermaid.contains(stereotype))
    }

    @Test
    fun anEntityThatIsInputAndOutputAndEachEventHaveTheirOwnClass() {
        val diagram = transform(
            """
            entity Item { value String }
            event First { value String }
            event Second { value String }
            service Items for (Item) { update(id, Item?) Item? withEvents First [Second | Third] }
            """,
        ).single().mermaid

        assertEquals("update(id, Item?) Item?", block(diagram, "service").last())
        for (label in listOf("input[\"Item\"]", "output[\"Item\"]", "event_0[\"First\"]", "event_1[\"Second\"]", "event_2[\"Third\"]")) assertContains(diagram, "class $label")
    }

    @Test
    fun sameNamedMethodsAreDistinguishedByTheirService() {
        val diagrams = transform("service Checkout for (Order) { place() } service Retry for (Order) { place() }")

        assertEquals(listOf("Checkout" to "place", "Retry" to "place"), diagrams.map { it.service to it.command })
        assertEquals(listOf("Checkout", "Retry"), diagrams.map { it.mermaid.substringAfter("class service[\"").substringBefore("\"]") })
    }

    @Test
    fun hostileNamesAreSafe() {
        val service = ZdlService("Order[x] Service", emptyList(), null, emptyList())
        val command = ZdlCommand(service.name, "place{Order}\"", false, "Place<Input>", false, "Order;drop", false, false, emptyList(), false, null, null)

        val diagram = transformer.transform(service, command).mermaid

        assertEquals("placeOrder(PlaceInput) Orderdrop", block(diagram, "service").last())
        assertContains(diagram, "class service[\"Orderx Service\"]")
        assertFalse(diagram.contains("{Order}") || diagram.contains(";drop"))
    }

    @Test
    fun anUnknownServiceOrMethodHasNoDiagram() {
        assertNull(transformer.transform(bookings, "MyBookingsService", "missing"))
        assertNull(transformer.transform(bookings, "Missing", "bookSlot"))
    }
}
