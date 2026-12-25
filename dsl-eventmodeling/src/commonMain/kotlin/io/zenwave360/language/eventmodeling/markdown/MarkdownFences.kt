package io.zenwave360.language.eventmodeling.markdown

/**
 * A fence of a Markdown file. [text] is what is inside, without the indent or the `>` before each line: the line `n` of it, from 0,
 * is `firstLine + n` of the file, and starts there after `margins[n]` characters.
 */
internal class MarkdownFence(val language: String, val heading: String?, val text: String, val firstLine: Int, val margins: List<Int>)

/** The fences of a Markdown file, in its order, as CommonMark finds them: also in lists and quotes, and one that is never closed. */
internal class MarkdownFences(text: String) {
    private val lines = text.removePrefix("\uFEFF").lines()
    private val fences = mutableListOf<MarkdownFence>()

    /** The quotes and the items of lists where the last line is: [QUOTE], or the columns that the text of an item is indented. */
    private val containers = mutableListOf<Int>()
    private var heading: String? = null
    private var next = 0

    /** A line, read from its start. Its columns are not its characters: a tab goes to the next multiple of four. */
    private class Line(val text: String) {
        var at = 0
        private var column = 0

        val rest: String get() = text.substring(at)

        /** The columns of blank before the next character. */
        fun indent(): Int {
            var columns = column
            for (index in at until text.length) columns = after(text[index], columns) ?: return columns - column
            return columns - column
        }

        fun isBlank() = (at until text.length).all { text[it] == ' ' || text[it] == '\t' }

        fun passBlank(columns: Int) {
            val end = column + columns
            while (at < text.length && column < end) {
                column = after(text[at], column) ?: return
                at++
            }
        }

        fun pass(characters: Int) {
            at += characters
            column += characters
        }

        private fun after(c: Char, column: Int): Int? = if (c == ' ') column + 1 else if (c == '\t') column + 4 - column % 4 else null
    }

    fun read(): List<MarkdownFence> {
        var paragraph: String? = null
        while (next < lines.size) {
            val line = Line(lines[next++])
            val matched = enter(line)
            while (containers.size > matched) containers.removeLast()
            open(line)
            if (line.isBlank() || line.indent() >= CODE_INDENT) {
                paragraph = null
                continue
            }
            val indent = line.indent()
            line.passBlank(indent)
            val rest = line.rest.trimEnd()
            val fence = marks(rest)
            when {
                fence != null -> fence(fence, rest.drop(fence.length).trim(), indent)
                rest.startsWith("<!--") -> comment(rest)
                rest.startsWith("#") -> title(rest)?.let { heading = it }
                paragraph != null && (rest.all { it == '=' } || rest.all { it == '-' }) -> heading = paragraph
            }
            paragraph = rest.takeIf { fence == null && !it.startsWith("#") }
        }
        return fences
    }

    /** Goes past the containers that go on in [line], and says how many. */
    private fun enter(line: Line): Int {
        containers.forEachIndexed { index, container ->
            if (container == QUOTE) {
                if (!quote(line)) return index
            } else if (!line.isBlank()) {
                if (line.indent() < container) return index
                line.passBlank(container)
            }
        }
        return containers.size
    }

    private fun quote(line: Line): Boolean {
        val indent = line.indent()
        if (indent >= CODE_INDENT) return false
        val mark = line.text.indexOfFirst(line.at) { it != ' ' && it != '\t' }
        if (mark < 0 || line.text[mark] != '>') return false
        line.passBlank(indent)
        line.pass(1)
        line.passBlank(1)
        return true
    }

    /** Opens the quotes and the items that start in [line]. */
    private fun open(line: Line) {
        while (containers.size < MAX_CONTAINERS) {
            if (quote(line)) {
                containers += QUOTE
                continue
            }
            val indent = line.indent()
            if (indent >= CODE_INDENT) return
            val start = line.text.indexOfFirst(line.at) { it != ' ' && it != '\t' }
            if (start < 0) return
            val digits = line.text.indexOfFirst(start) { it !in '0'..'9' }.let { if (it < 0) line.text.length else it } - start
            val mark = when {
                digits in 1..9 && line.text.getOrNull(start + digits).let { it == '.' || it == ')' } -> digits + 1
                digits == 0 && line.text[start] in "-+*" -> 1
                else -> return
            }
            if (line.text.getOrNull(start + mark).let { it != null && it != ' ' && it != '\t' }) return
            line.passBlank(indent)
            line.pass(mark)
            val blank = line.indent()
            val after = if (line.isBlank() || blank > CODE_INDENT) 1 else blank
            line.passBlank(after)
            containers += indent + mark + after
        }
    }

    /** The marks of a fence that [rest] opens. */
    private fun marks(rest: String): String? {
        val mark = rest.firstOrNull()?.takeIf { it == '`' || it == '~' } ?: return null
        val marks = rest.takeWhile { it == mark }
        return marks.takeIf { it.length >= 3 && (mark == '~' || rest.indexOf('`', it.length) < 0) }
    }

    private fun fence(marks: String, info: String, indent: Int) {
        val first = next
        val content = mutableListOf<String>()
        val margins = mutableListOf<Int>()
        while (next < lines.size) {
            val line = Line(lines[next])
            // a quote or an item that ends, ends its fences
            if (enter(line) < containers.size) break
            next++
            if (line.indent() < CODE_INDENT && line.rest.trim().let { it.length >= marks.length && it.all { c -> c == marks[0] } }) break
            line.passBlank(minOf(indent, line.indent()))
            content += line.rest
            margins += line.at
        }
        fences += MarkdownFence(info.takeWhile { it != ' ' && it != '\t' }, heading, content.joinToString("\n"), first + 1, margins)
    }

    /** What is in a comment is not shown. */
    private fun comment(rest: String) {
        var text = rest.drop(4)
        while ("-->" !in text && next < lines.size) {
            val line = Line(lines[next])
            if (enter(line) < containers.size) return
            next++
            text = line.rest
        }
    }

    private fun title(rest: String): String? {
        val level = rest.takeWhile { it == '#' }.length
        if (level > 6 || (rest.length > level && rest[level] != ' ' && rest[level] != '\t')) return null
        val text = rest.drop(level).trim()
        val open = text.trimEnd('#')
        return (if (open.isEmpty() || open.last() == ' ' || open.last() == '\t') open else text).trim()
    }

    private inline fun String.indexOfFirst(from: Int, isIt: (Char) -> Boolean): Int {
        for (index in from until length) if (isIt(this[index])) return index
        return -1
    }

    private companion object {
        const val QUOTE = 0
        const val CODE_INDENT = 4
        const val MAX_CONTAINERS = 50
    }
}
