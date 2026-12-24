package io.zenwave360.language

import io.zenwave360.language.utils.JSONPath
import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zdl.formatter.ZdlFormatter
import io.zenwave360.language.zfl.ZflParser
import io.zenwave360.language.zfl.formatter.ZflFormatter
import kotlin.test.Test
import kotlin.test.assertEquals

/** A javadoc on its own line belongs to the next declaration, whatever comments are in between (DOSSIER/12). */
class JavadocAfterCommentTest {

    /** Two members of one block, [first] and [second], and where the model keeps the description of each. */
    private class Block(val name: String, val open: String, val first: String, val second: String, val close: String, val docA: String, val docB: String)

    private val order = "@aggregate entity Order {\n    id String\n}\n"

    private fun fields(kind: String, collection: String) =
        Block(kind, "$kind Thing {\n", "a String", "b String", "}\n", "$.$collection.Thing.fields.a.javadoc", "$.$collection.Thing.fields.b.javadoc")

    /** The blocks whose members also take a description after them, on the same line. */
    private val zdlBlocks = listOf(
        Block("service", "${order}service Orders for (Order) {\n", "a(id) Order", "b(id) Order", "}\n",
            "$.services.Orders.methods.a.javadoc", "$.services.Orders.methods.b.javadoc"),
        Block("service with events", "${order}event Done {\n}\nservice Orders for (Order) {\n", "a(id) Order withEvents Done", "@post b(id) Order", "}\n",
            "$.services.Orders.methods.a.javadoc", "$.services.Orders.methods.b.javadoc"),
        Block("aggregate", "${order}input In {\n}\naggregate Agg (Order) {\n", "a(In)", "b(In)", "}\n",
            "$.aggregates.Agg.commands.a.javadoc", "$.aggregates.Agg.commands.b.javadoc"),
        Block("enum", "enum Color {\n", "A", "B", "}\n", "$.enums.Color.values.A.javadoc", "$.enums.Color.values.B.javadoc"),
        Block("enum with values", "enum Color {\n", "A(1)", "B(2)", "}\n", "$.enums.Color.values.A.javadoc", "$.enums.Color.values.B.javadoc"),
        fields("entity", "entities"), fields("input", "inputs"), fields("output", "outputs"), fields("event", "events"),
        Block("validated fields", "entity Thing {\n", "a String required maxlength(3)", "b String", "}\n",
            "$.entities.Thing.fields.a.javadoc", "$.entities.Thing.fields.b.javadoc"),
        Block("nested fields", "entity Thing {\n item Item {\n", "a String", "b String", "}\n}\n",
            "$.entities.Item.fields.a.javadoc", "$.entities.Item.fields.b.javadoc"),
    )
    private val zflBlocks = listOf(
        Block("start", "flow F {\n    start Begin {\n", "a String", "b String", "    }\n}\n",
            "$.flows.F.starts.Begin.fields.a.javadoc", "$.flows.F.starts.Begin.fields.b.javadoc"),
    )

    private fun parse(block: Block, text: String): Map<String, Any?> = if (block in zflBlocks) ZflParser().parseModel(text) else ZdlParser().parseModel(text)
    private fun format(block: Block, text: String): String = if (block in zflBlocks) ZflFormatter().format(text) else ZdlFormatter().format(text)

    /** Checks [between], the text from the first member to the second, with LF and CRLF, before and after the formatter. */
    private fun check(between: String, docA: String?, docB: String?, before: String = "") {
        for (block in zdlBlocks + zflBlocks) {
            val source = "${block.open}$before    ${block.first}$between${block.second}\n${block.close}"
            for ((form, text) in listOf(
                "lf" to source,
                "crlf" to source.replace("\n", "\r\n"),
                "formatted" to format(block, source),
                "formatted crlf" to format(block, source.replace("\n", "\r\n")),
            )) {
                val model = parse(block, text)
                assertEquals(emptyList<Any?>(), model["problems"], "${block.name}, $form, problems of\n$text")
                assertEquals(docA.orEmpty(), JSONPath.get(model, block.docA) ?: "", "${block.name}, $form, first in\n$text")
                assertEquals(docB.orEmpty(), JSONPath.get(model, block.docB) ?: "", "${block.name}, $form, second in\n$text")
            }
        }
    }

