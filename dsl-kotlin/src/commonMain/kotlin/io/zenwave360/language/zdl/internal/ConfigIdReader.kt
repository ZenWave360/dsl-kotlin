package io.zenwave360.language.zdl.internal

import io.zenwave360.language.antlr.ZdlLexer
import org.antlr.v4.kotlinruntime.Token

/** Reads the `config` of a ZDL up to its end, entry by entry as the grammar has them (`config_body`), without parsing. */
internal class ConfigIdReader(private val lexer: ZdlLexer) {
    private var current: Token = read(lexer)

    private fun read(lexer: ZdlLexer): Token {
        while (true) {
            val token = lexer.nextToken()
            if (token.type == Token.EOF || (token.channel == Token.DEFAULT_CHANNEL && token.type != ZdlLexer.Tokens.JAVADOC)) return token
        }
    }

    private fun next(): Token = current.also { if (it.type != Token.EOF) current = read(lexer) }

    private fun isAt(vararg types: Int) = current.type in types

    fun read(): String? {
        while (!isAt(Token.EOF)) {
            if (isAt(ZdlLexer.Tokens.CONFIG)) {
                next()
                if (isAt(ZdlLexer.Tokens.LBRACE)) return id()
            } else value()
        }
        return null
    }

    private fun id(): String? {
        var id: String? = null
        next()
        while (!isAt(Token.EOF, ZdlLexer.Tokens.RBRACE)) {
            val name = next().text
            if (name == "--") {
                next()
                if (isAt(ZdlLexer.Tokens.EQUALS)) repeat(2) { next() }
                continue
            }
            if (isAt(Token.EOF, ZdlLexer.Tokens.RBRACE)) break
            var value = value()
            while (isAt(ZdlLexer.Tokens.COMMA, ZdlLexer.Tokens.COLON)) {
                next()
                value()
                value = null
            }
            if (name == "id") id = value?.let(::text)
        }
        return id
    }

    /** Passes a value, and gives it when it is not an object or an array. */
    private fun value(): Token? {
        val first = next()
        if (first.type != ZdlLexer.Tokens.LBRACE && first.type != ZdlLexer.Tokens.LBRACK) return first
        var depth = 1
        while (depth > 0 && !isAt(Token.EOF)) {
            when (next().type) {
                ZdlLexer.Tokens.LBRACE, ZdlLexer.Tokens.LBRACK -> depth++
                ZdlLexer.Tokens.RBRACE, ZdlLexer.Tokens.RBRACK -> depth--
            }
        }
        return null
    }

    private fun text(value: Token): String? {
        val text = value.text.orEmpty()
        return when (value.type) {
            ZdlLexer.Tokens.INT, ZdlLexer.Tokens.NUMBER, ZdlLexer.Tokens.TRUE, ZdlLexer.Tokens.FALSE, ZdlLexer.Tokens.NULL -> null
            ZdlLexer.Tokens.MULTILINE_STRING -> ZdlListenerUtils.unquoteMultiline(text)
            ZdlLexer.Tokens.DOUBLE_QUOTED_STRING -> ZdlListenerUtils.unquote(text, "\"")
            ZdlLexer.Tokens.SINGLE_QUOTED_STRING -> ZdlListenerUtils.unquote(text, "'")
            else -> text
        }
    }
}
