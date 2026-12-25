package io.zenwave360.language.eventmodeling.mermaid

private const val HEADER = "eventmodeling"

internal fun isBreak(c: Char) = c == '\n' || c == '\r'

internal fun isBlank(c: Char) = c == ' ' || c == '\t'

internal fun isSpace(c: Char) = c == ' ' || c in '\t'..'\r' || (c > '\u007F' && (c.isWhitespace() || c == '\uFEFF'))

internal fun isWord(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'

/** The first offset from [from] whose character is not [skipped]. */
internal inline fun String.pass(from: Int, skipped: (Char) -> Boolean): Int {
    var at = from
    while (at < length && skipped(this[at])) at++
    return at
}

/** The YAML before a diagram, without the [indent] of its lines. It starts at [start] of the text. */
internal class FrontMatter(source: String, val start: Int, end: Int, val indent: Int) {
    val yaml: String = source.substring(start, end).let { yaml -> if (indent == 0) yaml else yaml.lines().joinToString("\n") { it.drop(minOf(indent, it.pass(0, ::isBlank))) } }
}

/**
 * What Mermaid reads before the diagram: its front matter and its directives `%%{init: …}%%`, which are blank in [text], so every
 * offset is one of the original. [start] is where the diagram begins, after the front matter.
 */
internal class MermaidText(source: String) {
    private val block: Block? = frontMatter(source)
    val start: Int = block?.after ?: 0

    /** Null when there is none, or when Mermaid passes it without reading it. */
    val frontMatter: FrontMatter? = block?.close?.let { FrontMatter(source, block.start, it, block.indent) }
    val text: String = withoutDirectives(source, start)

    /** Whether it says it is an event model; it may still be a wrong one. */
    val isEventModel: Boolean get() {
        val at = passComments(start)
        // Mermaid passes a second block too
        return text.startsWith(HEADER, at) || endOfBlock(at)?.let { text.startsWith(HEADER, passComments(it)) } == true
    }

    private fun passComments(from: Int): Int {
        var at = text.pass(from, ::isSpace)
        while (text.startsWith("%%", at)) at = text.pass(endOfLine(text, at), ::isSpace)
        return at
    }

    private fun endOfBlock(open: Int): Int? {
        if (!isFence(text, open, "")) return null
        var line = nextLine(text, open)
        while (line < text.length && !isFence(text, line, "")) line = nextLine(text, line)
        return if (line < text.length) nextLine(text, line) else null
    }

    /** The front matter of a text, from the line [start] to the line [close], and the diagram is [after] it. [close] is null when it is not read. */
    private class Block(val start: Int, val close: Int?, val after: Int, val indent: Int)

    private companion object {
        fun endOfLine(text: String, at: Int) = text.pass(at) { !isBreak(it) }

        fun nextLine(text: String, at: Int): Int {
            val end = endOfLine(text, at)
            return if (text.startsWith("\r\n", end)) end + 2 else minOf(end + 1, text.length)
        }

        fun isFence(text: String, line: Int, indent: String): Boolean {
            if (!text.startsWith(indent, line) || !text.startsWith("---", line + indent.length)) return false
            val end = text.pass(line + indent.length + 3) { isSpace(it) && !isBreak(it) }
            return end == text.length || isBreak(text[end])
        }

        /** Whether the line is blank, a comment or one whole directive: what may be before the front matter. */
        fun isPassed(text: String, line: Int): Boolean {
            val first = text.pass(line) { isSpace(it) && !isBreak(it) }
            val end = endOfLine(text, first)
            if (first == end) return true
            if (!text.startsWith("%%", first)) return false
            if (!text.startsWith("%%{", first)) return true
            return text.substring(first + 3, end).let { "}%%" in it && it.substringAfter("}%%").isBlank() }
        }

        /** The front matter ends at the first `---` with the indent of the one that opens it, or at one without indent. Unclosed, it takes all the text. */
        fun frontMatter(text: String): Block? {
            var open = 0
            while (open < text.length && isPassed(text, open)) open = nextLine(text, open)
            val indent = text.substring(open, text.pass(open) { isSpace(it) && !isBreak(it) })
            if (!isFence(text, open, indent)) return null
            val start = nextLine(text, open)
            var onlyBlank = true
            var empty = -1
            var unindented = -1
            var line = start
            while (line < text.length) {
                if (isFence(text, line, indent)) {
                    if (!onlyBlank) return Block(start, line, nextLine(text, line), indent.length)
                    // one with nothing before it closes the block only when there is no other
                    empty = line
                    onlyBlank = false
                } else {
                    if (unindented < 0 && isFence(text, line, "")) unindented = line
                    onlyBlank = onlyBlank && text.pass(line) { isSpace(it) && !isBreak(it) } == endOfLine(text, line)
                }
                line = nextLine(text, line)
            }
            val close = if (empty >= 0) empty else unindented
            return Block(start, null, if (close >= 0) nextLine(text, close) else text.length, indent.length)
        }

        fun withoutDirectives(text: String, start: Int): String {
            var open = text.indexOf("%%{", start)
            if (open < 0) return text
            val out = StringBuilder(text.length)
            var done = 0
            var close = 0
            while (open >= 0) {
                val name = text.pass(open + 3, ::isSpace)
                val afterName = text.pass(name, ::isWord)
                var end = open + 3
                if (afterName > name) {
                    if (close in 0..<open + 3) close = text.indexOf("}%%", open + 3)
                    end = if (close >= 0) close + 3 else endOfUnclosed(text, afterName)
                    out.append(text, done, open).append(" ".repeat(end - open))
                    done = end
                }
                open = text.indexOf("%%{", end)
            }
            return out.append(text, done, text.length).toString()
        }

        /** An unclosed directive takes the word after its name or, without one, all the rest. */
        fun endOfUnclosed(text: String, afterName: Int): Int {
            var value = text.pass(afterName, ::isSpace)
            if (text.startsWith(":", value)) value = text.pass(value + 1, ::isSpace)
            val end = text.pass(value, ::isWord)
            return if (end > value) end else text.length
        }
    }
}
