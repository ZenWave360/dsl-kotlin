package io.zenwave360.language.docs.dossier

import io.zenwave360.language.docs.DocsSource

/** A Markdown link of a use case. [path] is relative to the folder of the sources, [element] is what follows `#`. */
internal class ModelLink(val label: String, val path: String, val element: String?)

/**
 * A use case file (spec:flows/dossier#dos-r2). The texts are as written; [problems] say what the form lacks. A link to an address is
 * for the reader, unless it is the one of a [known] source.
 */
internal class UseCase(val source: DocsSource, paths: Paths, known: (String) -> Boolean) {
    val title: String
    val actor: String?
    val goal: String?
    val outcomes: List<String>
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
        outcomes = fields["outcomes"].orEmpty().filter { it.isNotEmpty() }
        links = fields["model"].orEmpty().flatMap { text -> LINK.findAll(text).map { it.groupValues[1] to it.groupValues[2] } }
            .filter { (_, href) -> "://" !in href || known(paths.resolve(source.path, href.substringBefore('#'))) }
            .map { (label, href) -> ModelLink(label.trim('`'), paths.resolve(source.path, href.substringBefore('#')), href.substringAfter('#', "").ifEmpty { null }) }
        problems = listOfNotNull(
            if (heading == null) "it has no title" else null,
            if (actor == null) "it has no actor" else null,
            if (goal == null) "it has no goal" else null,
            if (outcomes.isEmpty()) "it has no outcomes" else null,
            if (links.isEmpty()) "it has no link to a model" else null,
            if (other || fields.keys.any { it !in FIELDS }) "it has text outside title, actor, goal, outcomes and model, which is not shown" else null,
        )
    }

    private fun List<String>.joined(): String? = filter { it.isNotEmpty() }.joinToString(", ").ifEmpty { null }

    private companion object {
        val FIELDS = setOf("actor", "goal", "outcomes", "model")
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