    @Test
    fun a_line_comment_before_a_javadoc() = check("\n    // note\n    /** doc b */\n    ", null, "doc b")

    @Test
    fun a_line_comment_before_a_javadoc_when_the_first_has_its_own() =
        check("\n    // note\n    /** doc b */\n    ", "doc a", "doc b", before = "    /** doc a */\n")

    @Test
    fun several_line_comments() = check("\n\n    // one\n    // two\n    //\n    /** doc b */\n    ", null, "doc b")

    @Test
    fun tabs() = check("\n\t// note\n\t\t/** doc b */\n\t", null, "doc b")

    @Test
    fun javadoc_at_column_zero() = check("\n// note\n/** doc b */\n", null, "doc b")

    @Test
    fun a_line_comment_on_the_line_of_the_first() = check(" // note\n    /** doc b */\n    ", null, "doc b")

    @Test
    fun block_comments() {
        check("\n    /* note */\n    /** doc b */\n    ", null, "doc b")
        check("\n    /* note */ /** doc b */\n    ", null, "doc b")
        check("\n    // note\n    /* note */ /** doc b */\n    ", null, "doc b")
    }

    @Test
    fun no_comment() = check("\n    /** doc b */\n    ", null, "doc b")

    @Test
    fun a_suffix_javadoc_stays_with_the_first() {
        check(" /** doc a */\n    ", "doc a", null)
        check(" /* note */ /** doc a */\n    ", "doc a", null)
        check(" /** doc a */ // note\n    ", "doc a", null)
        check(" /** doc a */\n    // one\n    // two\n    ", "doc a", null)
        check(" /** doc a */\n    // note\n    /** doc b */\n    ", "doc a", "doc b")
    }

    @Test
    fun relationships_and_policies() {
        val model = ZdlParser().parseModel("""
            entity A {
            }
            entity B {
            }
            relationship OneToMany {
                // note
                /** doc from */
                A{bs} to
                // note
                /** doc to */
                B{a}
                // note
                /** doc second */
                B{as} to A{b}
            }
            rules {
                one "1"
                // note
                /** doc two */
                two "2"
            }
        """.trimIndent())
        assertEquals(emptyList<Any?>(), model["problems"])
        assertEquals("doc from", JSONPath.get(model, "$.relationships.OneToMany.OneToMany_A{bs}_B{a}.commentInFrom"))
        assertEquals("doc to", JSONPath.get(model, "$.relationships.OneToMany.OneToMany_A{bs}_B{a}.commentInTo"))
        assertEquals("doc second", JSONPath.get(model, "$.relationships.OneToMany.OneToMany_B{as}_A{b}.commentInFrom"))
        assertEquals(null, JSONPath.get(model, "$.rules.one.javadoc"))
        assertEquals("doc two", JSONPath.get(model, "$.rules.two.javadoc"))
    }

    /** These parsed before the fix: with nothing to describe after it, the javadoc stays with the member above. */
    @Test
    fun a_javadoc_with_no_declaration_after_it_is_not_a_syntax_error() {
        for (rest in listOf("\n", ", b String\n", " {\n    c String\n}\n", "\n    /** doc b */\n    b String\n")) {
            val model = ZdlParser().parseModel("entity Thing {\n    a Other\n    // note\n    /** doc a */$rest}\n")
            assertEquals("doc a", JSONPath.get(model, "$.entities.Thing.fields.a.javadoc"), rest)
            assertEquals(emptyList<Any?>(), model.getProblems().filter { "input" in it.toString() || "missing" in it.toString() }, rest)
        }
        val flow = ZflParser().parseModel("flow F {\n    start Begin {\n        a String\n        // note\n        /** doc a */\n    }\n}\n")
        assertEquals("doc a", JSONPath.get(flow, "$.flows.F.starts.Begin.fields.a.javadoc"))
        assertEquals(emptyList<Any?>(), flow["problems"])
    }
}
