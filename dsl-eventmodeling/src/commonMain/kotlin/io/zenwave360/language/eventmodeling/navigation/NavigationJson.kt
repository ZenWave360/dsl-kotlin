package io.zenwave360.language.eventmodeling.navigation

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The graph as JSON, the contract of the page and of the agents (spec:flows/navigation-map#nav-r9). [NavigationGraph] and its classes
 * say what each property is:
 *
 * ```
 * place    { file, line, column, endColumn }
 * field    { name, title, type?, isList, required, values: [string], description?, fields: [field] }
 * graph    { screens, sequences, actions, views, commands, events, flows, edges, unused, findings, files }
 * screens  [{ id, actor?, actorTitle?, title, origin: "model" | "unnamed" | "zdl", isEntry, views: [id], actions: [id], journeys: [string], sources: [place] }]
 * sequences [{ name, file, actor?, steps: [id] }]
 * actions  [{ id, screen: id, command: id, module?, service?, aggregate?, name, label, title, description?, isInZdl, fieldsFrom?: "zdl" | "model", states: [string],
 *             input: [field & { origin?: "shown" | "typed" | "missing" }],
 *             results: [{ kind: "event" | "error" | "view", name, title, description?, to?: id, staysOnForm, page?, arrival?: "response" | "redirect", isFailure }],
 *             journeys: [string], sources: [place], zdl?: place }]
 * views    [{ id, module?, service?, name, label, title, description?, kind?: "list" | "detail", fieldsFrom?: "zdl" | "model", type?, input: [field], output: [field], sources: [place], zdl?: place, diagram?: mermaid }]
 * commands [{ id, module?, service?, aggregate?, name, title, description?, isInZdl, fieldsFrom?: "zdl" | "model", input: [field], actions: [id], sources: [place], zdl?: place, diagram?: mermaid }]
 * events   [{ id, module?, name, title, description?, isInZdl, isFailure, fieldsFrom?: "zdl" | "model", fields: [field],
 *             reactions: [{ kind: "start" | "when" | "timer" | "listener", flow?, module?, service?, command?, place }], sources: [place], zdl?: place, diagram?: mermaid }]
 * flows    [{ from: id, to: id, kind: "publishes" | "shows" | "updates" | "triggers" }]
 * edges    [{ from: id, to: id, kind: "action" | "success" | "failure" | "open" | "next", names: [string] }]
 * unused   [{ id, module, service, description?, operations: [{ name, title, description?, isQuery }], zdl?: place }]
 * findings [{ ruleId, severity: "error" | "warning" | "info", message, screen?: id, action?: id, unused?: id, file, line, column, endColumn, zdl?: place,
 *             fix?: { title, file, edits: [{ line, column, endLine, endColumn, newText }] } }]
 * files    [{ file, state: "read" | "sketch" | "failed" }]
 * ```
 *
 * One with `?` may be `null`; none is ever left out.
 */
fun NavigationGraph.toJson(pretty: Boolean = false): String = (if (pretty) PRETTY else Json).encodeToString(JsonElement.serializer(), json(this))

private val PRETTY = Json { prettyPrint = true }

private fun json(graph: NavigationGraph): JsonObject = buildJsonObject {
    list("screens", graph.screens) {
        put("id", it.id)
        put("actor", it.actor)
        put("actorTitle", it.actorTitle)
        put("title", it.title)
        put("origin", name(it.origin))
        put("isEntry", it.isEntry)
        strings("views", it.views)
        strings("actions", it.actions)
        strings("journeys", it.journeys)
        list("sources", it.sources) { place -> place(place) }
    }
    list("sequences", graph.sequences) {
        put("name", it.name)
        put("file", it.file)
        put("actor", it.actor)
        strings("steps", it.steps)
    }
    list("actions", graph.actions) {
        put("id", it.id)
        put("screen", it.screen)
        put("command", it.command)
        put("module", it.module)
        put("service", it.service)
        put("aggregate", it.aggregate)
        put("name", it.name)
        put("label", it.label)
        put("title", it.title)
        put("description", it.description)
        put("isInZdl", it.isInZdl)
        put("fieldsFrom", it.fieldsFrom?.let(::name))
        strings("states", it.states)
        list("input", it.input) { datum ->
            field(datum.field)
            put("origin", datum.origin?.let(::name))
        }
        list("results", it.results) { result ->
            put("kind", name(result.kind))
            put("name", result.name)
            put("title", result.title)
            put("description", result.description)
            put("to", result.to)
            put("staysOnForm", result.staysOnForm)
            put("page", result.page)
            put("arrival", result.arrival?.let(::name))
            put("isFailure", result.isFailure)
        }
        strings("journeys", it.journeys)
        list("sources", it.sources) { place -> place(place) }
        zdl(it.zdl)
    }
    list("views", graph.views) {
        put("id", it.id)
        put("module", it.module)
        put("service", it.service)
        put("name", it.name)
        put("label", it.label)
        put("title", it.title)
        put("description", it.description)
        put("kind", it.kind?.let(::name))
        put("fieldsFrom", it.fieldsFrom?.let(::name))
        put("type", it.type)
        list("input", it.input) { field -> field(field) }
        list("output", it.output) { field -> field(field) }
        list("sources", it.sources) { place -> place(place) }
        zdl(it.zdl)
        put("diagram", it.diagram)
    }
    list("commands", graph.commands) {
        put("id", it.id)
        put("module", it.module)
        put("service", it.service)
        put("aggregate", it.aggregate)
        put("name", it.name)
        put("title", it.title)
        put("description", it.description)
        put("isInZdl", it.isInZdl)
        put("fieldsFrom", it.fieldsFrom?.let(::name))
        list("input", it.input) { field -> field(field) }
        strings("actions", it.actions)
        list("sources", it.sources) { place -> place(place) }
        zdl(it.zdl)
        put("diagram", it.diagram)
    }
    list("events", graph.events) {
        put("id", it.id)
        put("module", it.module)
        put("name", it.name)
        put("title", it.title)
        put("description", it.description)
        put("isInZdl", it.isInZdl)
        put("fieldsFrom", it.fieldsFrom?.let(::name))
        list("fields", it.fields) { field -> field(field) }
        put("isFailure", it.isFailure)
        list("reactions", it.reactions) { reaction ->
            put("kind", name(reaction.kind))
            put("flow", reaction.flow)
            put("module", reaction.module)
            put("service", reaction.service)
            put("command", reaction.command)
            put("place", buildJsonObject { place(reaction.place) })
        }
        list("sources", it.sources) { place -> place(place) }
        zdl(it.zdl)
        put("diagram", it.diagram)
    }
    list("flows", graph.flows) {
        put("from", it.from)
        put("to", it.to)
        put("kind", name(it.kind))
    }
    list("edges", graph.edges) {
        put("from", it.from)
        put("to", it.to)
        put("kind", name(it.kind))
        strings("names", it.names)
    }
    list("unused", graph.unused) {
        put("id", it.id)
        put("module", it.module)
        put("service", it.service)
        put("description", it.description)
        list("operations", it.operations) { operation ->
            put("name", operation.name)
            put("title", operation.title)
            put("description", operation.description)
            put("isQuery", operation.isQuery)
        }
        zdl(it.zdl)
    }
    list("findings", graph.findings) {
        put("ruleId", it.ruleId)
        put("severity", name(it.severity))
        put("message", it.message)
        put("screen", it.screen)
        put("action", it.action)
        put("unused", it.unused)
        place(it.place)
        zdl(it.zdl)
        put("fix", it.fix?.let(::json) ?: JsonNull)
    }
    list("files", graph.files) {
        put("file", it.file)
        put("state", name(it.state))
    }
}

private fun json(fix: NavigationFix): JsonObject = buildJsonObject {
    put("title", fix.title)
    put("file", fix.file)
    list("edits", fix.edits) {
        put("line", it.line)
        put("column", it.column)
        put("endLine", it.endLine)
        put("endColumn", it.endColumn)
        put("newText", it.newText)
    }
}

private fun name(value: Enum<*>): String = value.name.lowercase()

private fun JsonObjectBuilder.field(field: NavigationField) {
    put("name", field.name)
    put("title", field.title)
    put("type", field.type)
    put("isList", field.isList)
    put("required", field.required)
    strings("values", field.values)
    put("description", field.description)
    list("fields", field.fields) { field(it) }
}

private fun JsonObjectBuilder.place(place: NavigationPlace) {
    put("file", place.file)
    put("line", place.line)
    put("column", place.column)
    put("endColumn", place.endColumn)
}

private fun JsonObjectBuilder.zdl(place: NavigationPlace?) {
    put("zdl", place?.let { buildJsonObject { place(it) } } ?: JsonNull)
}

private fun JsonObjectBuilder.strings(key: String, values: List<String>) {
    put(key, buildJsonArray { values.forEach { add(JsonPrimitive(it)) } })
}

private fun <T> JsonObjectBuilder.list(key: String, values: List<T>, write: JsonObjectBuilder.(T) -> Unit) {
    put(key, buildJsonArray { values.forEach { value -> addJsonObject { write(value) } } })
}
