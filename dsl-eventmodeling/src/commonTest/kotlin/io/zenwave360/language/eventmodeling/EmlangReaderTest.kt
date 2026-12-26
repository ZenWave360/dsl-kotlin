package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.model.EventModelBlock
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Command
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Trigger
import io.zenwave360.language.eventmodeling.model.EventModelField
import io.zenwave360.language.eventmodeling.model.EventModelTriggerKind
import io.zenwave360.language.eventmodeling.model.ZdlReference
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

    private fun EventModelBlock.shown() = "${this::class.simpleName} ${place.sourceRef.line}:${place.sourceRef.column}-${place.endColumn}"

    @Test
    fun readsTheFourKindsWithTheirPlaces() {
        val reading = read(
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
        assertEquals(emptyList(), reading.findings)
        val model = reading.model!!
        assertEquals("emlang", model.format)
        val slice = model.slices.single()
        assertEquals("Book 2:3-7", "${slice.name} ${slice.place.sourceRef.line}:${slice.place.sourceRef.column}-${slice.place.endColumn}")
        val (trigger, command, event, view) = slice.blocks
        assertEquals(listOf(EventModelTriggerKind.PERSON, "Citizen", "Free slots"), (trigger as Trigger).let { listOf(it.kind, it.actor, it.name) })
        assertEquals(listOf("Bookings", "MyBookings.book"), (command as Command).let { listOf(it.context, it.name) })
        assertEquals(
            mapOf(command.id to ZdlReference("Bookings", "MyBookings", "book"), event.id to ZdlReference("Bookings", null, "Booked"), view.id to ZdlReference("Bookings", "MyBookings", "list")),
            reading.references,
        )
        assertEquals(listOf("Trigger 3:10-28", "Command 4:10-34", "Event 8:10-25", "View 9:10-34"), slice.blocks.map { it.shown() })
        assertEquals(
            listOf("unitId String false 6:9-15", "dates LocalDate true 7:9-14"),
            command.fields!!.map { "${it.name} ${it.type} ${it.isList} ${it.place.sourceRef.line}:${it.place.sourceRef.column}-${it.place.endColumn}" },
        )
        val entry = model.timelines.single().entries.single()
        assertEquals("a.em.yaml:12:7", entry.place.sourceRef.toString())
        assertEquals(slice, entry.slice)
    }

    /** The flows of a slice of these blocks, each called as in [blocks]. */
    private fun flows(vararg blocks: String): List<String> {
        val slice = model("slices:\n  A:\n" + blocks.joinToString("\n") { "    - ${it.first()}: M/S.$it" }).slices.single()
        assertTrue(slice.flows.none { it.isStated })
        val names = slice.blocks.associate { it.id to it.name.removePrefix("S.") }
        return slice.flows.map { "${names[it.from]}>${names[it.to]}" }.sorted()
    }

    @Test
    fun theOrderBecomesFlows() {
        assertEquals(listOf("c>e", "e>v", "t>c"), flows("t", "c", "e", "v"))
        // the trigger before the next command, and the view that leads to it
        assertEquals(listOf("c1>e1", "c2>e2", "e1>v", "t1>c1", "t2>c2", "v>t2"), flows("t1", "c1", "e1", "v", "t2", "c2", "e2"))
        // an event between two commands has two readings
        assertEquals(listOf("c1>e1", "c1>e2", "c2>e3", "e1>c2", "e2>c2"), flows("c1", "e1", "e2", "c2", "e3"))
        assertEquals(listOf("c1>e", "e>c2", "e>v"), flows("c1", "e", "v", "c2"))
        // a trigger in between leaves one
        assertEquals(listOf("c1>e", "t>c2"), flows("c1", "e", "t", "c2"))
        // what is on the screen while the person decides
        assertEquals(listOf("t>c", "v>t"), flows("t", "v", "c"))
        assertEquals(listOf("c1>e", "e>v2", "t1>c1", "t2>c2", "v1>t1", "v1>t2", "v2>t2"), flows("t1", "v1", "c1", "e", "v2", "t2", "c2"))
        assertEquals(emptyList(), flows("t", "v"))
        // each view has the events up to the one before
        assertEquals(listOf("e1>v1", "e2>v2", "e3>v2"), flows("e1", "v1", "e2", "e3", "v2"))
    }

    @Test
    fun readsEverySpellingOfAKind() {
        val kinds = listOf("t", "trg", "trigger", "c", "cmd", "command", "e", "evt", "event", "v", "view", "x", "err", "exception")
        val model = model("slices:\n  A:\n" + kinds.joinToString("\n") { "    - $it: M/S.x" })
        assertEquals(listOf("Trigger" to 3, "Command" to 3, "Event" to 3, "View" to 2), model.slices.single().blocks.groupBy { it::class.simpleName }.map { (kind, all) -> kind to all.size })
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
        assertEquals(listOf(1, 0, 0), model.slices.map { it.blocks.size })
    }

    @Test
    fun readsSeveralDocumentsEachTimelineWithTheSlicesOfItsOwn() {
        val model = model("slices:\n  A:\n    - e: M/One\n---\nslices:\n  A:\n    - e: M/Two\n  B:\ntimelines:\n  T:\n    - A\n    - B\n")
        assertEquals(3, model.slices.size)
        assertEquals("Two", model.timelines.single().entries.first().slice!!.blocks.single().name)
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
        val element = model("slices:\n  A:\n    - e: \"M/Done\"\n    - e: 'M/Done' # why\n    - e: &done M/Done\n    - e: *done\n").slices.single().blocks
        assertEquals(listOf("Event 3:11-17", "Event 4:11-17", "Event 5:16-22", "Event 5:16-22"), element.map { it.shown() })
    }

    @Test
    fun columnsCountCharactersAndNotUtf16Units() {
        val elements = model("slices:\n  A:\n    - { t: \"\uD83D\uDE00\", props: { a: \uD83D\uDE00 } }\n    - { \"t\": \"\uD83D\uDE00/x\" }\n").slices.single().blocks
        assertEquals(listOf("Trigger 3:13-14", "Trigger 4:15-18"), elements.map { it.shown() })
    }

    @Test
    fun aNameOverSeveralLinesHasThePlaceOfTheFirst() {
        assertEquals(listOf("Trigger 3:10-17", "Event 5:10-11"), model("slices:\n  A:\n    - t: Citizen\n        home\n    - e: |\n        M/Done\n").slices.single().blocks.map { it.shown() })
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
        val command = model("slices:\n  A:\n    - c: M/S.x\n      props: { z: '', y: '[]', a: 3, b: true, c: , d: [x], e: { f: g }, h: 'String', i: null }\n").slices.single().blocks.single() as Command
        assertEquals(listOf("z" to null, "y" to null, "a" to null, "b" to null, "c" to null, "d" to null, "e" to null, "h" to "String", "i" to null), command.fields!!.map { it.name to it.type })
    }

    @Test
    fun propsThatAreNotAMappingAreNoInputData() {
        listOf("", "text", "[a, b]").forEach { props ->
            assertNull((model("slices:\n  A:\n    - c: M/S.x\n      props: $props\n").slices.single().blocks.single() as Command).fields)
        }
    }

    @Test
    fun aNameWithoutItsModuleIsAnError() {
        assertEquals(
            (3..9).map { line -> "ERROR em.name emlang a.em.yaml:$line:${if (line == 9) "7-8" else "10-" + (10 + listOf(3, 3, 5, 1, 4, 2)[line - 3])}" },
            findings("slices:\n  A:\n    - c: S.x\n    - c: M/.\n    - v: /S.xy\n    - e: X\n    - v: M/S.\n    - e: M/\n    - c:\n"),
        )
    }

    /** spec:flows/event-modeling#em-r5, em-r17 */
    @Test
    fun aFileWithoutModulesIsASketchAndTheServiceMayBeLeftOut() {
        val sketch = "slices:\n  A:\n    - t: Clerk/Orders\n    - c: place\n    - e: Placed\n    - v: list\n    - c:\ntimelines:\n  T: [A, B]\n"
        val reading = EventModeling().check("a.em.yaml", sketch, Fixture.zdls)
        assertEquals(listOf("ERROR em.slice-missing emlang a.em.yaml:9:10-11"), reading.findings.map { it.at })
        assertTrue(reading.model!!.slices.single().isSketch && reading.model.timelines.single().entries.first().slice!!.isSketch)
        val withOne = "$sketch---\nslices:\n  B:\n    - c: Shop/cancelOrder\n"
        assertEquals(listOf(4, 5, 6, 7), findings(withOne).map { it.removePrefix("ERROR em.name emlang a.em.yaml:").substringBefore(':').toInt() })
        assertTrue(read(withOne).model!!.slices.none { it.isSketch })

        assertEquals(emptyList(), check("slices:\n  A:\n    - c: Shop/cancelOrder\n    - e: Shop/OrderCancelled\n", Fixture.zdls))
        assertEquals(listOf("em.command-missing"), check("slices:\n  A:\n    - c: Shop/nothing\n", Fixture.zdls).map { it.ruleId })
    }

    /** spec:flows/event-modeling#em-r19 */
    @Test
    fun theFieldsOfAViewAndThoseOfAList() {
        val text = """
            slices:
              A:
                - v: M/list
                  props:
                    total: Integer
                    bookings: [{ startsAt: LocalDateTime, players: 'Player[]', more: [{ a: B }] }]
                    clubs:
                      - name: String
                    two: [{ a: B }, { c: D }]
                    none: [{}]
                - v: M/other
        """.trimIndent()
        val (view, other) = model(text).slices.single().blocks
        fun shown(field: EventModelField): String = "${field.name} ${field.type} ${field.isList} ${field.place.sourceRef.line}:${field.place.sourceRef.column}-${field.place.endColumn}" + (field.fields?.map(::shown) ?: "")
        assertEquals(
            listOf(
                "total Integer false 5:9-14", "bookings null true 6:9-17[startsAt LocalDateTime false 6:22-30, players Player true 6:47-54, more null true 6:68-72]",
                "clubs null true 7:9-14[name String false 8:13-17]", "two null null 9:9-12", "none null true 10:9-13[]",
            ),
            view.fields!!.map(::shown),
        )
        assertEquals(emptyList(), view.fields!!.last().fields)
        assertNull(other.fields)
    }

    @Test
    fun aDatumWithAQuestionMarkIsOptional() {
        listOf("c: M/ship", "v: M/get").forEach { element ->
            val fields = model("slices:\n  A:\n    - $element\n      props:\n        note?: String\n        'to?': Date[]\n        id: String\n        l?: [{ a?: B, c: D }]\n").blocks.single().fields!!
            assertEquals(listOf("note true 9-13", "to true 10-12", "id false 9-11", "l true 9-10"), fields.map { "${it.name} ${it.isOptional} ${it.place.sourceRef.column}-${it.place.endColumn}" })
            assertEquals(listOf("a" to true, "c" to false), fields.last().fields!!.map { it.name to it.isOptional })
        }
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
        assertEquals(listOf(1, 0, 0), model.slices.map { it.blocks.size })
        assertEquals(listOf("ERROR em.syntax emlang a.em.yaml:1:1-7"), findings("slices: [a]\n"))
    }

    @Test
    fun aFormatThatNoReaderKnowsIsOneErrorWithTheKnownOnes() {
        listOf("model:\n  a: b\n", "- a\n", "just text\n", "model:\n  a: \"b\n").forEach { text ->
            val reading = read(text)
            assertNull(reading.model)
            assertEquals(listOf("ERROR em.format-unknown unknown a.em.yaml:1:1-2"), reading.findings.map { it.at }, text)
            assertTrue(reading.findings.single().message.endsWith("The formats known are: mermaid, emlang."))
        }
        assertEquals("em.format-unknown", EventModeling().read("a.yaml", "slices:\n").findings.single().ruleId)
    }

    @Test
    fun onlyFilesWithTheNameAreEventModels() {
        listOf("a.em.yaml", "C:\\x\\A.EM.YML", "file:///x/b.em.yml").forEach { assertTrue(EventModeling().isEventModel(it), it) }
        listOf("a.yaml", "em.yaml", "a.em.yaml.bak", "a.zdl").forEach { assertTrue(!EventModeling().isEventModel(it), it) }
    }

    @Test
    fun aForeignKeyBesideThoseOfEmlangIsAnErrorThereAndTheRestIsRead() {
        val reading = read("slices:\n  A:\n    - e: M/Done\nother: 1\ntimelines:\n")
        assertEquals(listOf("ERROR em.format-unknown emlang a.em.yaml:4:1-6"), reading.findings.map { it.at })
        assertEquals(1, reading.model!!.blocks.size)
        assertEquals(listOf("ERROR em.format-unknown emlang a.em.yaml:3:1-10"), findings("slices:\n---\njust text\n"))
    }

    @Test
    fun aTextNestedTooDeepIsAnError() {
        listOf("slices: " + "[".repeat(2000), "slices: " + "[".repeat(20000) + "]".repeat(20000), "slices: " + "{a: ".repeat(2000)).forEach { text ->
            val reading = read(text)
            assertNull(reading.model)
            assertEquals("em.syntax", reading.findings.single().ruleId)
        }
    }
}
