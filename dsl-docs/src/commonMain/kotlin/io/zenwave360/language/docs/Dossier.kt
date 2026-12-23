package io.zenwave360.language.docs

/**
 * One source of a dossier and what to show of it. [source] is a ZDL or a ZFL. [blocks] are the ids of its blocks, in the order
 * to show them (see [DslDocs.dossierBlocks]): null shows every block in the usual order, an empty list only the title and the
 * description. The same source may be in several entries, for example to put its glossary at the end of the document.
 *
 * Experimental, see [DslDocs.dossier].
 */
data class DossierEntry(
    val source: DocsSource,
    val blocks: List<String>? = null,
)

/**
 * A section that a source can bring to a dossier. [id] is stable, [title] is its heading, and [hasContent] is false when the
 * model has nothing for it.
 *
 * Experimental, see [DslDocs.dossier].
 */
data class DossierBlock(
    val id: String,
    val title: String,
    val hasContent: Boolean,
)

/**
 * The Markdown of a dossier, and the [problems] found in the models and in the selection, each as `<path>: <problem>`. The
 * [content] does not mention them, so a caller must show them: a model with a syntax error may be incomplete in the page.
 *
 * Experimental, see [DslDocs.dossier].
 */
data class Dossier(
    val content: String,
    val problems: List<String>,
)
