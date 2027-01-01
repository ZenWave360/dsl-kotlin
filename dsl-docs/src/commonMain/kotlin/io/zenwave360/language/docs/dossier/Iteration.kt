package io.zenwave360.language.docs.dossier

import io.zenwave360.language.docs.DocsSource

/** A use case of an iteration. [outcomes] are the ones that are in, by their place from 1; empty is all of them. */
internal class IterationUseCase(val label: String, val path: String, val outcomes: List<Int>)

/** `iteration.md` of zenwave-sdd: what a group of use cases is for, which they are and what is left out (spec:flows/dossier#dos-r30). */
internal class Iteration(val source: DocsSource, paths: Paths) {
    val title: String
    val goal: String?
    val useCases: List<IterationUseCase>
    val leftOut: List<String>

    init {
        val document = MarkdownSections(source.content)
        title = document.title ?: source.path.split('/').dropLast(1).lastOrNull() ?: source.path
        goal = document.top.firstNotNullOfOrNull { FIELD.matchEntire(it)?.takeIf { field -> field.groupValues[1].equals("goal", ignoreCase = true) } }?.groupValues?.get(2)?.trim()?.ifEmpty { null }
        useCases = document.section("use cases").mapNotNull { line ->
            val link = LINK.find(line) ?: return@mapNotNull null
            val href = link.groupValues[2]
            if (!href.substringBefore('#').endsWith(".md", ignoreCase = true)) return@mapNotNull null
            val outcomes = OUTCOMES.find(line.substring(link.range.last + 1))?.let { NUMBER.findAll(it.groupValues[1]).map { n -> n.value.toInt() }.toList() }.orEmpty()
            IterationUseCase(link.groupValues[1], paths.resolve(source.path, href.substringBefore('#')), outcomes)
        }.distinctBy { it.path }
        leftOut = document.section("left out").map(::withoutBullet)
    }

    private companion object {
        val OUTCOMES = Regex("\\boutcomes?\\b:?\\s*(\\d[\\d,\\s]*(?:and\\s+\\d+)?)", RegexOption.IGNORE_CASE)
        val NUMBER = Regex("\\d{1,4}")
    }
}

/** A guarantee of a verification contract. [fields] are the ones after its text, with the name its author gave them. */
internal class Guarantee(val id: String, val title: String, val slug: String, val text: String, val fields: List<Pair<String, String>>) {
    fun field(name: String): String? = fields.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second
}

/** `verification-contract.md` of an iteration: what must be demonstrated before release, and when it was [approved]. */
internal class VerificationContract(val source: DocsSource) {
    val approved: String?
    val guarantees: List<Guarantee>

    init {
        val document = MarkdownSections(source.content)
        approved = document.top.firstOrNull { it.startsWith("approved:", ignoreCase = true) }?.substringAfter(':')?.trim()?.ifEmpty { null }
        guarantees = document.sections.filter { NAME.containsMatchIn(it.heading) }.map { section ->
            val fields = section.lines.mapNotNull { line -> FIELD.matchEntire(line)?.let { it.groupValues[1].trim() to it.groupValues[2].trim() } }
            val text = section.lines.filter { FIELD.matchEntire(it) == null }.joinToString(" ") { it.replace(LEAD, "") }
            Guarantee(source.path + "#" + section.heading.substringBefore(' '), section.heading, section.slug, text, fields)
        }.distinctBy { it.id }
    }

    private companion object {
        val NAME = Regex("^G\\d+\\b")
        val LEAD = Regex("^\\*\\*Guarantee\\.?:?\\*\\*:?\\s*")
    }
}

private val FIELD = Regex("^[-*] \\*\\*([^*:]+):?\\*\\*:?(.*)$")
private val BULLET = Regex("^(?:[-*+]|\\d+[.)]) +")
internal val LINK = Regex("\\[([^\\]]*)\\]\\(([^)\\s]*)\\)")

private fun withoutBullet(line: String): String = line.replace(BULLET, "")

/** A Markdown file by its `##` headings. Each line is a whole paragraph or item of a list. */
internal class MarkdownSections(text: String) {
    class Section(val heading: String, val slug: String, val lines: List<String>)

    val title: String?
    /** What is before the first `##`. */
    val top: List<String>
    val sections: List<Section>

    init {
        val groups = mutableListOf<Pair<String, MutableList<String>>>("" to mutableListOf())
        var heading: String? = null
        var open = false
        for (line in markdownText(text)) {
            val lines = groups.last().second
            when {
                line.isBlank() -> open = false
                line.startsWith("# ") -> { if (heading == null) heading = line.drop(2).trim(); open = false }
                line.startsWith("## ") -> { groups += line.drop(3).trim() to mutableListOf(); open = false }
                open && BULLET.find(line) == null -> lines[lines.lastIndex] = lines.last() + " " + line.trim()
                else -> { lines += line.trim(); open = true }
            }
        }
        title = heading
        top = groups.first().second
        val slugs = io.zenwave360.language.docs.internal.Anchors.slugs(listOf(heading.orEmpty()) + groups.drop(1).map { it.first })
        sections = groups.drop(1).mapIndexed { i, (name, lines) -> Section(name, slugs[i + 1], lines) }
    }

    fun section(name: String): List<String> = sections.firstOrNull { it.heading.equals(name, ignoreCase = true) }?.lines.orEmpty()
}
