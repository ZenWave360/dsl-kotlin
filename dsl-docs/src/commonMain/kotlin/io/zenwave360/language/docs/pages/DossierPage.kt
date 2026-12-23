package io.zenwave360.language.docs.pages

import io.zenwave360.language.docs.DocsSource
import io.zenwave360.language.docs.Dossier
import io.zenwave360.language.docs.DossierBlock
import io.zenwave360.language.docs.DossierEntry
import io.zenwave360.language.docs.SourceKind
import io.zenwave360.language.docs.internal.Anchors
import io.zenwave360.language.docs.internal.Markdown
import io.zenwave360.language.docs.internal.PageText
import io.zenwave360.language.docs.internal.string
import io.zenwave360.language.zdl.view.ZdlDomain

/** One document made of chosen blocks of several ZDL and ZFL sources: `#` the document, `##` an entry, `###` a block. */
internal object DossierPage {

    private const val TITLE = "Documentation"

    /** A source with its blocks, whatever its kind. [name] and [description] are ready to write. */
    private class Model(
        val kind: SourceKind,
        val name: String,
        val description: String,
        val problems: List<String>,
        val blocks: List<ModelBlock>,
    )

    private class ModelBlock(val id: String, val title: String, val render: (Anchors) -> String)

    /**
     * An entry on the page. [scopes] are where its links look for their heading: the entry itself, then the other entries of the
     * same source, never those of another source. [strict] is true when the caller chose the blocks, so an empty one is a problem.
     */
    private class Part(val path: String, val model: Model, val blocks: List<ModelBlock>, val scopes: List<String>, val strict: Boolean, val problems: MutableList<String>)

    fun render(title: String?, entries: List<DossierEntry>): Dossier {
        val models = entries.map { it.source }.distinct().associateWith { model(it) }
        val reported = mutableSetOf<DocsSource>()
        val problems = entries.map { mutableListOf<String>() }
        val parts = entries.mapIndexedNotNull { i, entry ->
            val source = entry.source
            val model = models.getValue(source)
            if (model == null) {
                problems[i] += "${source.path}: a dossier takes ZDL and ZFL sources, not ${source.kind}"
                return@mapIndexedNotNull null
            }
            if (reported.add(source)) problems[i] += model.problems.map { "${source.path}: $it" }
            val scopes = listOf(i) + entries.indices.filter { it != i && entries[it].source == source }
            Part(source.path, model, select(source.path, model, entry.blocks, problems[i]), scopes.map { "$it/" }, entry.blocks != null, problems[i])
        }
        // First pass collects the headings and the problems, second pass links to the headings.
        val first = Anchors()
        build(title, parts, first) { part, problem -> part.problems += "${part.path}: $problem" }
        return Dossier(build(title, parts, first.resolve()) { _, _ -> }, problems.flatten())
    }

    fun blocks(source: DocsSource): List<DossierBlock> = model(source)?.blocks.orEmpty().map { block ->
        val hasContent = try {
            block.render(Anchors()).isNotEmpty()
        } catch (e: Exception) {
            false
        }
        DossierBlock(block.id, block.title, hasContent)
    }

    private fun build(title: String?, parts: List<Part>, anchors: Anchors, report: (Part, String) -> Unit): String = buildString {
        append(anchors.heading(1, Markdown.safeHeading(title).ifEmpty { TITLE }))
        // Before the entries, so its heading is numbered in page order, as Markdown viewers number it.
        append(anchors.toc())
        if (parts.isEmpty()) append("This document has no entries.\n")
        for (part in parts) {
            append(anchors.heading(2, part.model.name))
            append(part.model.description)
            for (block in part.blocks) {
                val text = try {
                    anchors.section(part.scopes, 1, block.render)
                } catch (e: Exception) {
                    report(part, "cannot render the block '${block.id}': ${reason(e)}")
                    continue
                }
                if (text.isEmpty() && part.strict) report(part, "the block '${block.id}' has nothing to show")
                append(text)
            }
        }
    }.trimEnd() + "\n"

    /** The chosen blocks in the order given, without the unknown and the repeated ones, which go to [problems]. */
    private fun select(path: String, model: Model, ids: List<String>?, problems: MutableList<String>): List<ModelBlock> {
        if (ids == null) return model.blocks
        val chosen = linkedMapOf<String, ModelBlock>()
        for (id in ids) {
            val block = model.blocks.firstOrNull { it.id == id }
            when {
                block == null -> problems += "$path: unknown block '$id', the blocks of a ${model.kind} are ${model.blocks.joinToString(", ") { it.id }}"
                id in chosen -> problems += "$path: the block '$id' is repeated, only the first one is shown"
                else -> chosen[id] = block
            }
        }
        return chosen.values.toList()
    }

    /** Null for a source that is not a ZDL or a ZFL. */
    private fun model(source: DocsSource): Model? = when (source.kind) {
        SourceKind.ZDL -> zdl(source)
        SourceKind.ZFL -> zfl(source)
        else -> null
    }

    private fun zdl(source: DocsSource): Model {
        val document = ZdlDocument(source)
        // Read when a block is rendered, so a model it cannot read is a problem of the block.
        val domain by lazy { ZdlDomain(document.model) }
        return Model(
            SourceKind.ZDL,
            name(document.title, source),
            document.model.string("javadoc")?.let { PageText.DOSSIER.javadoc(it) + "\n\n" }.orEmpty(),
            document.problems,
            ModuleContent.BLOCKS.map { block ->
                ModelBlock(block.id, block.title) { anchors -> block.render(ModuleContent(domain, anchors, page = PageText.DOSSIER, apis = document.apis)) }
            },
        )
    }

    private fun zfl(source: DocsSource): Model {
        val document = FlowDocument(source)
        val content = document.rendered
        val flow = content?.flow
        val others = content?.semantic?.flows.orEmpty().drop(1).map { it.name }
        return Model(
            SourceKind.ZFL,
            name(flow?.name, source),
            FlowContent.description(flow, flow?.name.orEmpty(), PageText.DOSSIER),
            document.syntaxProblems + listOfNotNull(
                document.failure,
                if (others.isEmpty()) null else "only the first flow, ${flow?.name}, is shown; the file also has ${others.joinToString(", ")}",
            ),
            FlowContent.BLOCKS.map { block ->
                ModelBlock(block.id, block.title) { anchors -> content?.let { block.render(FlowContent(it, anchors, page = PageText.DOSSIER)) }.orEmpty() }
            },
        )
    }

    private fun name(title: String?, source: DocsSource): String =
        Markdown.safeHeading(title).ifEmpty { Markdown.safeHeading(source.path) }.ifEmpty { source.kind.name }

    private fun reason(e: Exception): String = e.message?.lineSequence()?.firstOrNull() ?: e::class.simpleName.orEmpty()
}
