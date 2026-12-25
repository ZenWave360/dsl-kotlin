package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.mermaid.MermaidDiagram
import io.zenwave360.language.eventmodeling.mermaid.MermaidText
import io.zenwave360.language.eventmodeling.model.EventModelBlock
import io.zenwave360.language.eventmodeling.model.EventModelReading
import io.zenwave360.language.eventmodeling.model.EventModelTriggerKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** spec:flows/event-modeling#em-r17 */
class MermaidReaderTest {

    private fun read(text: String): EventModelReading = EventModeling().read("a.mmd", text)

    private fun findings(text: String): List<String> = read(text).findings.map { "${it.at.replace(" mermaid a.mmd:", " ")} ${it.message}" }

    /** `from>to` of the flows, by the numbers of the frames in the text, which are their order; a stated one has its place. */
    private fun flows(text: String): List<String> = read(text).model!!.slices.flatMap { it.flows }
        .map { flow -> "${flow.from.toInt() + 1}>${flow.to.toInt() + 1}" + flow.statedAt?.let { " ${it.sourceRef.line}:${it.sourceRef.column}-${it.endColumn}" }.orEmpty() }

    /** The numbers are of the reader; `i` is an inferred arrow and `s` a stated one. */
    private fun drawn(text: String): String {
        val diagram = MermaidDiagram(MermaidText(text))
        val frames = diagram.frames.joinToString(";") { "${it.number} ${it.isReset} ${it.kind.words[0]} ${it.name.text}" }
        return "$frames\t${diagram.arrows().joinToString(";") { "${it.from}>${it.to}${if (it.stated == null) "i" else "s"}" }}"
    }

    /** What Mermaid leaves out of the drawing without a word, and is an error here. */
    private val leftOut = mapOf(
        "parser-data-ref" to listOf("There is no data 'Missing'."),
        "parser-forward-source" to listOf("Frame 01 comes from frame 02, which is after it.", "Frame 03 comes from frame 04, which is after it."),
        "parser-sources" to listOf("Frame 02 comes from frame 05, which is after it.", "Frame 04 comes from frame 09, which does not exist."),
        "diagnostics_warnings" to listOf("Frame 01 comes from frame 09, which does not exist.", "Frame 03 comes from frame 04, which is after it.", "There is no data 'Missing'."),
    )

    /** The valid diagrams that Mermaid tests itself with, and what its own parser reads in each (its licence is beside them). */
    @Test
    fun theDiagramsOfMermaidAreReadAsItDoes() {
        val expected = readTestFile("mermaid/corpus/expected.txt").trim('\n').lines()
        assertEquals(72, expected.size)
        expected.forEach { line ->
            val name = line.substringBefore('\t')
            val text = readTestFile("mermaid/corpus/$name")
            assertTrue(EventModeling().isEventModel(name, text), name)
            assertEquals(leftOut.entries.firstOrNull { name.endsWith("${it.key}.mmd") }?.value.orEmpty(), MermaidDiagram(MermaidText(text)).errors.map { it.first }, name)
            assertEquals(line.substringAfter('\t'), drawn(text), name)
        }
    }

    @Test
    fun theKindsAndTheirNames() {
        val model = read(
            """
            eventmodeling
            tf 01 ui Clerk.Orders
            tf 02 command Shop.OrderService.placeOrder
            tf 03 event Shop.OrderPlaced
            tf 04 readmodel Shop.listOrders
            tf 05 processor Shop.Payer
            tf 06 evt External.Paid
            tf 07 ui Screen
            """.trimIndent(),
        )
        assertEquals(emptyList(), model.findings)
        val blocks = model.model!!.slices.flatMap { it.blocks }
        val kinds = blocks.map { block ->
            when (block) {
                is EventModelBlock.Trigger -> "${block.kind} ${block.actor} ${block.name}"
                is EventModelBlock.Command -> "command ${block.context} ${block.name}"
                is EventModelBlock.View -> "view ${block.context} ${block.name}"
                is EventModelBlock.Event -> "event ${block.context} ${block.name} ${block.external}"
            }
        }
        val person = EventModelTriggerKind.PERSON
        assertEquals(
            listOf(
                "$person Clerk Orders", "command Shop OrderService.placeOrder", "event Shop OrderPlaced false", "view Shop listOrders",
                "${EventModelTriggerKind.AUTOMATION} null Shop.Payer", "event External Paid true", "$person null Screen",
            ),
            kinds,
        )
        assertEquals(listOf("Shop OrderService placeOrder", "Shop null OrderPlaced", "Shop null listOrders"), model.references.values.map { "${it.module} ${it.service} ${it.name}" })
        assertEquals(listOf("01 Clerk.Orders", "05 Shop.Payer", "07 Screen"), model.model.slices.map { it.name })
    }

