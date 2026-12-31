package io.zenwave360.language

import io.zenwave360.language.antlr.java.ZdlLexer
import io.zenwave360.language.antlr.java.ZdlParser
import io.zenwave360.language.antlr.java.ZflLexer
import io.zenwave360.language.antlr.java.ZflParser
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import kotlin.test.Test
import kotlin.test.assertEquals

/** The Java parsers have their own copy of the suffix javadoc check, in `_parser_members.java.txt` (DOSSIER/12). */
class JavaParserJavadocTest {

    private val cases = listOf(
        // between the two fields, description of the first, description of the second
        Triple("\n    // note\n    /** b */\n    ", null, "/** b */"),
        Triple(" // note\r\n\t/** b */\r\n\t", null, "/** b */"),
        Triple("\n    /** b */\n    ", null, "/** b */"),
        Triple(" /** a */\n    // note\n    ", "/** a */", null),
        Triple("\n    // note\n    /** a */, ", "/** a */", null),
    )

    @Test
    fun zdl() = cases.forEach { (between, first, second) ->
        val parser = ZdlParser(CommonTokenStream(ZdlLexer(CharStreams.fromString("entity A {\n    a String${between}b String\n}\n"))))
        val fields = parser.zdl().entity().single().entity_body().fields().field()
        assertEquals(0, parser.numberOfSyntaxErrors, between)
        assertEquals(listOf(first, second), fields.map { (it.javadoc() ?: it.suffix_javadoc())?.text?.ifEmpty { null } }, between)
    }

    @Test
    fun zfl() = cases.forEach { (between, first, second) ->
        val parser = ZflParser(CommonTokenStream(ZflLexer(CharStreams.fromString("flow F {\n start S {\n    a String${between}b String\n }\n}\n"))))
        val fields = parser.zfl().flow().single().flow_body().flow_start().single().fields().field()
        assertEquals(0, parser.numberOfSyntaxErrors, between)
        assertEquals(listOf(first, second), fields.map { (it.javadoc() ?: it.suffix_javadoc())?.text?.ifEmpty { null } }, between)
    }
}
