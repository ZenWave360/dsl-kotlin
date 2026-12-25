package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.model.EventModelElement
import io.zenwave360.language.eventmodeling.model.EventModelElement.Command
import io.zenwave360.language.eventmodeling.model.EventModelElement.Event
import io.zenwave360.language.eventmodeling.model.EventModelElement.Trigger
import io.zenwave360.language.eventmodeling.model.EventModelElement.View
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** spec:flows/event-modeling#em-r4, spec:flows/event-modeling#em-r5 */
class EmlangReaderTest {

    private fun read(text: String) = EventModeling().read("a.em.yaml", text)

    private fun model(text: String) = read(text).let {
        assertEquals(emptyList(), it.findings.map { finding -> finding.message })
        assertNotNull(it.model)
    }

    private fun findings(text: String) = read(text).findings.map { it.at }

    private fun EventModelElement.shown() = "${this::class.simpleName} ${place.sourceRef.line}:${place.sourceRef.column}-${place.endColumn}"

    @Test
    fun readsTheFourKindsWithTheirPlaces() {
        val model = model(
            """
            slices:
              Book:
                - t: Citizen/Free slots
                - c: Bookings/MyBookings.book
                  props:
                    unitId: String
                    dates: LocalDate[]
                - e: Bookings/Booked
                - v: Bookings/MyBookings.list
            timelines:
              Citizen:
                - Book
            """.trimIndent(),
        )
        assertEquals("emlang", model.format)
        val slice = model.slices.single()
        assertEquals("Book 2:3-7", "${slice.name} ${slice.place.sourceRef.line}:${slice.place.sourceRef.column}-${slice.place.endColumn}")
        val (trigger, command, event, view) = slice.elements
        assertEquals(listOf("Citizen", "Free slots"), (trigger as Trigger).let { listOf(it.actor, it.screen) })
        assertEquals(listOf("Bookings", "MyBookings", "book"), (command as Command).let { listOf(it.module, it.service, it.name) })
        assertEquals(listOf("Bookings", "Booked"), (event as Event).let { listOf(it.module, it.name) })
        assertEquals(listOf("Bookings", "MyBookings", "list"), (view as View).let { listOf(it.module, it.service, it.name) })
        assertEquals(listOf("Trigger 3:10-28", "Command 4:10-34", "Event 8:10-25", "View 9:10-34"), slice.elements.map { it.shown() })
        assertEquals(
            listOf("unitId String 6:9-15", "dates LocalDate[] 7:9-14"),
            command.input!!.map { "${it.name} ${it.type} ${it.place.sourceRef.line}:${it.place.sourceRef.column}-${it.place.endColumn}" },
        )
        val entry = model.timelines.single().entries.single()
        assertEquals("a.em.yaml:12:7", entry.place.sourceRef.toString())
        assertEquals(slice, entry.slice)
    }

    @Test
    fun readsEverySpellingOfAKind() {
        val kinds = listOf("t", "trg", "trigger", "c", "cmd", "command", "e", "evt", "event", "v", "view", "x", "err", "exception")
        val model = model("slices:\n  A:\n" + kinds.joinToString("\n") { "    - $it: M/S.x" })
        assertEquals(listOf("Trigger" to 3, "Command" to 3, "Event" to 3, "View" to 2), model.slices.single().elements.groupBy { it::class.simpleName }.map { (kind, all) -> kind to all.size })
    }

    @Test
    fun readsStepsAndIgnoresTestsExceptionsAndPropsOfOtherElements() {
        val model = model(
            """
            slices:
              A:
                steps:
                  - e: M/Done
                    props: { any: [1, 2] }
                  - x: Not allowed
                tests:
                  works:
                    given: [{ e: nothing/like.this }]
              Empty:
              Without steps:
                steps:
            """.trimIndent(),
        )
        assertEquals(listOf(1, 0, 0), model.slices.map { it.elements.size })
    }

    @Test
    fun readsSeveralDocumentsEachTimelineWithTheSlicesOfItsOwn() {
        val model = model("slices:\n  A:\n    - e: M/One\n---\nslices:\n  A:\n    - e: M/Two\n  B:\ntimelines:\n  T:\n    - A\n    - B\n")
        assertEquals(3, model.slices.size)
        assertEquals("M/Two", (model.timelines.single().entries.first().slice!!.elements.single() as Event).let { "${it.module}/${it.name}" })
        // the A of the first document is in no timeline
        assertEquals(listOf("T", null), model.allTimelines.map { it.name })
        assertEquals(1, model.allTimelines.last().entries.size)
    }

    @Test
    fun aModelWithoutTimelinesHasOneWithEverySlice() {
        val timeline = model("slices:\n  A:\n  B:\n").allTimelines.single()
        assertEquals(listOf("A", "B"), timeline.entries.map { it.name })
        assertEquals(emptyList(), model("").allTimelines)
    }

    @Test
    fun aQuotedNameHasThePlaceOfItsText() {
        val element = model("slices:\n  A:\n    - e: \"M/Done\"\n    - e: 'M/Done' # why\n    - e: &done M/Done\n    - e: *done\n").slices.single().elements
        assertEquals(listOf("Event 3:11-17", "Event 4:11-17", "Event 5:16-22", "Event 5:16-22"), element.map { it.shown() })
    }

