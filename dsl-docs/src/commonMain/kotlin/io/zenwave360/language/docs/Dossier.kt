package io.zenwave360.language.docs

import kotlinx.serialization.Serializable

// The dossier (spec:flows/dossier) is experimental: these types may change without notice. All of them can be written as JSON.

/** A repository the sources come from (spec:flows/dossier#dos-r13). A dossier with any [uncommitted] change is a draft. */
@Serializable
data class DossierVersion(
    val repository: String,
    val tag: String? = null,
    val commit: String? = null,
    val uncommitted: Boolean = false,
)

/**
 * An older version of the sources, to tell what changed since then (spec:flows/dossier#dos-r14). [label] is the tag or the commit, and
 * is printed as written. [sources] have the same paths as the present ones: a file that did not exist then is not here, and one deleted
 * since then is only here. Of them only the use cases, the event models, the flows and the models are read. [missing] are the paths of
 * the files whose older version is not known, as when their repository has no such tag: they are not compared, even when [sources] has them.
 */
@Serializable
data class DossierSince(val label: String, val sources: List<DocsSource>, val missing: List<String> = emptyList())

/** What the annex of an exported dossier has, of the elements that the dossier reaches (spec:flows/dossier#dos-r37). */
@Serializable
data class DossierDesign(val aggregates: Boolean = true, val commands: Boolean = false, val events: Boolean = false, val apis: Boolean = false)

/**
 * Everything a dossier needs: nothing is read from the filesystem or git.
 *
 * [sources] are the use cases, event models, flows, models, ADRs and `GLOSSARY.md`, in the order to show them, and for an iteration its
 * file and its verification contract. [from] is the path of the iteration: the dossier has its use cases, in its order, and what they
 * reach. Without it, or when it is no iteration, the dossier is of the whole project and has all the sources (spec:flows/dossier#dos-r35).
 *
 * The paths are relative to one folder, also the ones of other repositories, because the links between them are resolved from these
 * paths, and the links of the document are from that folder. They are as on disk, not encoded, or the address of a file that is not
 * there, such as `https://…`. [base] is where that folder is, as a path from the root of the disk or of the workspace: with it a link
 * that leaves the folder and comes back, `../flows/buy.zfl` inside `flows`, finds `buy.zfl`. [root] is where the repository is, a path as
 * [base]: with both, the document names each file by its path from there (spec:flows/dossier#dos-r32). Without them, by its path from the
 * folder of the dossier.
 *
 * [title] defaults to what the titles of the models share. [date] is printed only when given, so the output never depends on the clock.
 * With [since] the document says what changed. With [design] it has the annex.
 */
@Serializable
data class DossierInput(
    val sources: List<DocsSource>,
    val from: String? = null,
    val title: String? = null,
    val date: String? = null,
    val versions: List<DossierVersion> = emptyList(),
    val base: String? = null,
    val since: DossierSince? = null,
    val root: String? = null,
    val design: DossierDesign? = null,
)

@Serializable
enum class DossierSeverity { ERROR, WARNING }

@Serializable
enum class DossierProblemKind {
    /** The parser or the validator of a model says it. */
    MODEL,

    /** A source, or an element of it, cannot be read or written at all. */
    UNREADABLE,

    /** The same path twice, a kind of file a dossier does not read, or files without the version to compare with. */
    SOURCE,

    /** What the form of a use case lacks. */
    USE_CASE,

    /** A link of a use case that finds nothing, or several elements. */
    LINK,

    /** A system or a command of a flow without its ZDL. */
    FLOW,

    /** Commands of the API that no use case reaches, in a service where one does, and event models that no use case links to. */
    UNREACHED,
}

/** Something wrong in the file [source]. The [message] is for a person and does not name it. */
@Serializable
data class DossierProblem(
    val severity: DossierSeverity,
    val kind: DossierProblemKind,
    val message: String,
    val source: String? = null,
)

/** The Markdown of a dossier, and the [problems] found in the sources. The [content] does not mention them, so a caller must show them. */
@Serializable
data class Dossier(
    val content: String,
    val problems: List<DossierProblem>,
)
