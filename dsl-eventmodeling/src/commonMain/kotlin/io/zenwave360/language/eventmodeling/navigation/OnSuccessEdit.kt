package io.zenwave360.language.eventmodeling.navigation

/**
 * Writes the `onSuccess` of a command in the [text] of its ZDL, in the `@ui` that it has or in a new one, and touches nothing else
 * (spec:flows/navigation-map#nav-r17). [method] is where the [locations] of the ZDL have it, and [annotations] the values of each `@ui`.
 */
internal class OnSuccessEdit(private val text: String, private val locations: Map<String, Any?>, private val method: String, private val annotations: List<Any?>) {
    private val ui = "$method.options.ui"

    /** Null when it has several, or one that is not about pages. */
    fun to(page: String): NavigationEdit? {
        val datum = "onSuccess: \"$page\""
        val annotation = annotations.firstOrNull() as? Map<*, *>
        return when {
            annotations.isEmpty() -> before(at("$method.optionsList.0") ?: at("$method.name"), "@ui($datum)")
            annotations.size > 1 -> null
            annotation == null -> if (annotations.single() == true && at("$ui.value") == null) at("$ui.name")?.let { edit(it.last + 1, it.last + 1, "($datum)") } else null
            "onSuccess" in annotation -> at("$ui.value.onSuccess")?.let { replaced(it, page) }
            annotation.isEmpty() -> at("$ui.value")?.let { edit(it.first + 1, it.first + 1, datum) }
            else -> before(at("$ui.value.${annotation.keys.first()}"), "$datum,")
        }
    }

    /** [written] before what is at [place]: in a line of its own when that one starts its line. */
    private fun before(place: IntRange?, written: String): NavigationEdit? {
        if (place == null) return null
        val startOfLine = text.lastIndexOf('\n', place.first - 1) + 1
        val margin = text.substring(startOfLine, place.first)
        val lineBreak = if (text.startsWith("\r\n", startOfLine - 2)) "\r\n" else "\n"
        return edit(place.first, place.first, written + if (margin.isBlank()) lineBreak + margin else " ")
    }

    /** The value in [pair], `onSuccess: "…"`, with its own quotes. One that only named a page still does. */
    private fun replaced(pair: IntRange, page: String): NavigationEdit {
        val quoted = text[pair.first].takeIf { it == '"' || it == '\'' }
        val key = if (quoted == null) pair.first else text.indexOf(quoted, pair.first + 1)
        val start = blank(text.indexOf(':', key) + 1)
        val quote = text[start].takeIf { it == '\'' } ?: '"'
        val isForward = !text.substring(start, pair.last + 1).trimStart('"', '\'').trimStart().startsWith("redirect:") && !page.startsWith("redirect:/")
        return edit(start, pair.last + 1, "$quote${if (isForward) page.removePrefix("redirect:") else page}$quote")
    }

    /** The end of the blanks and the comments at [from]. */
    private fun blank(from: Int): Int {
        var at = from
        while (true) {
            at = when {
                text[at].isWhitespace() -> at + 1
                text.startsWith("/*", at) -> text.indexOf("*/", at + 2) + 2
                text.startsWith("//", at) -> text.indexOf('\n', at) + 1
                else -> return at
            }
        }
    }

    /** Where the ZDL has something. Its locations count characters, and not their halves. */
    private fun at(location: String): IntRange? {
        val place = locations[location] as? IntArray ?: return null
        var line = 0
        repeat(place[2] - 1) { line = text.indexOf('\n', line) + 1 }
        val start = pass(line, place[3])
        return start until pass(start, place[1] - place[0])
    }

    private fun pass(from: Int, characters: Int): Int {
        var at = from
        repeat(characters) { at += if (text[at].isHighSurrogate() && at + 1 < text.length && text[at + 1].isLowSurrogate()) 2 else 1 }
        return at
    }

    private fun edit(from: Int, to: Int, newText: String): NavigationEdit {
        val (line, column) = position(from)
        val (endLine, endColumn) = position(to)
        return NavigationEdit(line, column, endLine, endColumn, newText)
    }

    private fun position(index: Int): Pair<Int, Int> {
        val startOfLine = text.lastIndexOf('\n', index - 1) + 1
        return text.substring(0, startOfLine).count { it == '\n' } + 1 to text.substring(startOfLine, index).count { !it.isLowSurrogate() } + 1
    }
}
