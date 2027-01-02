package io.zenwave360.language.docs

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** What is done without any LLM for a Spec Tour, spec:flows/spec-walkthrough. */
class SpecTourTest {
    private val tours = SpecTours()
    private val useCase = "use-cases/01-book.md"

    private val bookings = """
        config { title "Bookings" }
        apis {
            asyncapi(client) CourtsZdl { uri "courts.zdl" }
        }
        /** A booking. */
        @aggregate
        entity Booking {
            seats Integer /* not a brace } */
            status BookingStatus
        }
        rules (Booking) {
            @invariant oneAtATime "One booking { per person"
        }

        enum BookingStatus { CONFIRMED(1), CANCELLED(2) }

        input BookInput {
            seats Integer required
        }
        output Full {
            left Integer
        }
        entity Unrelated { name String }

        /** What a person does. */
        @ui("/bookings")
        service BookingService for (Booking) {

            /** Books it at once. */
            @calls(zdl: CourtsZdl, command: CourtService.getTerms)
            book(BookInput) Booking | Full
                withEvents BookingConfirmed

            other(id) Unrelated
            listBookings() Booking[]
        }
        service MailService for (Booking) {
            @listener(event: BookingConfirmed)
            sendMail(BookingConfirmed)
        }
        event BookingConfirmed { seats Integer }
    """.trimIndent()

    private val courts = "service CourtService for (Court) {\n    getTerms(id) Terms\n    openCourt(id) Terms\n}\noutput Terms {\n    price Integer\n}\n"

    private val model = """
        # Person

        ## Book

        ```mermaid
        eventmodeling

        tf 01 ui Person.NewBooking
        tf 02 cmd Booking.book
        tf 03 evt Booking.BookingConfirmed
        tf 04 rmo Booking.listBookings
        tf 05 ui Person.MyBookings
        ```

        ## Look

        ```mermaid
        eventmodeling

        tf 01 rmo Booking.listBookings
        tf 02 ui Person.MyBookings
        ```
    """.trimIndent()

    private val sources = listOf(
        DocsSource(SourceKind.USE_CASE, useCase, "# 01. Book\n\n- **Actor:** Person\n- **Goal:** Play\n- **Outcomes:**\n  - booked\n  - full\n- **Model:** [Book](../models/person.md#book)\n"),
        DocsSource(SourceKind.EVENT_MODEL, "models/person.md", model),
        DocsSource(SourceKind.ZDL, "models/bookings.zdl", bookings),
        DocsSource(SourceKind.ZDL, "models/courts.zdl", courts),
    )
    private val background = listOf(
        SpecTourFile("brief.md", "# Brief\n\nPlay today.\n"),
        SpecTourFile("adr/0001-at-once.md", (1..60).joinToString("\n") { "line $it" }),
        SpecTourFile("iterations/1/verification-contract.md", "# Contract\n\n## G1 One\n\n[Book](../../use-cases/01-book.md)\n\n## G2 Two\n\n[Other](a.zdl#BookingOffer), [other](a.zdl#Unrelated)\n\n## G3 Three\n\n[Booking](a.zdl#Booking).\n"),
    )
    private val form = "Person.NewBooking/Bookings.BookingService.book"

    private val story = """
        ---
        language: es
        author: "Ann"
        ---
        # Reservar

        ## 1. Qué quiere
        - view: use-case
        - highlight: 4
        - source: brief.md#3

        Quiere **jugar**.

        - hoy
        - mañana

        ! Sin origen

        > Una nota.
        > Y otra.

        ## 2. El formulario
        - at: $form
        - open: yes
        - source: models/bookings.zdl#17-19, #21-23

        Elige.

        ## 3. Se confirma
        - at: event:Bookings.BookingConfirmed
        - diagram: yes
        - source: models/bookings.zdl#41

        Ya está.
    """.trimIndent()

    private fun doubt(title: String, vararg keys: String) = "## $title\n${keys.joinToString("\n") { "- $it" }}\n\nNothing says it.\n\n"

    private fun input(vararg files: Pair<String, String>, sources: List<DocsSource> = this.sources) =
        SpecTourInput(useCase, sources, background, files.map { (name, text) -> SpecTourFile("tour/01-book.$name.md", text) })

