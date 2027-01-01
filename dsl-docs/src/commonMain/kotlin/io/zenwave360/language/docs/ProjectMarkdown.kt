package io.zenwave360.language.docs

import io.zenwave360.language.docs.dossier.LINK
import io.zenwave360.language.docs.dossier.MarkdownSections
import io.zenwave360.language.docs.dossier.Paths
import io.zenwave360.language.docs.dossier.UseCase
import io.zenwave360.language.docs.dossier.markdownText

/** What is written after `approved:` or `released:`: a [date], or neither it nor a no when nobody has decided. */
class Decision(val date: String?, val isNo: Boolean)

/** What the Markdown files of a project say, for a host that lists them. Nothing is computed from it (spec:flows/project-spec#ps-r15). */
object ProjectMarkdown {
    private val DATE = Regex("^\\d{4}-\\d{2}-\\d{2}(?!\\d)")
    private val NO = Regex("^no(?![A-Za-z0-9])", RegexOption.IGNORE_CASE)
    private val RESULT = Regex("^(?:[-*+] )?\\*\\*result:?\\*\\*:?(.*)$", RegexOption.IGNORE_CASE)
    private const val USE_CASES = "use cases"

    /**
     * The links of an iteration that may be its use cases, as they are written and in their order: those of its section `## Use cases`, or
     * all of them without it (spec:flows/project-spec#ps-r13). The host keeps the ones that are use cases of the project.
     */
    fun linksOfIteration(text: String): List<String> {
        val document = MarkdownSections(text)
        val section = document.sections.filter { it.heading.equals(USE_CASES, ignoreCase = true) }
        val lines = if (section.isEmpty()) document.top + document.sections.flatMap { it.lines } else section.flatMap { it.lines }
        return lines.flatMap { line -> LINK.findAll(line).map { it.groupValues[2].substringBefore('#') } }.filter { it.isNotEmpty() }.distinct()
    }

    /** The approval of a contract; null without its line, or with something else in it. */
    fun approvalOf(contract: String): Decision? = decision(contract, "approved")?.takeIf { !it.isNo }

    /** The decision about a report; null without its line, or with something else in it. */
    fun releaseOf(report: String): Decision? = decision(report, "released")

    /** The line `**Result:**` of a report, before its first `##`. */
    fun resultOf(report: String): String? = MarkdownSections(report).top.firstNotNullOfOrNull { RESULT.matchEntire(it) }?.groupValues?.get(1)?.trim()?.ifEmpty { null }

    /** The `Actor:` of a use case, as it is written. */
    fun actorOf(useCase: String): String? = UseCase(DocsSource(SourceKind.USE_CASE, "use-case.md", useCase), Paths("")) { false }.actor

    private fun decision(text: String, field: String): Decision? {
        val value = markdownText(text).firstOrNull { it.startsWith("$field:", ignoreCase = true) }?.drop(field.length + 1)?.trim() ?: return null
        val date = DATE.find(value)?.value
        return when {
            value.isEmpty() || date != null -> Decision(date, false)
            NO.containsMatchIn(value) -> Decision(null, true)
            else -> null
        }
    }
}
