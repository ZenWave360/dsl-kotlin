package io.zenwave360.language.docs.dossier

import io.zenwave360.language.docs.DocsSource

/** A Markdown link of a use case. [path] is relative to the folder of the sources, [element] is what follows `#`. */
internal class ModelLink(val label: String, val path: String, val element: String?)

/** A use case file (spec:flows/dossier#dos-r2). The texts are as written; [problems] say what the form lacks. */
internal class UseCase(val source: DocsSource) {
    val title: String
    val actor: String?
    val goal: String?
    val ends: List<String>
    val links: List<ModelLink>
    val problems: List<String>

    init {
        var heading: String? = null
        val fields = linkedMapOf<String, MutableList<String>>()
        var current: MutableList<String>? = null
        var other = false
        for (line in markdownText(source.content)) {
            if (line.isBlank()) continue
            val field = FIELD.matchEntire(line)
            val nested = NESTED.matchEntire(line)
            when {
                heading == null && line.startsWith("# ") -> heading = line.drop(2).trim()
                // A field that is written twice has both.
                field != null -> current = fields.getOrPut(field.groupValues[1].lowercase()) { mutableListOf() }.also { it += field.groupValues[2].trim() }
                nested != null && current != null -> current += nested.groupValues[1].trim()
                line.first().isWhitespace() && current != null -> current[current.lastIndex] = (current.last() + " " + line.trim()).trim()
                else -> { other = true; current = null }
            }
        }
        title = heading.orEmpty().ifEmpty { source.path.substringAfterLast('/').removeSuffix(".md") }
        actor = fields["actor"]?.joined()
        goal = fields["goal"]?.joined()
        ends = fields["ends"].orEmpty().filter { it.isNotEmpty() }
        links = fields["model"].orEmpty().flatMap { text -> LINK.findAll(text).map { it.groupValues[1] to it.groupValues[2] } }
            .filterNot { (_, href) -> "://" in href }
            .map { (label, href) -> ModelLink(label.trim('`'), resolvePath(source.path, href.substringBefore('#')), href.substringAfter('#', "").ifEmpty { null }) }
        problems = listOfNotNull(
            if (heading == null) "it has no title" else null,
            if (actor == null) "it has no actor" else null,
            if (goal == null) "it has no goal" else null,
            if (ends.isEmpty()) "it has no ends" else null,
            if (links.isEmpty()) "it has no link to a model" else null,
            if (other || fields.keys.any { it !in FIELDS }) "it has text outside title, actor, goal, ends and model, which is not shown" else null,
        )
    }

    private fun List<String>.joined(): String? = filter { it.isNotEmpty() }.joinToString(", ").ifEmpty { null }

    private companion object {
        val FIELDS = setOf("actor", "goal", "ends", "model")
        val FIELD = Regex("^[-*] \\*\\*([A-Za-z]+):?\\*\\*:?(.*)$")
        val NESTED = Regex("^\\s+(?:[-*+]|\\d+[.)]) (.*)$")
        val LINK = Regex("\\[([^\\]]*)\\]\\(([^)\\s]*)\\)")
    }
}

/** The lines of a Markdown file without its front matter and its code blocks. */
internal fun markdownText(text: String): List<String> {
    val lines = text.lines()
    val end = if (lines.first() == "---") lines.drop(1).indexOfFirst { it == "---" } + 1 else 0
    var fence: String? = null
    return lines.drop(if (end > 0) end + 1 else 0).filter { line ->
        val mark = FENCE.find(line)?.groupValues?.get(1)
        val open = fence
        when {
            open == null -> { fence = mark; mark == null }
            else -> { if (mark != null && mark.startsWith(open)) fence = null; false }
        }
    }
}

private val FENCE = Regex("^ {0,3}(`{3,}|~{3,})")

/** The path that [href], written in the file [from], names: both relative to the same folder, without `.` or inner `..`. */
internal fun resolvePath(from: String, href: String): String {
    val folder = from.replace('\\', '/').substringBeforeLast('/', "")
    val result = mutableListOf<String>()
    for (segment in (folder.split('/') + href.replace('\\', '/').replace("%20", " ").split('/'))) {
        when {
            segment.isEmpty() || segment == "." -> {}
            segment == ".." && result.isNotEmpty() && result.last() != ".." -> result.removeAt(result.lastIndex)
            else -> result += segment
        }
    }
    return result.joinToString("/")
}

/** A row of `GLOSSARY.md` (`| Identifier | Term | Definition |`) under its `##` heading. */
internal class GlossaryTerm(val identifier: String, val term: String, val definition: String, val group: String) {
    /** The identifier, or the term of what has none: `(not modeled)`, `(operation)`. */
    val name: String get() = if (identifier.startsWith("(")) term else identifier
}

internal fun glossaryTerms(text: String): List<GlossaryTerm> {
    var group = ""
    var columns: List<String> = emptyList()
    val terms = mutableListOf<GlossaryTerm>()
    for (line in text.lines()) {
        if (line.startsWith("## ")) group = line.drop(3).trim()
        if (!line.trimStart().startsWith("|")) { columns = emptyList(); continue }
        val cells = line.trim().removePrefix("|").removeSuffix("|").split(Regex("(?<!\\\\)\\|")).map { it.trim().replace("\\|", "|") }
        if (columns.isEmpty()) { columns = cells.map { it.lowercase() }; continue }
        if (cells.all { it.matches(Regex(":?-+:?")) }) continue
        val identifier = cells.getOrNull(columns.indexOf("identifier")) ?: continue
        val definition = cells.getOrNull(columns.indexOf("definition")).orEmpty()
        // The term is the column after the identifier: a project in several languages has one column for each.
        terms += GlossaryTerm(identifier.trim('`'), cells.getOrNull(columns.indexOf("identifier") + 1).orEmpty(), definition, group)
    }
    return terms
}