    // spec:flows/spec-walkthrough#walk-r13
    @Test
    fun the_context_has_what_the_use_case_reaches_and_the_ids_of_its_steps() {
        val context = tours.context(input())
        assertEquals(
            listOf("Person.NewBooking", form, "command:Bookings.BookingService.book", "event:Bookings.BookingConfirmed", "view:Bookings.BookingService.listBookings", "Person.MyBookings"),
            context.ids.sortedBy { listOf("Person.NewBooking", form, "command", "event", "view", "Person.MyBookings").indexOfFirst { name -> it == name || it.startsWith("$name:") } },
        )
        for (id in context.ids) assertContains(context.text, "- $id\n")
        val parts = context.text.lines().filter { it.startsWith("### ") }.map { it.drop(4) }
        assertEquals(
            listOf(
                useCase, "models/person.md#3-13",
                "models/bookings.zdl#25-27", "models/bookings.zdl#29-32", "models/courts.zdl#1-1", "models/courts.zdl#2-2", "models/bookings.zdl#37-37", "models/bookings.zdl#38-39",
                "models/bookings.zdl#5-10", "models/bookings.zdl#11-13", "models/bookings.zdl#15-15", "models/bookings.zdl#17-19", "models/bookings.zdl#20-22", "models/bookings.zdl#41-41", "models/courts.zdl#5-7",
                "brief.md", "adr/0001-at-once.md#1-40", "iterations/1/verification-contract.md#3-5", "iterations/1/verification-contract.md#11-13",
            ),
            parts,
        )
        assertContains(context.text, "31\t    book(BookInput) Booking | Full\n")
        assertFalse("other(id)" in context.text)
        assertFalse("openCourt" in context.text)
        assertFalse("G2" in context.text)
    }

    @Test
    fun the_version_changes_only_with_what_the_use_case_reaches() {
        fun version(from: String, to: String) = tours.context(input(sources = sources.map { it.copy(content = it.content.replace(from, to)) })).version
        val now = tours.context(input()).version
        assertEquals(now, version("openCourt(id)", "openCourt(no)"))
        assertEquals(now, version("\n", "\r\n"))
        assertNotEquals(now, version("price Integer", "price Long"))
        fun outdated(front: String) = tours.read(input("architect" to "---\n$front\n---\n# A\n\n## B\n- source: brief.md\n\nc\n")).stories.single().isOutdated
        assertEquals(false, outdated("context: $now"))
        assertEquals(true, outdated("context: 000000000000"))
        assertEquals(null, outdated("author: Ann"))
    }

    @Test
    fun a_use_case_that_links_a_command_has_its_forms() {
        val linked = sources.map { if (it.path == useCase) it.copy(content = it.content.replace("person.md#book", "bookings.zdl#BookingService.book")) else it }
        val context = tours.context(input(sources = linked))
        assertTrue(form in context.ids && "Person.NewBooking" in context.ids && "command:Bookings.BookingService.book" in context.ids, context.ids.toString())
        assertFalse("models/person.md" in context.text)
        assertContains(context.text, "### models/bookings.zdl#29-32\n")
    }

    // spec:flows/spec-walkthrough#walk-r14
    @Test
    fun a_tour_is_read_from_its_files() {
        val tour = tours.read(input("stakeholder" to story))
        assertEquals(emptyList(), tour.problems)
        assertEquals("es", tour.language)
        assertEquals("01. Book", tour.title)
        val read = tour.stories.single()
        assertEquals(SpecTourMode.STAKEHOLDER, read.mode)
        assertEquals("Reservar" to "Ann", read.title to read.author)
        val (first, second, third) = read.slides
        assertEquals(SpecTourSlide("Qué quiere", SpecTourView.USE_CASE, highlight = SpecTourSource(useCase, 4, 4), text = "Quiere **jugar**.\n\n- hoy\n- mañana", note = "Una nota. Y otra.", signals = listOf("Sin origen"), sources = listOf(SpecTourSource("brief.md", 3, 3))), first)
        assertEquals(listOf(SpecTourSource("models/bookings.zdl", 17, 19), SpecTourSource("models/bookings.zdl", 21, 23)), second.sources)
        assertTrue(second.open && !second.diagram && third.diagram)
        assertEquals(3, read.slides.size)
        assertEquals(tour, tours.read(input("stakeholder" to story.replace("\n", "\r\n"))))
    }

    @Test
    fun a_slide_of_sources_has_their_lines_with_some_around() {
        val slide = tours.read(input("architect" to "## A\n- view: source\n- source: adr/0001-at-once.md#2-3\n\nb\n")).stories.single().slides.single()
        assertEquals(SpecTourSource("adr/0001-at-once.md", 2, 3, 1, (1..6).map { "line $it" }), slide.sources.single())
    }

