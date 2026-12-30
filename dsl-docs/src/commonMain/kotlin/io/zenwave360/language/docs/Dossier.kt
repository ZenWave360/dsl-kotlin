package io.zenwave360.language.docs

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

// The dossier (spec:flows/dossier) is experimental: these types may change without notice. All of them can be written as JSON.

/** The order and the first checks of a dossier, for one kind of reader (spec:flows/dossier#dos-r8). */
@Serializable
enum class DossierPreset(val title: String) {
    @SerialName("stakeholders")
    STAKEHOLDERS("Stakeholders"),

    @SerialName("architects")
    ARCHITECTS("Architects"),
}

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
 * since then is only here. Of them only the use cases, the flows and the models are read. [missing] are the paths of the files whose
 * older version is not known, as when their repository has no such tag: they are not compared, even when [sources] has them.
 */
@Serializable
data class DossierSince(val label: String, val sources: List<DocsSource>, val missing: List<String> = emptyList())

/**
 * Everything a dossier needs: nothing is read from the filesystem or git.
 *
 * [sources] are the use cases, event models, flows, models, ADRs and `GLOSSARY.md`, in the order to offer them. Their paths are relative to one
 * folder, also the ones of other repositories, because the links between them are resolved from these paths. They are also the ids of
 * the elements in a saved selection, so that folder must be the same every time a dossier file is opened: fix one per file, such as
 * its own folder, whatever the workspace is. They are as on disk, not encoded, or the address of a file that is not there, such as
 * `https://…`. [base] is where that folder is, as a path from the root of the disk or of the workspace: with it a link that leaves the
 * folder and comes back, `../flows/buy.zfl` inside `flows`, finds `buy.zfl`. [title] defaults to what the titles of the models share. [date] is printed only when given, so the output never depends on the clock. With [since] the document says what changed.
 * It is not part of the selection, and has nothing to do with [base]. [root] is where the repository is, a path as [base]: with both, the
 * document names each file by its path from there (spec:flows/dossier#dos-r32). Without them, by its path from the folder of the dossier.
 */
@Serializable
data class DossierInput(
    val sources: List<DocsSource>,
    val selection: DossierSelection = DossierSelection(),
    val title: String? = null,
    val date: String? = null,
    val versions: List<DossierVersion> = emptyList(),
    val base: String? = null,
    val since: DossierSince? = null,
    val root: String? = null,
)

/** One change of a selection, what [DslDocs.dossierCheck], [DslDocs.dossierFull] and [DslDocs.dossierPreset] do. */
@Serializable
sealed interface DossierAction {
    @Serializable
    @SerialName("check")
    data class Check(val id: String, val checked: Boolean) : DossierAction

    @Serializable
    @SerialName("full")
    data class Full(val id: String, val full: Boolean) : DossierAction

    @Serializable
    @SerialName("preset")
    data class Preset(val preset: DossierPreset) : DossierAction
}

/** What [DslDocs.dossierRequest] gives: the [selection] after the action, its [outline] and, when asked for, the [document]. */
@Serializable
data class DossierResult(
    val selection: DossierSelection,
    val outline: DossierOutline,
    val document: Dossier? = null,
)

/**
 * What a `*.dossier.json` file holds (spec:flows/dossier#dos-r17): the [preset], the [files] added by hand, and in [items] every
 * element with its check, in order. Null [items] take the ones of the preset. An element that is not in [items] is new.
 *
 * The [items] are the tree of [DossierOutline.parts], each node with only its `id`, `checked`, `full`, `new`, `byHand`, `stale` and, as
 * `items`, its `children`: a client that has the outline as JSON can write them, in another order too. Without `new` they are the items
 * to save in the file, where nothing is new any more, see [saved]. [ordered] says that the parts are in an order made by hand, which
 * another preset keeps; a client only passes it on. [from] is the file the dossier was made from: an iteration gives the use cases, in
 * its order; a project, that every source is of it; and any other file only says it (spec:flows/dossier#dos-r30).
 */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
