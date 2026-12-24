package io.zenwave360.language.docs

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** The order and the first set of checks of a dossier, for one kind of reader (spec:flows/dossier#dos-r8). [id] is what the file saves. */
enum class DossierPreset(val id: String, val title: String) {
    STAKEHOLDERS("stakeholders", "Stakeholders"),
    ARCHITECTS("architects", "Architects"),
}

/**
 * Where the sources of a dossier come from (spec:flows/dossier#dos-r13). A dossier with any [uncommitted] version is a draft.
 */
data class DossierVersion(
    val repository: String,
    val tag: String? = null,
    val commit: String? = null,
    val uncommitted: Boolean = false,
)

/**
 * Everything a dossier needs. Nothing is read from the filesystem or git: the caller passes the contents and the versions.
 *
 * [sources] are the use cases, flows, models, AsyncAPI files, ADRs and glossary, in the order to offer them. Their paths are relative
 * to one folder, because the links between them are resolved from these paths. [hrefs] gives, by source path, where a reader can open
 * the file; without one the document names the file. [date] is printed only when given, so the output never depends on the clock.
 */
data class DossierInput(
    val sources: List<DocsSource>,
    val selection: DossierSelection = DossierSelection(),
    val date: String? = null,
    val versions: List<DossierVersion> = emptyList(),
    val hrefs: Map<String, String> = emptyMap(),
)

/**
 * What a `*.dossier.json` file holds (spec:flows/dossier#dos-r17): the [preset], the [files] added by hand, and in [items] every
 * element with its check, in order. Null [items] take the ones of the preset. An element that is not in [items] is new.
 */
data class DossierSelection(
    val preset: DossierPreset = DossierPreset.STAKEHOLDERS,
    val title: String? = null,
    val files: List<String> = emptyList(),
    val items: List<DossierItem>? = null,
) {
    fun toJson(): String = PRETTY.encodeToString(JsonElement.serializer(), buildJsonObject {
        put("version", VERSION)
        put("preset", preset.id)
        title?.let { put("title", it) }
        if (files.isNotEmpty()) put("files", JsonArray(files.map { JsonPrimitive(it) }))
        items?.let { put("items", JsonArray(it.map(::json))) }
    }) + "\n"

    companion object {
        private const val VERSION = 1
        private val PRETTY = Json { prettyPrint = true }

        /** Reads what [toJson] writes. An [IllegalArgumentException] says why a text is not a dossier. */
        fun fromJson(text: String): DossierSelection {
            val root = try {
                Json.parseToJsonElement(text) as? JsonObject
            } catch (e: Exception) {
                throw IllegalArgumentException("not a dossier file: it is not valid JSON")
            } ?: throw IllegalArgumentException("not a dossier file: it is not a JSON object")
            val version = root.text("version")
            require(version == VERSION.toString()) { "not a dossier file of version $VERSION: its version is $version" }
            val preset = root.text("preset")
            return DossierSelection(
                DossierPreset.entries.firstOrNull { it.id == preset } ?: throw IllegalArgumentException("unknown preset '$preset'"),
                root.text("title"),
                (root["files"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull },
                (root["items"] as? JsonArray)?.let(::items),
            )
        }

        private fun json(item: DossierItem): JsonObject = buildJsonObject {
            put("id", item.id)
            put("checked", item.checked)
            if (item.full) put("full", true)
            if (item.items.isNotEmpty()) put("items", JsonArray(item.items.map(::json)))
        }

        private fun items(array: JsonArray): List<DossierItem> = array.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val id = item.text("id") ?: return@mapNotNull null
            DossierItem(id, item.flag("checked"), item.flag("full"), (item["items"] as? JsonArray)?.let(::items).orEmpty())
        }

        private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        private fun JsonObject.flag(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull == true
    }
}

/** One saved element. [full] is only for a blueprint: elements added to its model later are included. */
data class DossierItem(
    val id: String,
    val checked: Boolean,
    val full: Boolean = false,
    val items: List<DossierItem> = emptyList(),
)

enum class DossierNodeKind { PART, USE_CASE, FLOW, BLUEPRINT, GROUP, BLOCK, COMMAND, AGGREGATE, EVENT, RULE, ADR, TERM }

/**
 * An element of the outline, with its [children] in the order of the document. [id] is stable, and [title] is the exact name in the
 * model. It is shown when it and everything above it are [checked]. [usedBy] are the ids of the use cases that reach it. [new] is
 * true when the saved selection does not know it.
 */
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
data class Dossier(
    val content: String,
    val problems: List<String>,
)