    @Test
    fun what_is_wrong_is_a_problem_with_its_line_and_the_rest_is_there() {
        val wrong = "---\nwho: me\n---\n# T\n\n## A\n- at: Person.Nowhere\n- open: si\n- colour: red\n- source: gone.md, brief.md#9, brief.md#x\n\nText\n\n## B\n- view: film\n- diagram: yes\n\nMore\n\n## C\n- view: use-case\n- source: brief.md\n"
        val doubts = "# D\n\n## One\n- kind: strange\n- for: all\n\nx\n"
        val tour = tours.read(input("architect" to wrong, "doubts" to doubts))
        assertEquals(
            listOf(
                "2: Unknown key who: language, author, context",
                "7: Person.Nowhere is not on the navigation map",
                "8: open is yes or no",
                "9: Unknown key colour: at, open, view, highlight, diagram, source",
                "10: gone.md is not a file of the spec",
                "10: brief.md#9: brief.md has 3 lines",
                "10: brief.md#x: the lines are written as #12 or #12-15",
                "14: The slide names no source",
                "15: Unknown view film: map, use-case, source",
                "16: There is no class diagram: at is not a command, a view or an event of a ZDL",
                "20: The slide shows the use case and highlights no line",
            ),
            tour.problems.filter { it.path == "tour/01-book.architect.md" }.sortedBy { it.line }.map { "${it.line}: ${it.message}" },
        )
        assertEquals(
            listOf("3: The doubt names no source", "4: Unknown kind strange: no-origin, contradiction, unsaid", "5: Unknown for all: stakeholder, architect, both"),
            tour.problems.filter { it.path == "tour/01-book.doubts.md" }.sortedBy { it.line }.map { "${it.line}: ${it.message}" },
        )
        assertEquals(listOf("A", "B", "C", ""), tour.stories.single().slides.map { it.title })
    }

    // spec:flows/spec-walkthrough#walk-r15
    @Test
    fun a_doubt_is_on_the_slide_it_is_nearest_to_and_all_are_at_the_end() {
        val doubts = "# Doubts\n\n" +
            doubt("Of the form", "kind: unsaid", "for: both", "at: command:Bookings.BookingService.book", "source: brief.md", "looked: ADR 0001", "foundBy: Ann, Bob") +
            doubt("Of the lines", "kind: no-origin", "for: stakeholder", "source: models/bookings.zdl#18-19") +
            doubt("A third for the same", "kind: unsaid", "for: stakeholder", "at: $form", "source: models/bookings.zdl#17-19") +
            doubt("Of nothing here", "kind: contradiction", "for: stakeholder", "source: adr/0001-at-once.md#3") +
            doubt("Of the others", "kind: contradiction", "for: architect", "source: brief.md")
        val tour = tours.read(input("stakeholder" to story, "doubts" to doubts))
        assertEquals(emptyList(), tour.problems)
        val slides = tour.stories.single().slides
        assertEquals(listOf(listOf(), listOf(0, 1), listOf(), listOf(0, 1, 2, 3)), slides.map { it.doubts })
        assertEquals(SpecTourView.DOUBTS, slides.last().view)
        assertEquals(SpecTourDoubt("Of the form", SpecTourDoubtKind.UNSAID, SpecTourMode.entries, "command:Bookings.BookingService.book", "Nothing says it.", "ADR 0001", "Ann, Bob", listOf(SpecTourSource("brief.md"))), tour.doubts.first())
    }

    // spec:flows/spec-walkthrough#walk-r17
    @Test
    fun no_doubt_is_on_the_opening() {
        val opening = "# Book\n\n## 1. What it is for\n- source: brief.md#3, models/bookings.zdl#17-19\n\nPlay.\n\n> To play.\n\n"
        val doubts = "# Doubts\n\n" + doubt("Of the lines", "kind: unsaid", "for: both", "source: models/bookings.zdl#17-20") + doubt("Of the brief", "kind: unsaid", "for: both", "source: brief.md#3")
        fun placed(slides: String) = tours.read(input("architect" to slides, "doubts" to doubts)).stories.single().slides.map { it.doubts }
        val form = "## 2. The form\n- at: $form\n- source: models/bookings.zdl#17-23\n\nChoose.\n"
        assertEquals(listOf(listOf(), listOf(0), listOf(0, 1)), placed(opening + form))
        assertEquals(listOf(listOf(), listOf(0, 1)), placed(opening))
        // The first slide of a tour of before is one like the others.
        assertEquals(listOf(listOf(1), listOf(0), listOf(0, 1)), placed("# Book\n\n## What\n- view: use-case\n- highlight: 4\n- source: brief.md#3\n\nPlay.\n\n$form"))
    }

    @Test
    fun without_files_there_is_no_story_and_another_use_case_is_refused() {
        assertEquals(emptyList(), tours.read(input()).stories)
        assertEquals(emptyList(), tours.read(SpecTourInput(useCase, sources, files = listOf(SpecTourFile("tour/02-other.architect.md", story)))).stories)
        assertFailsWith<IllegalArgumentException> { tours.read(SpecTourInput("use-cases/09.md", sources)) }
    }

    @Test
    fun the_json_has_every_field_but_the_null_ones() {
        val json = tours.read(input("stakeholder" to story)).toJson()
        assertContains(json, "\"mode\":\"stakeholder\"")
        assertContains(json, "\"view\":\"use-case\"")
        assertContains(json, "\"open\":false")
        assertFalse(":null" in json)
    }
}