    @Test
    fun columnsCountCharactersAndNotUtf16Units() {
        val elements = model("slices:\n  A:\n    - { t: \"\uD83D\uDE00\", props: { a: \uD83D\uDE00 } }\n    - { \"t\": \"\uD83D\uDE00/x\" }\n").slices.single().elements
        assertEquals(listOf("Trigger 3:13-14", "Trigger 4:15-18"), elements.map { it.shown() })
    }

    @Test
    fun aNameOverSeveralLinesHasThePlaceOfTheFirst() {
        assertEquals(listOf("Trigger 3:10-17", "Event 5:10-11"), model("slices:\n  A:\n    - t: Citizen\n        home\n    - e: |\n        M/Done\n").slices.single().elements.map { it.shown() })
    }

    @Test
    fun windowsLineEndingsAndABomDoNotMoveThePlaces() {
        val text = "slices:\n  A:\n    - e: M/Done\n    - c: Nothing\n"
        assertEquals(findings(text), findings(text.replace("\n", "\r\n")))
        assertEquals(findings(text), findings("\uFEFF$text"))
        assertEquals(listOf("ERROR em.name emlang a.em.yaml:4:10-17"), findings(text))
    }

    @Test
    fun aValueOfPropsThatIsNotTextHasNoType() {
        val command = model("slices:\n  A:\n    - c: M/S.x\n      props: { a: 3, b: true, c: , d: [x], e: { f: g }, h: 'String', i: null }\n").slices.single().elements.single() as Command
        assertEquals(listOf("a" to null, "b" to null, "c" to null, "d" to null, "e" to null, "h" to "String", "i" to null), command.input!!.map { it.name to it.type })
    }

    @Test
    fun propsThatAreNotAMappingAreNoInputData() {
        listOf("", "text", "[a, b]").forEach { props ->
            assertNull((model("slices:\n  A:\n    - c: M/S.x\n      props: $props\n").slices.single().elements.single() as Command).input)
        }
    }

    @Test
    fun aNameWithoutItsModuleOrServiceIsAnError() {
        assertEquals(
            (3..9).map { line -> "ERROR em.name emlang a.em.yaml:$line:${if (line == 9) "7-8" else "10-" + (10 + listOf(3, 3, 5, 1, 3, 2)[line - 3])}" },
            findings("slices:\n  A:\n    - c: S.x\n    - c: M/x\n    - v: /S.xy\n    - e: X\n    - v: M/x\n    - e: M/\n    - c:\n"),
        )
    }

    @Test
    fun importsAreAnErrorAndTheRestIsRead() {
        val reading = read("imports:\n  - other.em.yaml\nslices:\n  A:\n    - e: M/Done\n")
        assertEquals(listOf("ERROR em.imports-unsupported emlang a.em.yaml:1:1-8"), reading.findings.map { it.at })
        assertEquals(1, reading.model!!.slices.size)
        assertEquals(emptyList(), findings("imports:\nslices:\n"))
    }

    @Test
    fun aTextThatIsNotYamlIsAnErrorWhereItBreaks() {
        val reading = read("slices:\n  A:\n    - e: \"M/Done\n")
        assertNull(reading.model)
        val finding = reading.findings.single()
        assertEquals("em.syntax emlang", "${finding.ruleId} ${finding.format}")
        assertTrue(finding.sourceRef.line in 3..4, finding.at)
        assertEquals(finding.sourceRef.column + 1, finding.endColumn)
        assertEquals(listOf("ERROR em.syntax emlang a.em.yaml:3:3-4"), findings("slices:\n  A: []\n  ]\n"))
    }

    @Test
    fun whatIsNotTheShapeOfEmlangIsAnErrorAndTheRestIsRead() {
        val text = """
            slices:
              A:
                - e: M/Done
                  c: M/S.x
                - z: M/Done
                - just text
                - e: [M/Done]
                - e: M/Done
              B: text
              C:
                tests:
            timelines:
              T: A
              U:
                - [A]
                - A
        """.trimIndent()
        assertEquals(
            listOf("4:7-8", "5:7-8", "6:7-16", "7:7-8", "9:3-4", "10:3-4", "13:3-4", "15:7-10").map { "ERROR em.syntax emlang a.em.yaml:$it" },
            findings(text),
        )
        val model = read(text).model!!
        assertEquals(listOf(1, 0, 0), model.slices.map { it.elements.size })
        assertEquals(listOf("ERROR em.syntax emlang a.em.yaml:1:1-7"), findings("slices: [a]\n"))
    }

    @Test
    fun aFormatThatNoReaderKnowsIsOneErrorWithTheKnownOnes() {
        listOf("model:\n  a: b\n", "slices:\nother: 1\n", "- a\n", "just text\n", "model:\n  a: \"b\n").forEach { text ->
            val reading = read(text)
            assertNull(reading.model)
            assertEquals(listOf("ERROR em.format-unknown unknown a.em.yaml:1:1-2"), reading.findings.map { it.at }, text)
            assertTrue(reading.findings.single().message.endsWith("The formats known are: emlang."))
        }
        assertEquals("em.format-unknown", EventModeling().read("a.yaml", "slices:\n").findings.single().ruleId)
    }

    @Test
    fun onlyFilesWithTheNameAreEventModels() {
        listOf("a.em.yaml", "C:\\x\\A.EM.YML", "file:///x/b.em.yml").forEach { assertTrue(EventModeling().isEventModel(it), it) }
        listOf("a.yaml", "em.yaml", "a.em.yaml.bak", "a.zdl").forEach { assertTrue(!EventModeling().isEventModel(it), it) }
    }
}
