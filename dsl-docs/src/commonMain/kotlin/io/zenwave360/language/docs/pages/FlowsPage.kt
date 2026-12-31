package io.zenwave360.language.docs.pages

import io.zenwave360.language.docs.DocsFile
import io.zenwave360.language.docs.DocsSource
import io.zenwave360.language.docs.internal.Anchors
import io.zenwave360.language.docs.internal.Markdown
import io.zenwave360.language.docs.internal.PageText
import io.zenwave360.language.eventflow.view.MermaidDiagramsView
import io.zenwave360.language.eventflow.view.MermaidSequenceDiagram
import io.zenwave360.language.zfl.semantic.ZflFlow

/**
 * `flows.md` is the index of the event flows, one row per ZFL file. Each flow has its own page,
 * `flows/<slug>.md`: the happy path first, the flowchart, outcomes and systems, then every other
 * path as a separate sequence diagram.
 */
internal object FlowsPage {

    /** A flow for other pages: [path] is its page relative to the output folder, [paths] its number of sequence diagrams. */
    class FlowSummary(val source: DocsSource, val name: String, val path: String, val happy: MermaidSequenceDiagram?, val paths: Int)

    const val PATH = "flows.md"
    const val TITLE = "Event flows"
    const val DIR = "flows"

    /** A flow that rendered: its page and the row for the index. */
    private class Rendered(val document: FlowDocument, val content: FlowDocument.Rendered, val slug: String) {
        val source: DocsSource get() = document.source
        val flow: ZflFlow? get() = content.flow
        val view: MermaidDiagramsView get() = content.view
        val problems: List<String> get() = document.syntaxProblems
    }

    /** The index and one page per flow. [context] is null when there are no ZDL files, so no module links. */
    fun render(sources: List<DocsSource>, context: ArchitectureContext?, problems: MutableList<String>): List<DocsFile> {
        val (rendered, failed) = prepare(sources, problems)
        val files = mutableListOf(DocsFile(PATH, index(sources, rendered, failed)))
        for (r in rendered) files += DocsFile("$DIR/${r.slug}.md", page(r, context))
        return files
    }

    /** The flows that render, with their page and happy path, for the Sequence diagrams of `architecture.md`. */
    fun summaries(sources: List<DocsSource>): List<FlowSummary> = prepare(sources, mutableListOf()).first.map { r ->
        FlowSummary(r.source, r.view.flowName.ifBlank { r.source.path }, "$DIR/${r.slug}.md", r.view.sequences.firstOrNull { it.happy }, r.view.sequences.size)
    }

    private fun prepare(sources: List<DocsSource>, problems: MutableList<String>): Pair<List<Rendered>, List<Pair<DocsSource, List<String>>>> {
        val failed = mutableListOf<Pair<DocsSource, List<String>>>()
        val rendered = mutableListOf<Rendered>()
        val slugs = mutableSetOf<String>()
        for (source in sources) {
            val document = FlowDocument(source)
            problems += document.syntaxProblems.map { "${source.path}: $it" }
            val content = document.rendered
            if (content == null) {
                problems += "${source.path}: ${document.failure}"
                failed += source to (document.syntaxProblems + document.failure.orEmpty())
                continue
            }
            val base = kebab(content.view.flowName.ifBlank { source.path.substringAfterLast('/').substringBeforeLast('.') })
            var slug = base
            var n = 2
            while (!slugs.add(slug)) slug = "$base-${n++}"
            rendered += Rendered(document, content, slug)
        }
        return rendered to failed
    }

    // ---- index ------------------------------------------------------------------------------

    private fun index(sources: List<DocsSource>, rendered: List<Rendered>, failed: List<Pair<DocsSource, List<String>>>): String = buildString {
        append(Markdown.header(sources))
        append("# ").append(TITLE).append("\n\n")
        if (rendered.isNotEmpty()) {
            append("One page per flow, with its happy path, flowchart and every alternative path as a sequence diagram.\n\n")
            val rows = rendered.map { r ->
                listOf(
                    "[${Markdown.inline(r.view.flowName.ifBlank { r.source.path })}]($DIR/${r.slug}.md)",
                    r.flow?.starts?.joinToString(", ") { Markdown.code(it.name) },
                    r.content.outcomes.joinToString(", ") { Markdown.code(it) },
                    r.view.sequences.size.toString(),
                    Markdown.code(r.source.path),
                )
            }
            append(Markdown.table(listOf("Flow", "Starts", "End outcomes", "Paths", "Source"), rows)).append('\n')
        }
        for (r in rendered.filter { it.problems.isNotEmpty() }) {
            append("## ").append(Markdown.code(r.source.path)).append("\n\n")
            append(Markdown.problems(r.problems))
        }
        for ((source, list) in failed) {
            append("## ").append(Markdown.code(source.path)).append("\n\n")
            append(Markdown.problems(list))
        }
    }

    // ---- flow page --------------------------------------------------------------------------

    private fun page(r: Rendered, context: ArchitectureContext?): String {
        val first = Anchors()
        build(r, context, first)
        return build(r, context, first.resolve())
    }

    private fun build(r: Rendered, context: ArchitectureContext?, anchors: Anchors): String = buildString {
        append(Markdown.header(listOf(r.source)))
        append("# ").append(Markdown.inline(r.view.flowName.ifBlank { r.source.path })).append("\n\n")
        append(FlowContent.description(r.flow, r.view.flowName, PageText.GENERATED))
        append("Source: ").append(Markdown.code(r.source.path)).append("\n\n")
        append(Markdown.problems(r.problems))
        append("Back to the [event flows](../$PATH).\n\n")
        append(anchors.toc())
        val content = FlowContent(r.content, anchors, context)
        append(content.happyPath() + content.flowchart() + content.outcomes() + content.systems() + content.rules() + content.alternativePaths())
    }

    /** `PlaceOrderFlow` becomes `place-order-flow`. */
    internal fun kebab(name: String): String =
        name.replace(Regex("([a-z0-9])([A-Z])"), "$1-$2").replace(Regex("([A-Z]+)([A-Z][a-z])"), "$1-$2")
            .lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "flow" }
}
