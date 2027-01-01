package io.zenwave360.language.docs

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** The event models in a dossier, and what no use case reaches: spec:flows/dossier#dos-r26 #dos-r27, and the types of the glossary, #dos-r12. */
class DossierEventModelsTest {
    private val docs = DslDocs()

    private val bookings = """
        config { title "Club - Bookings" id "club:bookings" }
        @aggregate entity Booking { channel BookingChannel required }
        enum BookingChannel { ONLINE(1) DESK(2) }
        enum Unused { A(1) }
        input BookSlot { unitId String }
        @rest("/bookings")
        service BookingService for (Booking) {
            @post
            bookSlot(BookSlot) Booking withEvents BookingConfirmed
            @put("/{id}")
            modifyBooking(id, BookSlot) Booking
            @get
            listMyBookings() Booking[]
            @get("/old")
            listOldBookings() Booking[]
        }
        event BookingConfirmed { bookingId String }
    """.trimIndent()

    private val citizen = """
        # Citizen

        ## Book a slot

        ```mermaid
        eventmodeling

        tf 01 ui Citizen.NewBooking
        tf 02 cmd Booking.bookSlot [[BookSlot]]
        tf 03 evt Booking.BookingConfirmed ->> 02
        tf 04 rmo Booking.listMyBookings ->> 02
        tf 05 ui Citizen.MyBookings

        data BookSlot {
          unitId: String
        }
        ```

        ## Look

        ```mermaid
        eventmodeling

        tf 01 rmo Booking.listMyBookings
        tf 02 ui Citizen.MyBookings
        ```
    """.trimIndent()

    private val glossary = """
        | Identifier | Term | Definition |
        |---|---|---|
        | `BookingChannel` | Booking channel | How it was made. |
        | `Unused` | Unused | Nothing shows it. |
    """.trimIndent()

    private fun useCase(name: String, links: String) =
        DocsSource(SourceKind.USE_CASE, "use-cases/$name.md", "# $name\n\n- **Actor:** Ann\n- **Goal:** g\n- **Outcomes:**\n  - it is booked\n- **Model:** $links\n")

    private val book = useCase("Book", "[citizen: Book a slot](../em/citizen.md#book-a-slot)")

    private fun club(vararg useCases: DocsSource, model: String = citizen) = DossierInput(
        useCases.toList() + DocsSource(SourceKind.EVENT_MODEL, "em/citizen.md", model) + DocsSource(SourceKind.ZDL, "models/bookings.zdl", bookings) + DocsSource(SourceKind.GLOSSARY, "GLOSSARY.md", glossary),
    )

    private fun messages(dossier: Dossier) = dossier.problems.map { "${it.source}: ${it.message}" }

    @Test
    fun aUseCaseShowsItsDiagramAndTheOthersLinkToIt() {
        val content = docs.dossier(club(book, useCase("Again", "[the booking](../em/citizen.md#book-a-slot)"))).content
        assertContains(content, "- **Outcomes:**\n  - it is booked\n- **Design:** [`bookSlot`](models/bookings.zdl#L9 \"Command BookingService.bookSlot\") · [`listMyBookings`](models/bookings.zdl#L13 \"Command BookingService.listMyBookings\") · [`Booking`](models/bookings.zdl#L2 \"Aggregate Booking\") · [`BookingConfirmed`](models/bookings.zdl#L17 \"Event BookingConfirmed\")\n- **Source:** [`use-cases/Book.md`](use-cases/Book.md)\n\n#### citizen: Book a slot\n\nSource: [`em/citizen.md`](em/citizen.md#book-a-slot).\n\n```mermaid\neventmodeling\n")
        assertContains(content, "- **Model:** [the booking](#citizen-book-a-slot)")
        assertEquals(1, Regex("```mermaid").findAll(content).count())
    }

    @Test
    fun whatTheDiagramNamesIsReached() {
        assertEquals(listOf("Command BookingService.bookSlot", "Command BookingService.listMyBookings", "Aggregate Booking", "Event BookingConfirmed"), design(docs.dossier(club(book)).content, "Book"))
        assertEquals(listOf("Command BookingService.listMyBookings", "Aggregate Booking"), design(docs.dossier(club(useCase("See", "[look](../em/citizen.md#look)"))).content, "See"))
    }

    @Test
    fun aLinkWithoutAnAnchorHasEveryDiagram() {
        val content = docs.dossier(club(useCase("All", "[citizen](../em/citizen.md)"))).content
        assertContains(content, "#### Book a slot\n")
        assertContains(content, "#### Look\n\nSource: [`em/citizen.md`](em/citizen.md#look).\n\n```mermaid")
    }