data class DossierSelection(
    @EncodeDefault val preset: DossierPreset = DossierPreset.STAKEHOLDERS,
    val files: List<String> = emptyList(),
    val items: List<DossierItem>? = null,
    @EncodeDefault val version: Int = VERSION,
    val ordered: Boolean = false,
    val from: String? = null,
) {
    /** The selection to save in the file: the user has seen what is new. */
    fun saved(): DossierSelection {
        fun seen(item: DossierItem): DossierItem = item.copy(new = false, items = item.items.map(::seen))
        return copy(items = items?.map(::seen))
    }

    fun toJson(): String = JSON.encodeToString(serializer(), this) + "\n"

    companion object {
        private const val VERSION = 1
        private val JSON = Json { prettyPrint = true; ignoreUnknownKeys = true }

        /** Reads what [toJson] writes. An [IllegalArgumentException] says why a text is not a dossier. */
        fun fromJson(text: String): DossierSelection {
            val file = JSON.parseToJsonElement(text)
            require(file is JsonObject) { "a dossier file is a JSON object" }
            // Before anything else: another version may have another form.
            val version = file["version"]?.let { requireNotNull(it.jsonPrimitive.intOrNull) { "the version of a dossier file is a number" } } ?: VERSION
            require(version == VERSION) { "a dossier file of version $version, this one reads version $VERSION" }
            return JSON.decodeFromJsonElement(serializer(), file)
        }
    }
}

/**
 * One element of a selection. [full] is only for a blueprint: elements added to its model later are included.
 *
 * The others are marks that the operations of [DslDocs] write and a client passes on. [new]: nobody has acted on it, nor on something
 * above it, nor saved the selection since its model has it. [byHand]: someone set its check, so another preset keeps it. [stale]: the
 * use cases or the preset changed while its source was absent, so when it is back what is not [byHand] is as the preset has it.
 */
@Serializable
data class DossierItem(
    val id: String,
    val checked: Boolean,
    val full: Boolean = false,
    val items: List<DossierItem> = emptyList(),
    val new: Boolean = false,
    val byHand: Boolean = false,
    val stale: Boolean = false,
)

@Serializable
enum class DossierNodeKind {
    PART, USE_CASE, FLOW, BLUEPRINT, GROUP, BLOCK, COMMAND, AGGREGATE, EVENT, RULE, ADR, TERM,

    /** An entity that no aggregate has. */
    ENTITY,

    /** A diagram of an event model, inside each use case that links to it. */
    EVENT_MODEL,

    /** What the verification contract of an iteration asks to demonstrate. */
    GUARANTEE,

    /** A saved element that the sources do not have now. It keeps its place and its check, for when its source is back. */
    MISSING,
}

/** How an element is compared with [DossierInput.since] (spec:flows/dossier#dos-r15). No element of an outline is [REMOVED]. */
@Serializable
enum class DossierChange { NEW, CHANGED, REMOVED }

/**
 * An element of the outline, with its [children] in the order of the document. [id] is stable, and starts with the path of the source
 * of the element, see [DossierInput]. [title] is the exact name in the model. It is shown when it and everything above it are [checked]. [usedBy] are the ids of the use cases that reach it. [new],
 * [byHand] and [stale] are the marks of its [DossierItem]. [change] is what it is since [DossierInput.since], null when it is the same,
 * when it is not a use case, a flow, a blueprint or an element of one, or when nothing is compared.
 */
@Serializable
data class DossierNode(
    val id: String,
    val kind: DossierNodeKind,
    val title: String,
    val checked: Boolean,
    val new: Boolean = false,
    val full: Boolean = false,
    val usedBy: List<String> = emptyList(),
    val children: List<DossierNode> = emptyList(),
    val byHand: Boolean = false,
    val stale: Boolean = false,
    val change: DossierChange? = null,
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

    /** A checked element that no longer exists. */
    VANISHED,

    /** Commands of the API that no use case reaches, in a service where one does. */
    UNREACHED,
}

/** Something wrong in the file [source], or in the element [item] of the selection. The [message] is for a person and has neither. */
@Serializable
data class DossierProblem(
    val severity: DossierSeverity,
    val kind: DossierProblemKind,
    val message: String,
    val source: String? = null,
    val item: String? = null,
)

/** The tree a person chooses from, and what is wrong in the sources and in the selection. */
@Serializable
data class DossierOutline(
    val parts: List<DossierNode>,
    val problems: List<DossierProblem>,
) {
    /** The items to save for this outline: the elements that are new now are known from then on. */
    fun items(): List<DossierItem> = DossierSelection(items = marked()).saved().items!!

    /** The items with what is still new. */
    internal fun marked(): List<DossierItem> {
        fun item(node: DossierNode): DossierItem = DossierItem(node.id, node.checked, node.full, node.children.map(::item), node.new, node.byHand, node.stale)
        return parts.map(::item)
    }
}

/**
 * The Markdown of a dossier, and the [problems] found in the sources and in the selection. The [content] does not mention them, so a
 * caller must show them.
 */
@Serializable
data class Dossier(
    val content: String,
    val problems: List<DossierProblem>,
)