    @Test
    fun aNameHasItsModule() = assertEquals(
        listOf(
            "ERROR em.name 2:11-16 A command is written Module.command or Module.Service.command, not 'place'.",
            "ERROR em.name 3:11-17 An event is written Module.Event, not 'Placed'.",
            "ERROR em.name 4:11-18 A view is written Module.query or Module.Service.query, not 'A.B.C.D'.",
        ),
        findings("eventmodeling\ntf 01 cmd place\ntf 02 evt Placed\ntf 03 rmo A.B.C.D\n"),
    )

    @Test
    fun aDiagramWithoutModulesIsASketch() {
        fun rules(text: String) = EventModeling().check("a.mmd", text, Fixture.zdls).findings.map { it.at.replace(" mermaid a.mmd:", " ") }
        val sketch = "eventmodeling\ntf 01 ui Clerk.Orders\ntf 02 cmd Place { sku: Nothing }\ntf 03 evt Placed\ntf 04 evt Paid ->> 03\ntf 05 rmo Orders\ntf 06 pcr Shop.Payer\n"
        assertEquals(emptyList(), rules(sketch))
        assertEquals(6, read(sketch).model!!.slices.sumOf { it.blocks.size })
        // what comes from outside says no module
        assertEquals(emptyList(), rules(sketch + "rf 07 evt External.Paid"))
        assertEquals(listOf("ERROR em.syntax 8:4-6"), rules(sketch + "tf 07"))
        val withOne = listOf("ERROR em.name 3:11-16", "ERROR em.name 4:11-17", "ERROR em.name 5:11-15", "WARNING em.event-from-event 5:11-15", "ERROR em.name 6:11-17")
        listOf("evt Shop.OrderPlaced", "cmd Shop.countOrder", "rmo Shop.listOrders").forEach { assertEquals(withOne, rules(sketch + "rf 07 $it")) }
    }

    @Test
    fun anEventThatComesFromAnotherEventIsNotChecked() {
        val start = "eventmodeling\ntf 01 ui A.S\ntf 02 cmd M.c\ntf 03 evt M.E\n"
        val warning = "WARNING em.event-from-event 5:11-14 This event comes from another event, so nobody can check who emits it. If a command does, write `->> <number of the command>`."
        listOf("tf 04 evt N.F", "tf 04 evt N.F ->> 03", "rf 04 evt N.F ->> 01 ->> 03").forEach { assertEquals(listOf(warning), findings(start + it)) }
        // from the command, also besides an event; and what does not come from an event
        listOf("tf 04 evt N.F ->> 02", "tf 04 evt N.F ->> 03 ->> 02", "tf 04 evt M.F", "rf 04 evt N.F", "tf 04 evt N.F ->> 01", "tf 04 evt N.F ->> 04", "tf 04 rmo N.v\ntf 05 evt M.F", "tf 04 pcr P\ntf 05 evt M.F")
            .forEach { assertEquals(emptyList(), findings(start + it), it) }
        // no command of ours emits it
        assertEquals(emptyList(), findings(start + "tf 04 evt External.Paid"))
    }

