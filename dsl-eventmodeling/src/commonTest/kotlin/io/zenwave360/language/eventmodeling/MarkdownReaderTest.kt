package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.markdown.MarkdownFences
import io.zenwave360.language.eventmodeling.model.EventModelReading
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** spec:flows/event-modeling#em-r18 */
class MarkdownReaderTest {

    @Test
    fun theFieldsAndTheErrorsInsideThemHaveThePlacesOfTheFile() {
        val text = "# T\n\n- x\n\n  ```mermaid\n  eventmodeling\n  tf 01 rmo Shop.list { all: [{ sku: String }] }\n  tf 02 cmd Shop.placeOrder {\n    sku: String\n  }\n  tf 03 evt Shop.OrderPlaced\n  ```\n"
        val reading = EventModeling().read("a.md", text)
        assertEquals(listOf("ERROR em.syntax mermaid a.md:8:29-30"), reading.findings.map { it.at })
        val (list, place, placed) = reading.model!!.blocks
        assertEquals(listOf(7, 25, 7, 33), list.fields!!.single().let { listOf(it) + it.fields!! }.flatMap { listOf(it.place.sourceRef.line, it.place.sourceRef.column) })
        assertEquals(listOf(null, 11), listOf(place.fields, placed.place.sourceRef.line))
    }

    private fun read(text: String): EventModelReading = EventModeling().read("a.md", text)

    /** The name of each event model's command and where it is. */
    private fun commands(text: String): List<String> = read(text).model?.slices.orEmpty().flatMap { it.blocks }
        .map { "${it.name} ${it.place.sourceRef.line}:${it.place.sourceRef.column}-${it.place.endColumn}" }

    @Test
    fun eachFormOfFenceIsReadAtItsPlace() {
        val command = "eventmodeling\ntf 01 cmd Shop.a"
        fun lines(vararg lines: String) = lines.joinToString("\n")
        assertEquals(listOf("a 3:11-17"), commands(lines("```mermaid", command, "```")))
        assertEquals(listOf("a 3:11-17"), commands(lines("~~~~ mermaid title=\"x\"", command, "~~~", "~~~~")))
        assertEquals(listOf("a 3:13-19"), commands(lines("  ```mermaid", command.prependIndent("  "), " ```")))
        assertEquals(listOf("a 5:13-19"), commands(lines("- item", "", "  ```mermaid", command.prependIndent("  "), "  ```")))
        assertEquals(listOf("a 3:15-21"), commands(lines("10) ```mermaid", command.prependIndent("    "), "    ```")))
        assertEquals(listOf("a 3:17-23"), commands(lines("- - * ```mermaid", command.prependIndent("      "), "      ```")))
        assertEquals(listOf("a 3:13-19"), commands(lines("> ```mermaid", command.prependIndent("> "), "> ```")))
        assertEquals(listOf("a 3:12-18"), commands(lines(">```mermaid", command.prependIndent(">"), ">```")))
        assertEquals(listOf("a 3:15-21"), commands(lines("> - ```mermaid", command.prependIndent(">   "), ">   ```")))
        assertEquals(listOf("a 3:12-18"), commands(lines("-\t```mermaid", command.prependIndent("\t"), "\t```")))
        // more marks than those that open it close it too, and fewer or others do not
        assertEquals(listOf("a 3:11-17", "a 9:11-17"), commands(lines("```mermaid", command, "`````", "text", "", "```mermaid", command, "```")))
        assertEquals(listOf("a 5:11-17"), commands(lines("````mermaid", "eventmodeling", "```", "~~~~", "tf 01 cmd Shop.a", "````")))
        // one never closed ends with the file, or with what it is in
        assertEquals(listOf("a 3:11-17"), commands(lines("```mermaid", command)))
        assertEquals(listOf("a 3:13-19", "a 6:11-17"), commands(lines("> ```mermaid", command.prependIndent("> "), "```mermaid", command, "```")))
        assertEquals(listOf("a 3:13-19", "a 7:11-17"), commands(lines("- ```mermaid", command.prependIndent("  "), "text", "```mermaid", command, "```")))
    }

