package io.zenwave360.language.eventmodeling.mermaid

internal enum class TokenKind {
    /** A keyword or a name. */
    WORD,
    NUMBER, ARROW, OPEN, CLOSE, TICK, DOT,

    /** `{ … }`, `"…"` or `'…'` in one line. */
    INLINE_DATA,

    /** `{`, its lines, and `}` in a line of its own. */
    DATA_BLOCK,

    /** `title …`, `accTitle: …` or `accDescr: …`, after something else in its line. */
    TITLE,

    /** Characters that are nothing. */
    UNKNOWN,
}

internal class Token(val kind: TokenKind, val text: String, val start: Int) {
    val end: Int get() = start + text.length
}

/**
 * The tokens of an `eventmodeling` diagram, with the rules of Mermaid 13 (its `diagram-eventmodeling` package, MIT). No search is
 * repeated for what an earlier one has covered, so the time is linear in any text.
 */
internal class MermaidLexer(private val text: String, private val start: Int) {

    /** A search for the first place from an offset on: what it finds holds for every offset up to there. */
    private inner class Search(private val find: (Int) -> Int) {
        private var from = -1
        private var found = -1

        fun from(at: Int): Int {
            if (from < 0 || at < from || (found >= 0 && at > found)) {
                from = at
                found = find(at)
            }
            return found
        }
    }

    private val brace = Search { text.indexOf('}', it) }
    private val commentEnd = Search { text.indexOf("*/", it) }
    private val dataLineEnd = Search { from -> text.pass(from) { !isBreak(it) && it != '\u2028' && it != '\u2029' } }
    private val blockEnd = Search { closingLine("}", it) }
    private val yamlEnd = Search { closingLine("---", it) }

    /** The end of the line for which [lastInLine] has the last closer of each kind. */
    private var lineOfLast = -1
    private val lastInLine = mutableMapOf<Char, Int>()

    private var kind: TokenKind? = null

    fun tokens(): List<Token> {
        val tokens = mutableListOf<Token>()
        var at = start
        var unknown = -1
        while (at <= text.length) {
            val end = if (at < text.length) scan(at) else at
            if (end >= 0 && unknown >= 0) {
                tokens += Token(TokenKind.UNKNOWN, text.substring(unknown, at), unknown)
                unknown = -1
            }
            if (at == text.length) break
            if (end < 0) {
                if (unknown < 0) unknown = at
                at += if (text[at].isHighSurrogate() && at + 1 < text.length) 2 else 1
            } else {
                kind?.let { tokens += Token(it, text.substring(at, end), at) }
                at = end
            }
        }
        return tokens
    }

    /** The end of what starts at [at], and its [kind], null when it is nothing to read; -1 when nothing starts there. */
    private fun scan(at: Int): Int {
        val c = text[at]
        return when {
            c in '0'..'9' -> found(TokenKind.NUMBER, minOf(at + 3, text.length).let { limit -> (at + 1 until limit).firstOrNull { text[it] !in '0'..'9' } ?: limit })
            isWord(c) -> found(TokenKind.WORD, text.pass(at, ::isWord))
            isSpace(c) -> title(at) ?: found(null, text.pass(at, ::isSpace))
            c == '.' -> found(TokenKind.DOT, at + 1)
            c == '`' -> found(TokenKind.TICK, at + 1)
            c == '{' -> inlineData(at, '}') ?: dataBlock(at) ?: -1
            c == '"' || c == '\'' -> inlineData(at, c) ?: -1
            text.startsWith("->>", at) -> found(TokenKind.ARROW, at + 3)
            text.startsWith("---", at) -> yaml(at) ?: -1
            text.startsWith("[[", at) -> found(TokenKind.OPEN, at + 2)
            text.startsWith("]]", at) -> found(TokenKind.CLOSE, at + 2)
            text.startsWith("%%", at) || text.startsWith("//", at) -> found(null, text.pass(at) { !isBreak(it) })
            text.startsWith("/*", at) -> commentEnd.from(at + 2).let { if (it < 0) -1 else found(null, it + 2) }
            else -> -1
        }
    }

    private fun found(kind: TokenKind?, end: Int): Int {
        this.kind = kind
        return end
    }

    /** A title starts after a blank of its line: at the start of a line, the word is a name. */
    private fun title(at: Int): Int? {
        if (!isBlank(text[at])) return null
        val word = text.pass(at, ::isBlank)
        if (text.startsWith("title", word)) return found(TokenKind.TITLE, if (word + 5 < text.length && isBlank(text[word + 5])) endOfTitle(word + 5) else word + 5)
        val isDescription = text.startsWith("accDescr", word)
        if (!isDescription && !text.startsWith("accTitle", word)) return null
        val colon = text.pass(word + 8, ::isBlank)
        if (text.startsWith(":", colon)) return found(TokenKind.TITLE, endOfTitle(colon))
        val open = text.pass(word + 8, ::isSpace)
        if (!isDescription || !text.startsWith("{", open)) return null
        val close = brace.from(open)
        return if (close < 0) null else found(TokenKind.TITLE, close + 1)
    }

    private fun endOfTitle(from: Int): Int {
        var at = from
        while (at < text.length && !isBreak(text[at]) && !text.startsWith("%%", at)) at++
        return at
    }

    /** Up to the last [closer] of the line, whatever is before it. */
    private fun inlineData(at: Int, closer: Char): Int? {
        val lineEnd = dataLineEnd.from(at)
        if (lineEnd != lineOfLast) {
            lineOfLast = lineEnd
            lastInLine.clear()
        }
        val last = lastInLine.getOrPut(closer) {
            var last = lineEnd - 1
            while (last > at && text[last] != closer) last--
            last
        }
        return if (last > at) found(TokenKind.INLINE_DATA, last + 1) else null
    }

    private fun dataBlock(at: Int): Int? = block(at + 1, "}", blockEnd)?.let { found(TokenKind.DATA_BLOCK, it) }

    private fun yaml(at: Int): Int? = block(at + 3, "---", yamlEnd)?.let { found(null, it) }

    /** The end of the block that opens before [from]: the first line with [closer] after some other one or, without it, the first line. */
    private fun block(from: Int, closer: String, search: Search): Int? {
        val lineEnd = text.pass(from, ::isBlank)
        val body = lineEnd + breakAt(lineEnd)
        if (body == lineEnd) return null
        val close = if (body < text.length) search.from(body + 1) else -1
        if (close >= 0) return close + closer.length
        return if (text.startsWith(closer, body) && isEnd(body + closer.length)) body + closer.length else null
    }

    private fun closingLine(closer: String, from: Int): Int {
        var at = text.indexOf(closer, from)
        while (at >= 0 && !(isBreak(text[at - 1]) && isEnd(at + closer.length))) at = text.indexOf(closer, at + 1)
        return at
    }

    private fun isEnd(at: Int) = at >= text.length || isSpace(text[at])

    private fun breakAt(at: Int) = if (text.startsWith("\r\n", at)) 2 else if (at < text.length && isBreak(text[at])) 1 else 0
}