    @Test
    fun aTypeOfTheGlossaryGoesWithWhatShowsIt() {
        fun terms(useCase: DocsSource): List<String> {
            val iteration = DocsSource(SourceKind.ITERATION, "iteration.md", "# I\n\n## Use cases\n\n- [u](${useCase.path})\n")
            val input = club(useCase).let { it.copy(sources = it.sources + iteration, from = iteration.path) }
            return docs.dossier(input).content.substringAfter("## Glossary\n", "").lines().filter { it.startsWith("| ") }.drop(2).map { it.split(" | ").first().removePrefix("| ") }
        }
        assertEquals(listOf("Booking channel `BookingChannel`", "`Booking`"), terms(book))
        assertEquals(emptyList(), terms(useCase("None", "[e](../models/bookings.zdl#BookingConfirmed)")))
    }

    @Test
    fun aCommandThatNoUseCaseReachesIsAWarning() {
        assertEquals(listOf("models/bookings.zdl: no use case reaches BookingService.modifyBooking"), messages(docs.dossier(club(book))))
        val both = club(book, useCase("Change", "[modify](../models/bookings.zdl#BookingService.modifyBooking)"))
        assertEquals(emptyList(), messages(docs.dossier(both)))
        // A service that no use case is about says nothing.
        assertEquals(listOf("em/citizen.md: no use case links to this event model"), messages(docs.dossier(club(useCase("Event", "[e](../models/bookings.zdl#BookingConfirmed)")))))
    }

    @Test
    fun whatIsWrongInALinkedDiagramIsAWarning() {
        val wrong = club(book, useCase("Bad", "[x](../em/citizen.md#nothing)"), model = citizen.replace("evt Booking.BookingConfirmed", "evt Booking.BookingLost"))
        val messages = messages(docs.dossier(wrong))
        assertContains(messages, "use-cases/Bad.md: the link em/citizen.md#nothing finds no diagram")
        assertContains(messages, "em/citizen.md: Book a slot: Event 'BookingLost' is not in Booking.")
    }

    @Test
    fun theTextOfADiagramCannotCloseItsBlock() {
        val model = citizen.replace("```mermaid\neventmodeling\n\ntf 01 rmo", "````mermaid\neventmodeling\n%% ```\n\ntf 01 rmo").replace("Citizen.MyBookings\n```\n", "Citizen.MyBookings\n````\n")
        assertFalse("```\n\n```" in docs.dossier(club(useCase("See", "[look](../em/citizen.md#look)"), model = model)).content)
    }

    /** spec:flows/dossier#dos-r28 */
    @Test
    fun eachElementLinksToItsPlaceInItsFile() {
        val content = docs.dossier(club(book).copy(design = DossierDesign(commands = true, events = true))).content
        fun line(text: String) = bookings.lines().indexOfFirst { text in it } + 1
        for (text in listOf("@aggregate entity Booking", "bookSlot(BookSlot)", "listMyBookings()", "event BookingConfirmed")) {
            assertContains(content, "[`models/bookings.zdl:${line(text)}`](models/bookings.zdl#L${line(text)})")
        }
    }

    /** spec:flows/dossier#dos-r32 */
    @Test
    fun aFileIsNamedByItsPathFromTheRootOfItsRepository() {
        val input = club(book).copy(base = "C:/work/club/docs")
        fun source(root: String?) = docs.dossier(input.copy(root = root)).content.lines().first { it.startsWith("- **Source:**") }
        assertEquals("- **Source:** [`docs/use-cases/Book.md`](use-cases/Book.md)", source("C:/work/club"))
        assertEquals("- **Source:** [`use-cases/Book.md`](use-cases/Book.md)", source("C:/work/club/docs/"))
        // Without a root, or with one that does not hold the dossier.
        for (root in listOf(null, "C:/work/other")) assertEquals("- **Source:** [`use-cases/Book.md`](use-cases/Book.md)", source(root))
    }

    @Test
    fun aPathIsEncodedInItsLink() {
        val odd = book.copy(path = "use cases/a (b) ñ.md", content = book.content.replace("../em", "../em"))
        assertContains(docs.dossier(club(odd)).content, "](use%20cases/a%20%28b%29%20%C3%B1.md)")
    }

    @Test
    fun aDiagramIsCompared() {
        val input = club(book)
        val before = input.sources.map { if (it.kind == SourceKind.EVENT_MODEL) it.copy(content = citizen.replace("tf 05 ui Citizen.MyBookings\n", "")) else it }
        val content = docs.dossier(input.copy(since = DossierSince("v1", before))).content
        assertContains(content, "**Event models**\n\n- Changed: [Book a slot](#citizen-book-a-slot) (diagram)")
        assertContains(content, "#### citizen: Book a slot\n\n**Changed**\n\nSource: ")
    }
}
