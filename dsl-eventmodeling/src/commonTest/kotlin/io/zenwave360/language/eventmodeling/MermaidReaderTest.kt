package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.mermaid.MermaidDiagram
import io.zenwave360.language.eventmodeling.mermaid.MermaidText
import io.zenwave360.language.eventmodeling.model.EventModelBlock
import io.zenwave360.language.eventmodeling.model.EventModelField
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
        val withOne = listOf("ERROR em.name 3:11-16", "ERROR em.name 4:11-17", "ERROR em.name 5:11-15", "ERROR em.name 6:11-17")
        listOf("evt Shop.OrderPlaced", "cmd Shop.countOrder", "rmo Shop.listOrders").forEach { assertEquals(withOne, rules(sketch + "rf 07 $it")) }
    }

    @Test
    fun anEventNeedsAnArrowFromACommand() {
        val start = "eventmodeling\ntf 01 ui A.S\ntf 02 cmd M.c\ntf 03 evt M.E\ntf 04 rmo M.v\n"
        val warning = "WARNING em.event-without-command 6:11-14 No command has an arrow to this event, so nobody can check who emits it. " +
            "Write `->> <number of the command>`, or `rf` instead of `tf` if it had already happened."
        listOf("tf 05 evt N.F", "tf 05 evt N.F ->> 03", "tf 05 evt N.F ->> 01 ->> 04", "tf 05 evt N.F ->> 05").forEach { assertEquals(listOf(warning), findings(start + it), it) }
        listOf("tf 05 evt N.F ->> 02", "tf 05 evt N.F ->> 03 ->> 02", "rf 05 evt N.F", "rf 05 evt N.F ->> 03", "tf 05 evt External.Paid").forEach { assertEquals(emptyList(), findings(start + it), it) }
        assertEquals(listOf("ERROR em.name"), findings(start + "tf 05 evt Placed").map { it.substringBefore(" 6:") })

        fun rules(text: String) = findings("eventmodeling\n$text").map { it.split(" ").take(3).joinToString(" ") }
        assertEquals(listOf("WARNING em.event-without-command 3:11-14"), rules("tf 01 ui A.S\ntf 02 evt M.E"))
        assertEquals(listOf("WARNING em.event-without-command 3:11-14"), rules("tf 01 evt M.E\ntf 02 evt M.F"))
        assertEquals(emptyList(), rules("tf 01 evt M.E\ntf 02 rmo M.v"))
        // what is wrong before it is its only finding
        assertEquals(listOf("ERROR em.syntax 3:7-10"), rules("tf 01 ui A.S\ntf 02 cmd\ntf 03 evt M.E"))
        assertEquals(listOf("ERROR em.syntax 3:7-10"), rules("tf 01 ui A.S\ntf 02 cmd\ntf 03 evt M.E ->> 02"))
        assertEquals(listOf("ERROR em.syntax 3:15-21"), rules("tf 01 ui A.S\ntf 02 evt M.E ->> 09"))
    }

    /** `ui`, `rmo`, `cmd`: the person sees the view on the screen and asks for the command there. */
    @Test
    fun aViewAfterAScreenIsWhatItShows() {
        assertEquals(listOf("2>1", "1>3"), flows("eventmodeling\ntf 01 ui A.S\ntf 02 rmo M.v\ntf 03 cmd M.c"))
        assertEquals(listOf("2>1", "1>3"), flows("eventmodeling\ntf 01 ui A.S\ntf 02 rmo M.v\ntf 03 cmd M.S.c"))
        assertEquals(listOf("2>1 3:15-21", "1>3 4:15-21"), flows("eventmodeling\ntf 01 ui A.S\ntf 02 rmo M.v ->> 01\ntf 03 cmd M.c ->> 02"))
        assertEquals(listOf("2>1", "1>3 4:15-21"), flows("eventmodeling\ntf 01 ui A.S\ntf 02 rmo M.v\ntf 03 cmd M.c ->> 01 ->> 02"))
        // two views of the screen, of different modules
        assertEquals(listOf("2>1", "3>1", "1>4"), flows("eventmodeling\ntf 01 ui A.S\ntf 02 rmo M.v\ntf 03 rmo N.v\ntf 04 cmd M.c"))
        // a view that no screen shows asks for nothing
        assertEquals(listOf("1>2"), flows("eventmodeling\ntf 01 evt M.E\ntf 02 rmo M.v\ntf 03 cmd M.S.c"))
        assertEquals(emptyList(), flows("eventmodeling\ntf 01 pcr P\ntf 02 rmo M.v\ntf 03 cmd M.S.c"))

        fun rules(file: String, text: String) = EventModeling().check(file, text, Fixture.zdls).findings.map { "${it.ruleId} ${it.message}" }
        listOf("cancelOrder", "shipOrder", "placeOrder").forEach { command ->
            val emlang = rules("a.em.yaml", "slices:\n  A:\n    - t: Clerk/Orders\n    - v: Shop/OrderService.listOrders\n    - c: Shop/OrderService.$command\n")
            assertEquals(if (command == "cancelOrder") 0 else 1, emlang.size)
            listOf("Shop.$command", "Shop.OrderService.$command").forEach {
                assertEquals(emlang, rules("a.mmd", "eventmodeling\ntf 01 ui Clerk.Orders\ntf 02 rmo Shop.listOrders\ntf 03 cmd $it"), it)
            }
        }
    }

    @Test
    fun aSliceStartsAtEachScreenAutomationAndReset() {
        val text = "eventmodeling\ntf 01 evt M.E\ntf 02 rmo M.v\nrf 03 evt M.F\ntf 04 pcr P\ntf 05 cmd M.c\ntf 06 ui A.S\ntf 07 cmd M.d"
        assertEquals(listOf("01 M.E" to 2, "03 M.F" to 1, "04 P" to 2, "06 A.S" to 2), read(text).model!!.slices.map { it.name to it.blocks.size })
    }

    /** Mermaid does not draw a diagram whose front matter is no YAML. */
    @Test
    fun theFrontMatterIsYaml() {
        fun found(front: String) = read("$front\neventmodeling\ntf 01 ui A.S").also { assertEquals(1, it.model!!.slices.size) }.findings.map { it.at }
        listOf(
            "---\nconfig\n  layout: swimlane\n---" to "3:9", "%% orders\n---\ntitle: a: b\n---" to "3:9", "---\ntitle: 😀\nconfig: {a: b\n---" to "4:1",
            "  ---\n  config\n    a: b\n  ---" to "3:6",
        ).forEach { (front, at) ->
            listOf("\n", "\r\n").forEach { end -> assertEquals(listOf("ERROR em.syntax mermaid a.mmd:$at"), found(front.replace("\n", end)).map { it.substringBeforeLast('-') }, front) }
        }
        listOf("---\nconfig:\n  layout: swimlane\n---", "---\nconfig\n---", "---\n---", "---\n\n---", "  ---\n  config\n    a: b\n---", "  ---\n  a:\n    b: c\n  ---")
            .forEach { assertEquals(emptyList(), found(it), it) }
    }

    @Test
    fun aCommentAfterAValueIsNoPartOfIt() {
        val text = """
            eventmodeling
            tf 01 cmd Shop.placeOrder [[order]]
            data order {
              sku: Long // the sku, or: Any
              quantity: Integer %% not the "total
              tags: String[] /* a, b: C */, note: String # {free
              # lines: OrderLine[]
              address: { street: String // }
              }
              link: http://acme
              total: BigDecimal// all
            }
        """.trimIndent()
        val fields = read(text).model!!.slices.single().blocks.single().fields!!
        assertEquals(listOf("sku Long", "quantity Integer", "tags String", "note String", "address null", "link null", "total BigDecimal"), fields.map { "${it.name} ${it.type}" })
        assertTrue("em.input-type 4:3" in EventModeling().check("a.mmd", text, Fixture.zdls).findings.map { "${it.ruleId} ${it.sourceRef.line}:${it.sourceRef.column}" })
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
            tf 01 cmd Shop.a { sku: String, "lines": OrderLine[], note: "some, text", size: 3, unit: kilos }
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
                listOf("sku:String 2:20-23", "lines:OrderLine[] 2:34-39", "note:null 2:55-59", "size:null 2:75-79", "unit:null 2:84-88"),
                listOf("sku:String 7:3-6", "address:null 9:3-10", "total:BigDecimal 9:46-51"),
                null, emptyList(),
            ),
            fields,
        )
    }

    /** spec:flows/event-modeling#em-r19: Mermaid 13 draws them, in a line and in a block. */
    @Test
    fun theFieldsOfAListInside() {
        fun shown(field: EventModelField): String = "${field.name} ${field.type} ${field.isList} ${field.place.sourceRef.line}:${field.place.sourceRef.column}" + (field.fields?.map(::shown) ?: "")
        fun fields(text: String) = read(text).also { assertEquals(emptyList(), it.findings) }.model!!.blocks.last().fields!!.map(::shown)
        assertEquals(
            listOf("bookings null true 2:23[startsAt LocalDateTime false 2:36, note String false 2:61]", "total Integer false 2:78"),
            fields("eventmodeling\ntf 02 rmo Shop.list { bookings: [{ startsAt: LocalDateTime, note: String }], total: Integer }"),
        )
        val block = "eventmodeling\ntf 02 rmo Shop.list [[L]]\ndata L {\n  bookings: [ // the \"next\" ones }]\n  {\n    startsAt: LocalDateTime // one }\n    more: [{ a: B }]\n  } ]\n  total: Integer\n}"
        assertEquals(listOf("bookings null null 4:3", "total Integer false 9:3"), fields(block))
        assertEquals(listOf("bookings null true 4:3[startsAt LocalDateTime false 6:5, more null true 7:5]", "total Integer false 9:3"), fields(block.replace("// the \"next\" ones }]", "")))
        assertEquals(listOf("a null null 2:23", "b null null 2:48", "c null true 2:56[]"), fields("eventmodeling\ntf 02 rmo Shop.list { a: [{ b: C }, { d: E }], b: [C], c: [{}] }"))
    }

    @Test
    fun aDatumWithAQuestionMarkIsOptional() {
        listOf("cmd Shop.ship", "rmo Shop.getOrder").forEach { frame ->
            val fields = read("eventmodeling\ntf 01 $frame [[D]]\ndata D {\n  note?: String\n  \"to?\": Date[]\n  by ?: X\n  id: String\n  l?: [{ a?: B, c: D }]\n  what? ever: E\n}").model!!.blocks.single().fields!!
            assertEquals(listOf("note true 3-7", "to true 4-6", "by true 3-5", "id false 3-5", "l true 3-4"), fields.map { "${it.name} ${it.isOptional} ${it.place.sourceRef.column}-${it.place.endColumn}" })
            assertEquals(listOf("a" to true, "c" to false), fields.last().fields!!.map { it.name to it.isOptional })
            assertEquals(listOf("String", "Date", "X", "String", null), fields.map { it.type })
        }
    }

    @Test
    fun theDataOfAFrameInSeveralLinesAreOneErrorThatSaysWhatToDo() {
        val rest = "\ntf 03 evt Shop.OrderPlaced ->> 02\ntf 04 rmo Shop.listOrders"
        listOf("{\n  subject: String\n  data: String\n}", "{\n  subject: String\n  title: String\n  a: { b: C }\n  tf: D\n  }", "{ subject: String,\n    email: String }", "`json` {\n  a: B\n}", "{").forEach { data ->
            listOf("cmd Shop.placeOrder" to "PlaceOrder", "rmo Shop.OrderService.seeOrder" to "SeeOrder").forEach { (frame, name) ->
                val text = "eventmodeling\ntf 01 ui Clerk.Orders\ntf 02 $frame $data$rest"
                val column = 8 + frame.length + data.indexOf('{')
                val message = "The data of a frame go in one line, or in a block apart: [[$name]] here and data $name { � } below."
                assertEquals(listOf("ERROR em.syntax 3:$column-${column + 1} $message"), findings(text).filter { "em.event-without" !in it }, text)
                assertEquals(4, read(text).model!!.blocks.size)
            }
        }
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
                "WARNING em.event-without-command 11:11-14 No command has an arrow to this event, so nobody can check who emits it. " +
                    "Write `->> <number of the command>`, or `rf` instead of `tf` if it had already happened.",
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
        listOf("[", "a: ", "- ", "? ", "a:\n", "'", "a: {", "# ", "  ").forEach { EventModeling().check("a.mmd", "---\n${it.repeat(n)}\n---\neventmodeling\n", Fixture.zdls) }
        val frames = (1..1_200).joinToString("\n") { "tf ${it % 1000} ${listOf("evt Shop.OrderPlaced", "rmo Shop.listOrders", "ui A.S", "cmd Shop.placeOrder [[a]]")[it % 4]}" }
        EventModeling().check("a.mmd", "eventmodeling\n$frames\ndata a {\n${"b: C, ".repeat(1_000)}\n}", Fixture.zdls)
    }
}
