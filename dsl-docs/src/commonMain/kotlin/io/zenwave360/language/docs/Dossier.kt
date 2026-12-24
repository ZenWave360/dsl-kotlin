package io.zenwave360.language.docs

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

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
 * Everything a dossier needs: nothing is read from the filesystem or git.
 *
 * [sources] are the use cases, flows, models, ADRs and `GLOSSARY.md`, in the order to offer them. Their paths are relative to one
 * folder, also the ones of other repositories, because the links between them are resolved from these paths. [title] defaults to
 * what the titles of the models share. [date] is printed only when given, so the output never depends on the clock.
 */
@Serializable
data class DossierInput(
    val sources: List<DocsSource>,
    val selection: DossierSelection = DossierSelection(),
    val title: String? = null,
    val date: String? = null,
    val versions: List<DossierVersion> = emptyList(),
)

/**
 * What a `*.dossier.json` file holds (spec:flows/dossier#dos-r17): the [preset], the [files] added by hand, and in [items] every
 * element with its check, in order. Null [items] take the ones of the preset. An element that is not in [items] is new.
 */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
data class DossierSelection(
    @EncodeDefault val preset: DossierPreset = DossierPreset.STAKEHOLDERS,
    val files: List<String> = emptyList(),
    val items: List<DossierItem>? = null,
    @EncodeDefault val version: Int = VERSION,
) {
    fun toJson(): String = JSON.encodeToString(serializer(), this) + "\n"

    companion object {
        private const val VERSION = 1
        private val JSON = Json { prettyPrint = true; ignoreUnknownKeys = true }

        /** Reads what [toJson] writes. An [IllegalArgumentException] says why a text is not a dossier. */
        fun fromJson(text: String): DossierSelection {
            val selection = JSON.decodeFromString(serializer(), text)
            require(selection.version == VERSION) { "a dossier file of version ${selection.version}, this one reads version $VERSION" }
            return selection
        }
    }
}

/** One saved element. [full] is only for a blueprint: elements added to its model later are included. */
@Serializable
data class DossierItem(
    val id: String,
    val checked: Boolean,
    val full: Boolean = false,
    val items: List<DossierItem> = emptyList(),
)

@Serializable
enum class DossierNodeKind { PART, USE_CASE, FLOW, BLUEPRINT, GROUP, BLOCK, COMMAND, AGGREGATE, EVENT, RULE, ADR, TERM }

/**
 * An element of the outline, with its [children] in the order of the document. [id] is stable, and [title] is the exact name in the
 * model. It is shown when it and everything above it are [checked]. [usedBy] are the ids of the use cases that reach it. [new] is
 * true when the saved selection does not know it.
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
)

/** The tree a person chooses from, and what is wrong in the sources and in the selection, each as `<path>: <problem>`. */
@Serializable
data class DossierOutline(
    val parts: List<DossierNode>,
    val problems: List<String>,
) {
    /** The items to save for this outline: the elements that are new now are known from then on. */
    fun items(): List<DossierItem> {
        fun item(node: DossierNode): DossierItem = DossierItem(node.id, node.checked, node.full, node.children.map(::item))
        return parts.map(::item)
    }
}

/**
 * The Markdown of a dossier, and the [problems] found in the sources and in the selection, each as `<path>: <problem>`. The
 * [content] does not mention them, so a caller must show them.
 */
@Serializable
data class Dossier(
    val content: String,
    val problems: List<String>,
)