    @Test
    fun whatIsNotAFenceOfAnEventModelIsText() {
        val command = "eventmodeling\ntf 01 cmd Shop.a"
        val others = listOf(
            "", "# Nothing here\n\n```js\n1\n```\n", "```mermaid\nflowchart LR\n a --> b\n```", "```mermaidx\n$command\n```", "```\n$command\n```",
            "text\n\n    ```mermaid\n    eventmodeling\n    ```", "````md\n```mermaid\n$command\n```\n````", "~~~\n```mermaid\n$command\n```\n~~~",
            "``` mermaid `x`\n$command", "<!--\n```mermaid\n$command\n```\n-->", "mermaid $command", "```mermaid\n```", "\u00A0\nmermaid\n\u000B",
        )
        others.forEach { text ->
            val reading = EventModeling().check("doc/A.MD", text, Fixture.zdls)
            assertNull(reading.model, text)
            assertEquals(emptyList(), reading.findings)
            assertTrue(EventModeling().isEventModel("doc/A.MD") && !EventModeling().isEventModel("doc/A.MD", text), text)
        }
        assertTrue(EventModeling().isEventModel("a.md", "```mermaid\n$command"))
    }

    private val twoFences = """
        # Orders

        ## See them ##
        ```mermaid
        eventmodeling
        tf 01 evt Shop.OrderPlaced
        tf 02 rmo Shop.listOrders
        ```
        Then
        it is
        sent
        ----
        - ```mermaid
          eventmodeling
          tf 01 ui Clerk.Orders
          %% 😀
          /* 😀 */ tf 02 cmd Shop.shipOrder ->> 01
          tf 03 evt Shop.OrderCancelled
          tf 04 evt Shop.Nothing ->> 07
          ```
        ```mermaid
        flowchart LR
        ```
    """.trimIndent()

    @Test
    fun theFencesAreOneTimeline() {
        val reading = EventModeling().check("a.md", twoFences, Fixture.zdls)
        val model = reading.model!!
        assertEquals("mermaid", model.format)
        assertEquals(listOf("See them: 01 Shop.OrderPlaced", "sent: 01 Clerk.Orders"), model.slices.map { it.name })
        assertEquals(1, model.allTimelines.size)
        val ids = model.slices.flatMap { slice -> slice.blocks.map { it.id } }
        assertEquals(ids.distinct(), ids)
        // the orders shown in the first fence have the id, but not the address
        val expected = listOf(
            "WARNING em.input-not-shown mermaid a.md:17:21-35 Command 'shipOrder' needs address, which no earlier view shows. It is right if the person types it.",
            "ERROR em.event-not-emitted mermaid a.md:18:13-32 Neither command 'shipOrder' nor any flow after it emits 'OrderCancelled'.",
            "ERROR em.event-missing mermaid a.md:19:13-25 Event 'Nothing' is not in Shop.",
            "ERROR em.syntax mermaid a.md:19:26-32 Frame 04 comes from frame 07, which does not exist.",
        )
        assertEquals(expected, reading.findings.map { "${it.at} ${it.message}" })
        val windows = EventModeling().check("a.md", twoFences.replace("\n", "\r\n"), Fixture.zdls)
        assertEquals(reading.findings, windows.findings)
    }

    /** spec:flows/event-modeling#em-r17: a sketch is one diagram, not the file. */
    @Test
    fun aSketchBesideAnotherDiagramIsStillOne() {
        val sketch = "```mermaid\neventmodeling\ntf 01 cmd Place\ntf 02 evt Placed\n```\n"
        val other = "```mermaid\neventmodeling\ntf 01 cmd Shop.cancelOrder\ntf 02 evt Cancelled\n```\n"
        val findings = EventModeling().check("a.md", sketch + other + sketch, Fixture.zdls).findings
        assertEquals(listOf("ERROR em.name mermaid a.md:9:11-20"), findings.map { it.at })
    }

    @Test
    fun halfWrittenIsReadWithoutFailing() {
        val texts = listOf(twoFences, readTestFile("arcadia-monolith/eventmodeling/mermaid/customer-order.md"))
        texts.forEach { text -> text.indices.forEach { EventModeling().check("a.md", text.take(it), Fixture.zdls) } }
    }

    @Test
    fun hostileTextsAreReadInLinearTime() {
        val bodies = listOf("> ", "- ", "1. ", "```mermaid\n", "```\n", "~~~mermaid\neventmodeling\n~~~\n", "<!--\n", "<!-- ", "#", "# ", "`", "\t", " ", "> - \n", "- a\n", "=\n", "a\n-\n", "\r")
        bodies.forEach { body ->
            listOf("mermaid\n", "> - > - ```mermaid\neventmodeling\n").forEach { EventModeling().check("a.md", it + body.repeat(20_000), Fixture.zdls) }
        }
    }
}