    @Test
    fun theFlowsAreTheArrowsBetweenWhatEventModelingJoins() {
        val inferred = "eventmodeling\ntf 01 ui A.S\ntf 02 cmd M.c\ntf 03 evt M.E\ntf 04 evt M.F\ntf 05 rmo M.v\n"
        // the second event is in the lane of the first, so it comes from the command too
        assertEquals(listOf("1>2", "2>3", "2>4", "4>5"), flows(inferred))
        assertEquals(listOf("1>2", "2>3", "4>5"), flows(inferred.replace("tf 04", "rf 04")))
        // an arrow between two events of different modules is drawn, and it is no flow
        assertEquals(listOf("1>2", "2>3", "4>5"), flows(inferred.replace("M.F", "N.F")))
        assertEquals(listOf("1>2", "2>3", "2>4 5:15-21", "3>5 6:15-21", "4>5 6:22-28"), flows(inferred.replace("M.F", "N.F ->> 02").replace("M.v", "M.v ->> 03 ->> 04")))
    }

    @Test
    fun theDataOfAFrameAreFields() {
        val text = """
            eventmodeling
            tf 01 cmd Shop.a { sku: String, "lines": OrderLine[], note: "some, text", size: 3 }
            tf 02 cmd Shop.b [[order]]
            tf 03 cmd Shop.c
            tf 04 cmd Shop.d `json`{ }
            data order {
              sku: String
              // skipped: String
              address: { street: String, city: String }, total: BigDecimal
              12: String
            }
        """.trimIndent()
        val fields = read(text).also { assertEquals(emptyList(), it.findings) }.model!!.slices.flatMap { it.blocks }
            .map { block -> block.fields?.map { "${it.name}:${it.type}${if (it.isList == true) "[]" else ""} ${it.place.sourceRef.line}:${it.place.sourceRef.column}-${it.place.endColumn}" } }
        assertEquals(
            listOf(
                listOf("sku:String 2:20-23", "lines:OrderLine[] 2:34-39", "note:null 2:55-59", "size:null 2:75-79"),
                listOf("sku:String 7:3-6", "address:null 9:3-10", "total:BigDecimal 9:46-51"),
                null, emptyList(),
            ),
            fields,
        )
    }

    @Test
    fun whatMermaidRejectsIsAnErrorAndTheRestIsRead() {
        val text = """
            eventmodeling
            tf 01 ui A.S
            tf 02 cmd
            tf 03 evt M.E ->> 09 ->> 04
            tf 04 rmo M.v [[nothing]]
            tf 05 screen A.T
            tf 05 cmd M.c ->> 02
            tf 01 evt M.F
            hello
            note 01 { a }
            tf 06 evt M.G ->> 01
        """.trimIndent()
        assertEquals(
            listOf(
                "ERROR em.syntax 3:7-10 There has to be a name after 'cmd'.",
                "ERROR em.syntax 6:7-13 There has to be ui, pcr, cmd, rmo or evt, not 'screen'.",
                "ERROR em.syntax 8:4-6 There is another frame 01.",
                "ERROR em.syntax 9:1-6 There has to be tf, rf, data, note, entity or gwt, not 'hello'.",
                "ERROR em.syntax 10:9-14 There has to be '{', and '}' in a line of its own, not '{ a }'.",
                "ERROR em.syntax 4:15-21 Frame 03 comes from frame 09, which does not exist.",
                "ERROR em.syntax 4:22-28 Frame 03 comes from frame 04, which is after it.",
                "ERROR em.syntax 5:17-24 There is no data 'nothing'.",
            ),
            findings(text),
        )
        assertEquals(listOf("2>3", "4>5"), flows(text))
        assertEquals(listOf("ERROR em.syntax 2:4-6 There has to be ui, pcr, cmd, rmo or evt after '01'."), findings("eventmodeling\ntf 01"))
        assertEquals(listOf("ERROR em.syntax 2:10-14 There has to be a name, not 'text', a word of the diagram."), findings("eventmodeling\ntf 01 ui text"))
        assertEquals(listOf("ERROR em.syntax 1:1-14 The diagram starts with 'eventmodeling', and a blank after it."), findings("eventmodeling{}\ntf 01 ui A"))
    }

    @Test
    fun commentsTitlesAndTheRestAreIgnored() {
        val text = """
            %% before the front matter
            ---
            title: Orders
            ---
            %%{init: {"theme": "dark"}}%%
            %% and before the diagram
            eventmodeling title Orders
            entity Shop.Order
            tf 01 ui Clerk.Orders %% the first
            /* tf 02 cmd Shop.nothing */ accTitle: Orders
            tf 02 cmd Shop.placeOrder accDescr {
              tf 09 ui No.One
            }
            note 01 {
              tf 03 cmd Shop.nothing
            }
            gwt 02
              given evt Opened
              when cmd Place
              then evt Placed
        """.trimIndent()
        val reading = read(text)
        assertEquals(emptyList(), reading.findings.map { it.message })
        assertEquals(listOf("Orders 9", "placeOrder 11"), reading.model!!.slices.flatMap { it.blocks }.map { "${it.name} ${it.place.sourceRef.line}" })
        assertEquals("mermaid", reading.model.format)
    }

    @Test
    fun thePlacesCountCharactersAndNotTheirHalves() {
        val lines = listOf("eventmodeling", "/* 😀😀 */ tf 01 cmd place", "tf 02 evt Placed", "rf 03 rmo M.v")
        val expected = listOf("ERROR em.name 2:20-25", "ERROR em.name 3:11-17")
        listOf("\n", "\r\n").forEach { end -> assertEquals(expected, findings(lines.joinToString(end)).map { it.split(" ").take(3).joinToString(" ") }) }
        assertEquals(expected, findings("\uFEFF" + lines.joinToString("\n")).map { it.split(" ").take(3).joinToString(" ") })
    }

    @Test
    fun anotherDiagramGivesNothing() {
        listOf("flowchart LR\n a --> b", "", "%% eventmodeling\nflowchart LR", "---\ntitle: eventmodeling\n---\npie\n", "eventmodel").forEach { text ->
            listOf("a.mmd", "x/B.MERMAID").forEach { name ->
                val reading = EventModeling().check(name, text, Fixture.zdls)
                assertNull(reading.model)
                assertEquals(emptyList(), reading.findings)
                assertTrue(EventModeling().isEventModel(name) && !EventModeling().isEventModel(name, text))
            }
        }
        // by its name it has to be one, and it is told
        assertTrue(EventModeling().isEventModel("a.em.yaml", "a: 1") && !EventModeling().isEventModel("a.yaml", "eventmodeling"))
    }

    @Test
    fun halfWrittenIsReadWithoutFailing() {
        val name = "arcadia-monolith/eventmodeling/mermaid/warehouse.mmd"
        val texts = listOf(readTestFile(name)) + listOf("data-ref", "comments", "inline-data", "notes-gwt-entity", "title-acc", "front-matter-title")
            .map { readTestFile("mermaid/corpus/e2e_diagrams_eventmodeling_nightly-check_parser-$it.mmd") }
        texts.forEach { text -> text.indices.forEach { EventModeling().check("a.mmd", text.take(it), Fixture.zdls) } }
        texts.forEach { text -> text.indices.forEach { EventModeling().check("a.mmd", "eventmodeling " + text.drop(it), Fixture.zdls) } }
    }

    /** Each of these was, or could be, a search repeated from every place of the text. */
    @Test
    fun hostileTextsAreReadInLinearTime() {
        val n = 10_000
        val bodies = listOf(
            "{", "{\n", "/*", "%%{", "%%{a", "\"", " accDescr {", " accDescr", "---\n", "--- ", "'{\"", "}", "tf 01 cmd A.b { a: B ", "tf 01 cmd A.b {\n", "tf ", "data a {\n",
            "->> 01 ", "a.", "😀", "\r", " title ", "`", "[[", "x",
        )
        bodies.forEach { body ->
            listOf("eventmodeling\n", "", "eventmodeling\ntf 01 cmd A.b { a").forEach { EventModeling().check("a.mmd", it + body.repeat(n), Fixture.zdls) }
        }
        val frames = (1..1_200).joinToString("\n") { "tf ${it % 1000} ${listOf("evt Shop.OrderPlaced", "rmo Shop.listOrders", "ui A.S", "cmd Shop.placeOrder [[a]]")[it % 4]}" }
        EventModeling().check("a.mmd", "eventmodeling\n$frames\ndata a {\n${"b: C, ".repeat(1_000)}\n}", Fixture.zdls)
    }
}
