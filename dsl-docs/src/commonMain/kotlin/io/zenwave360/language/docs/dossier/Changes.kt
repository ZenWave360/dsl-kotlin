package io.zenwave360.language.docs.dossier

import io.zenwave360.language.docs.DocsSource
import io.zenwave360.language.docs.DossierChange
import io.zenwave360.language.docs.DossierNodeKind
import io.zenwave360.language.docs.DossierSince
import io.zenwave360.language.docs.SourceKind
import io.zenwave360.language.docs.internal.Markdown
import io.zenwave360.language.docs.internal.asList
import io.zenwave360.language.docs.internal.asMap
import io.zenwave360.language.docs.internal.problemText
import io.zenwave360.language.docs.internal.ruleKey
import io.zenwave360.language.docs.internal.string
import io.zenwave360.language.zdl.view.CommandAdapter
import io.zenwave360.language.zdl.view.ZdlAggregate
import io.zenwave360.language.zdl.view.ZdlCommand
import io.zenwave360.language.zdl.view.ZdlTypeKind
import io.zenwave360.language.zfl.ZflParser
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.ZflSemanticAnalyzer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * A side of an element that is compared: what it has, by name. The names of the [shown] ones are told when they change; of the others
 * only the [label] is. Nothing is told of it when [unless] came or went, because that already says it. With [common] only the names
 * that both versions have are compared.
 */
internal class Aspect(val label: String, val entries: Map<String, String>, val shown: Boolean = true, val unless: String? = null, val common: Boolean = false) {
    fun differs(other: Aspect): Boolean = if (common) entries.any { (name, value) -> other.entries[name].let { it != null && it != value } } else entries != other.entries
}

/** An element of one version, as the comparison sees it. [context] is the title of the ZDL that has it. */
internal class Element(val kind: DossierNodeKind, val id: String, val source: String, val name: String, val fullName: String, val context: String?, val aspects: List<Aspect>)

/** What changed in one [label] of an element: the names that came, went or are not the same. */
internal class Difference(val label: String, val added: List<String>, val removed: List<String>, val changed: List<String>)

internal class Change(val element: Element, val change: DossierChange, val differences: List<Difference>)

/**
 * What is different from the version [label] of the sources, by element (spec:flows/dossier#dos-r14, dos-r15). The files whose text is
 * the same are not read again. [notCompared] are the ones that one of the versions cannot read, and [missing] the ones without that
 * version, or their folder: nothing is known of their elements. [compared] says whether there is any other file.
 */
internal class Changes(val label: String, val all: List<Change>, val notCompared: List<String>, val missing: List<Missing>, val compared: Boolean) {
    private val byId = all.filter { it.change != DossierChange.REMOVED }.associateBy { it.element.id }

    /** A file, or a folder with its number of [files] when all the ones in it are missing. */
    class Missing(val path: String, val files: Int = 1)

    operator fun get(id: String): Change? = byId[id]

    companion object {
        private val KINDS = setOf(SourceKind.USE_CASE, SourceKind.ZFL, SourceKind.ZDL)

        /** [now] are the present sources, that [model] has read. [warn] takes the path of a file, if it is only one, and what is wrong in it. */
        fun of(model: DossierModel, now: List<DocsSource>, since: DossierSince, warn: (String?, String) -> Unit): Changes {
            val before = since.sources.map { it.copy(path = model.paths.of(it.path)) }.filter { it.kind in KINDS }.distinctBy { it.path }.associateBy { it.path }
            val after = now.filter { it.kind in KINDS }.associateBy { it.path }
            val changes = mutableListOf<Change>()
            val notCompared = mutableListOf<String>()
            val files = after.keys + before.keys
            val missing = since.missing.map { model.paths.of(it) }.toSet().let { given -> files.filter { it in given } }
            for (path in (files - missing.toSet()).filter { path -> before[path].let { it == null || it.content != after[path]?.content || it.kind != after[path]?.kind } }) {
                val old = before[path]?.let { read(it, model.paths, files) } ?: Version(emptyList())
                val new = if (path in after) present(model, after.getValue(path)) else Version(emptyList())
                if (old.failure != null) warn(path, "it cannot be read as it was in ${since.label}, so its changes are not known: ${old.failure}")
                else if (new.failure != null) warn(path, "it cannot be read, so its changes since ${since.label} are not known: ${new.failure}")
                if (old.failure == null && new.failure == null) changes += compare(old.elements, new.elements) else notCompared += path
            }
            val places = places(missing, files)
            if (places.isNotEmpty()) warn(null, "there is no ${since.label}, so the changes are not known, for: " + places.joinToString(", ") { it.path + if (it.files > 1) " (${it.files} files)" else "" })
            return Changes(since.label, changes, notCompared, places, compared = files.size > missing.size + notCompared.size)
        }

        private fun places(missing: List<String>, files: Set<String>): List<Missing> = missing.groupBy { it.substringBeforeLast('/', "") }.flatMap { (folder, paths) ->
            val whole = folder.isNotEmpty() && paths.size > 1 && files.count { it.substringBeforeLast('/', "") == folder } == paths.size
            if (whole) listOf(Missing("$folder/", paths.size)) else paths.map { Missing(it) }
        }

        private class Version(val elements: List<Element>, val failure: String? = null)

        /** A file of the present, already read. */
        private fun present(model: DossierModel, source: DocsSource): Version = guarded {
            when (source.kind) {
                SourceKind.USE_CASE -> Version(model.useCases.filter { it.source.path == source.path }.map(::element))
                SourceKind.ZDL -> of(model.contexts.first { it.id == source.path })
                else -> {
                    val flows = model.flows.filter { it.source.path == source.path }
                    val document = flows.first().document
                    val failure = document.failure ?: failure(document.model)
                    if (failure != null) Version(emptyList(), failure) else Version(flows.mapNotNull { flow -> flow.flow?.let { element(flow.id, source.path, it, document.flows, document.model, model.paths) } })
                }
            }
        }

        /** A file of the base. Only the model of a flow is read, not its paths and diagrams. */
        private fun read(source: DocsSource, paths: Paths, files: Set<String>): Version = guarded {
            when (source.kind) {
                SourceKind.USE_CASE -> Version(listOf(element(UseCase(source, paths) { it in files })))
                SourceKind.ZDL -> of(Context(source))
                else -> {
                    val file = ZflParser().parseModel(source.content)
                    val failure = failure(file)
                    if (failure != null) Version(emptyList(), failure)
                    else ZflSemanticAnalyzer().analyze(file).flows.let { flows -> Version(flows.zip(Flow.ids(source.path, flows.map { it.name })).map { (flow, id) -> element(id, source.path, flow, flows, file, paths) }) }
                }
            }
        }

        private fun guarded(read: () -> Version): Version = try { read() } catch (e: Exception) { Version(emptyList(), reason(e)) }

        private fun of(context: Context): Version = failure(context.document.model)?.let { Version(emptyList(), it) } ?: Version(elements(context))

        /** Why a file is read only in part: what it lacks may be there. The other problems of a model leave all its elements. */
        private fun failure(file: Map<String, Any?>): String? =
            file["problems"].asList().map { it.asMap() }.firstOrNull { it["path"] == "syntax" || it["path"] == "parser" }?.let(::problemText)

        private fun compare(old: List<Element>, new: List<Element>): List<Change> {
            val before = old.associateBy { it.id }
            val ids = new.map { it.id }.toSet()
            return new.distinctBy { it.id }.mapNotNull { element ->
                val was = before[element.id] ?: return@mapNotNull Change(element, DossierChange.NEW, emptyList())
                val aspects = element.aspects.zip(was.aspects).filter { (a, b) -> a.differs(b) }
                if (aspects.isEmpty()) null else Change(element, DossierChange.CHANGED, differences(aspects))
            } + old.filter { it.id !in ids }.distinctBy { it.id }.map { Change(it, DossierChange.REMOVED, emptyList()) }
        }

        private fun differences(aspects: List<Pair<Aspect, Aspect>>): List<Difference> {
            val found = aspects.map { (now, was) ->
                val names = { from: Aspect, other: Aspect -> from.entries.keys.filter { it !in other.entries } }
                now to if (!now.shown) Difference(now.label, emptyList(), emptyList(), emptyList())
                else Difference(now.label, names(now, was), names(was, now), now.entries.keys.filter { it in was.entries && was.entries[it] != now.entries[it] })
            }
            val told = found.filter { (_, d) -> d.added.isNotEmpty() || d.removed.isNotEmpty() }.map { it.second.label }.toSet()
            return found.filter { (aspect, _) -> aspect.unless !in told }.map { (_, d) -> brief(d) }
        }

        /** Of a type that came or went with a field, only the field is told. */
        private fun brief(d: Difference): Difference {
            fun known(name: String, types: List<String>) = !name.startsWith(TYPE) && types.none { it.startsWith(TYPE) && name.startsWith(it.removePrefix(TYPE) + ".") }
            return Difference(d.label, d.added.filter { known(it, d.added) }, d.removed.filter { known(it, d.removed) }, d.changed.map { it.removePrefix(TYPE) }.distinct())
        }

        // ---- the elements of a version -------------------------------------------------------

        private fun element(useCase: UseCase): Element = Element(
            DossierNodeKind.USE_CASE, useCase.source.path, useCase.source.path, useCase.title, useCase.title, null,
            listOf(
                quiet("title", useCase.title), quiet("actor", useCase.actor), quiet("goal", useCase.goal),
                Aspect("ends", useCase.ends.associate { Markdown.inline(it) to "" }, shown = false),
                Aspect("model", useCase.links.associate { it.path + "#" + it.element.orEmpty() to "" }, shown = false),
            ),
        )

        /**
         * A flow of the [file] with these [flows]. Its order counts only where the page follows it: which start is the first, what a
         * command emits and the commands that one event runs.
         */
        private fun element(id: String, path: String, flow: ZflFlow, flows: List<ZflFlow>, file: Map<String, Any?>, paths: Paths): Element {
            val tree = JSON.encodeToJsonElement(ZflFlow.serializer(), flow) as JsonObject
            fun list(key: String) = (tree[key] as? JsonArray).orEmpty().map { it as JsonObject }
            fun JsonObject.name(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
            val steps = mutableMapOf<String, MutableList<String>>()
            /** `when A, B do c` is the same as one `when` for each; a join has its groups too. */
            fun step(command: String, block: JsonObject, vararg without: String) {
                val triggers = (block["triggers"] as? JsonArray).orEmpty().ifEmpty { listOf(JsonPrimitive("")) }
                steps.getOrPut(command) { mutableListOf() } += triggers.map { canonical(JsonObject(block - without.toSet() + ("triggers" to it))) }
            }
            for (command in list("commands")) (command["occurrences"] as? JsonArray).orEmpty().ifEmpty { listOf(command) }.forEach { step(command.name("name"), it as JsonObject, "key", "index") }
            // The events of a policy are the ones of its command.
            for (policy in list("policies")) step(policy.name("command"), policy, "events")
            for (timer in list("timers")) step(timer.name("command"), timer)
            val systems = file["systems"].asMap()
            val byEvent = flow.policies.flatMap { policy -> policy.triggers.map { it to policy.command } }.groupBy({ it.first }, { it.second }).mapValues { it.value.distinct() }
            val actors = flow.starts.map { it.actor } + flow.policies.map { it.actor } + flow.commands.flatMap { c -> c.occurrences.map { it.actor } + c.actor }
            val ends = flow.end.outcomes.associate { end ->
                end.name to end.variants.map { v -> canonical(mapOf("events" to v.events.sorted(), "states" to v.expectedStates.mapValues { it.value.sorted() })) }.sorted().joinToString()
            }
            val aspects = listOf(
                quiet("description", text(flow.description)),
                Aspect("starts", list("starts").mapIndexed { i, start -> start.name("name") to "${i == 0} ${canonical(start)}" }.toMap()),
                Aspect("steps", steps.mapValues { it.value.sorted().joinToString() }),
                // Of the events that run the same commands as before.
                Aspect("order of the commands", byEvent.entries.associate { (event, commands) -> "$event: ${commands.sorted()}" to commands.joinToString() }, shown = false, common = true),
                Aspect("systems", Flow.systemsOf(flow, flows, systems.keys).associateWith { Flow.files(systems[it], path, paths).joinToString() }),
                Aspect("events", flow.events.associate { it.name to canonical(mapOf("description" to text(it.description), "error" to it.isError)) }),
                Aspect("ends", flow.end.endOutcomes.mapValues { it.value.sorted().joinToString() } + ends),
                quiet("description of the ends", text(flow.end.description)),
                Aspect("rules", flow.rules.associate { ruleKey(it.aggregate, it.name) to canonical(listOf(Markdown.inline(it.value), it.options, text(it.javadoc))) }),
                Aspect("actors", actors.filterNotNull().distinct().associateWith { "" }),
                quiet("view", tree["view"]?.takeIf { it is JsonObject }?.let(::canonical)),
                Aspect("annotations", flow.options.map { (name, value) -> "@$name" to value.orEmpty() }.toMap()),
            )
            return Element(DossierNodeKind.FLOW, id, path, Names.flowTitle(flow.name), flow.name, null, aspects)
        }

        private fun elements(context: Context): List<Element> {
            fun element(kind: DossierNodeKind, id: String, name: String, fullName: String, aspects: List<Aspect>) = Element(kind, id, context.id, name, fullName, context.title, aspects)
            val repeated = context.rules.groupBy { it.name }.filterValues { it.size > 1 }.keys
            val own = Element(DossierNodeKind.BLUEPRINT, context.id, context.id, context.title, context.title, null, listOf(quiet("title", context.title), quiet("description", text(context.document.model.string("javadoc")))))
            return listOf(own) + context.commands.map { element(DossierNodeKind.COMMAND, context.commandId(it), context.name(it), "${it.owner}.${it.name}", command(context, it)) } +
                context.aggregates.map { element(DossierNodeKind.AGGREGATE, context.aggregateId(it), it.name, it.name, aggregate(context, it)) } +
                context.entities.map { element(DossierNodeKind.ENTITY, context.entityId(it.name), it.name, it.name, entity(context, it.name, it.javadoc)) } +
                context.events.map { event ->
                    element(DossierNodeKind.EVENT, context.eventId(event.name), event.name, event.name, listOf(
                        quiet("description", text(event.javadoc)), quiet("channel", event.channel), quiet("topic", event.topic), quiet("key", event.key),
                        Aspect("fields", fields(context, event.name)),
                        annotations(declaration(context, event.name)["optionsList"], without = setOf("copy")) { name, value -> if (name == "asyncapi" && value is Map<*, *>) (value - setOf("channel", "topic", "key")).ifEmpty { null } else value },
                    ))
                } +
                context.rules.map { rule ->
                    element(DossierNodeKind.RULE, context.ruleId(rule), if (rule.name in repeated) ruleKey(rule.aggregate, rule.name) else rule.name, ruleKey(rule.aggregate, rule.name), listOf(
                        quiet("text", Markdown.inline(rule.value)), quiet("description", text(rule.javadoc)),
                        Aspect("annotations", rule.options.map { (name, value) -> "@$name" to value.orEmpty() }.toMap()),
                    ))
                }
        }

        private fun command(context: Context, c: ZdlCommand): List<Aspect> {
            val method = context.method(c)
            val options = context.annotations(c)
            fun of(name: String) = options.filter { it["name"] == name }.map { it["value"] }
            // An aggregate, or an entity with its own entry, is another element.
            fun fieldsOf(type: String?) = type?.takeIf { it !in ownEntry(context) }?.let { fields(context, it) }.orEmpty()
            val id = if (c.hasId || method["naturalId"] == true) mapOf("id" to "${method["naturalId"]} ${method["paramIdIsOptional"]}") else emptyMap()
            val calls = of("calls").map { it.asMap() }
            return listOf(
                quiet("description", text(c.javadoc)),
                Aspect("triggers", c.adapters.associate(::trigger) + of("timer").associate { "timer " + (it as? String ?: canonical(it)) to "" }),
                annotations(options, only = TRIGGERS - "timer", label = "trigger annotations", unless = "triggers") { _, value -> value.asMap() - TRIGGER },
                Aspect("calls", calls.associate { it.string("command").orEmpty() to canonical(it) }),
                Aspect("events", c.eventNames.associateWith { event -> c.events.filter { event in it }.map { it.sorted().joinToString() }.sorted().joinToString("; ") }),
                Aspect("input", id + listOfNotNull(c.parameter?.let { it to "${c.parameterIsOptional}" })),
                Aspect("input fields", fieldsOf(c.parameter), unless = "input"),
                Aspect("output", listOfNotNull(c.returnType?.let { it to "${c.returnIsArray} ${c.returnIsOptional}" }).toMap()),
                Aspect("output fields", fieldsOf(c.returnType), unless = "output"),
                Aspect("errors", c.errors.associateWith { "" }),
                Aspect("error fields", c.errors.flatMap { error -> fieldsOf(error).map { (name, value) -> (if (name.startsWith(TYPE)) name else "$error.$name") to value } }.toMap(), unless = "errors"),
                Aspect("rules", c.rules.associateWith { "" }),
                quiet("transition", of("transition").joinToString { transition(it) }),
                annotations(options, without = TRIGGERS + setOf("calls", "rules", "policy", "transition")),
            )
        }

        private fun aggregate(context: Context, a: ZdlAggregate): List<Aspect> {
            val domain = context.domain
            val block = context.document.model["aggregates"].asMap()[a.name].asMap()
            val methods = domain.services.filter { s -> s.aggregates.any { it == a.name || it == a.root } }.flatMap { it.methods } + a.commands
            val transitions = methods.mapNotNull { m -> m.transition?.let { "${m.name}()" to "${it.from.sorted()} ${it.to.sorted()}" } }
            val lifecycle = a.lifecycle?.let { mapOf("field" to it.field, "initial state" to it.initial.orEmpty()) + transitions.groupBy({ it.first }, { it.second }).mapValues { it.value.sorted().joinToString() } }
            val own = setOf("aggregate", "lifecycle", "copy")
            return listOf(
                quiet("description", text(a.javadoc)),
                Aspect("root", mapOf(a.root to "")),
                Aspect("lifecycle", lifecycle.orEmpty()),
                Aspect("fields", fields(context, a.root), unless = "root"),
                Aspect("relationships", relationships(context, a.root), unless = "root"),
                Aspect("annotations", annotations(block["optionsList"], without = own).entries + annotations(declaration(context, a.root)["optionsList"], without = own).entries),
            )
        }

        private fun entity(context: Context, name: String, javadoc: String?): List<Aspect> = listOf(
            quiet("description", text(javadoc)), Aspect("fields", fields(context, name)), Aspect("relationships", relationships(context, name)),
            annotations(declaration(context, name)["optionsList"], without = setOf("copy")),
        )

        private fun ownEntry(context: Context): Set<String> = context.domain.aggregateRoots + context.entities.map { it.name }

        /** A type of a ZDL as the parser gives it. */
        private fun declaration(context: Context, type: String): Map<String, Any?> = context.document.model.let { model ->
            val section = when (context.domain.kindOf(type)) {
                ZdlTypeKind.ENTITY -> "entities"
                ZdlTypeKind.ENUM -> "enums"
                ZdlTypeKind.INPUT -> "inputs"
                ZdlTypeKind.OUTPUT -> "outputs"
                ZdlTypeKind.EVENT -> "events"
                null -> return emptyMap()
            }
            model[section].asMap()[type].asMap()
        }

        /** [type] and the types that its fields reach and that have no entry of their own: a change in one is a change of all that show it. */
        private fun typesInside(context: Context, type: String): List<String> {
            val own = ownEntry(context)
            val found = linkedSetOf(type)
            val waiting = ArrayDeque(found.toList())
            while (waiting.isNotEmpty()) {
                val current = waiting.removeFirst()
                for (field in context.domain.fieldsOf(current) + context.domain.relationshipFieldsOf(current)) {
                    if (field.type !in own && context.domain.kindOf(field.type) != null && found.add(field.type)) waiting += field.type
                }
            }
            return found.toList()
        }

        /** The fields of [type] by name, and the ones of the types inside it as `Type.field`, with everything the model says of each. */
        private fun fields(context: Context, type: String): Map<String, String> {
            val domain = context.domain
            val result = linkedMapOf<String, String>()
            for (name in typesInside(context, type)) {
                val prefix = if (name == type) "" else "$name."
                if (name != type) result[TYPE + name] = text(domain.types[name]?.javadoc)
                for (value in domain.enumValues(name)) result[prefix + value.name] = canonical(listOf(value.value, text(value.javadoc)))
                for (field in domain.fieldsOf(name)) {
                    val raw = rawField(context, name, field.name, mutableSetOf()).orEmpty()
                    val annotations = annotations(raw["optionsList"]).entries
                    result[prefix + field.name] = canonical(listOf(field.typeText, raw["initialValue"], raw["validations"], annotations, text(field.javadoc)))
                }
            }
            return result
        }

        /** The declaration of a field, that `@copy` may take from another type. */
        private fun rawField(context: Context, type: String, field: String, visited: MutableSet<String>): Map<String, Any?>? {
            if (!visited.add(type)) return null
            return declaration(context, type)["fields"].asMap()[field]?.asMap() ?: context.domain.copiesOf(type).asReversed().firstNotNullOfOrNull { rawField(context, it, field, visited) }
        }

        /** The relationships that [type], and the types inside it, show as a field, and the ones without fields that start there. */
        private fun relationships(context: Context, type: String): Map<String, String> {
            val types = typesInside(context, type).toSet()
            val result = linkedMapOf<String, String>()
            for (relationship in context.document.model["relationships"].asMap().values.flatMap { it.asMap().values }.map { it.asMap() }) {
                val (from, to) = relationship.string("from") to relationship.string("to")
                val (fromField, toField) = relationship.string("injectedFieldInFrom") to relationship.string("injectedFieldInTo")
                val names = listOfNotNull(
                    fromField?.takeIf { from in types }?.let { if (from == type) it else "$from.$it" },
                    toField?.takeIf { to in types }?.let { if (to == type) it else "$to.$it" },
                    if (fromField == null && toField == null && from in types) "$from to $to" else null,
                )
                val texts = listOf("commentInFrom", "commentInTo")
                for (name in names) result[name] = canonical((relationship - "name" - texts.toSet()) + texts.map { it to text(relationship.string(it)) })
            }
            return result
        }

        private fun trigger(adapter: CommandAdapter): Pair<String, String> = when (adapter) {
            is CommandAdapter.Rest -> "${adapter.method} ${adapter.path}" to ""
            is CommandAdapter.Listener -> adapter.event to adapter.zdl.orEmpty()
            is CommandAdapter.AsyncApi -> adapter.channel to adapter.api.orEmpty()
        }

        /** The annotations of an [optionsList] by name, one that is repeated with all its values in any order. */
        private fun annotations(
            optionsList: Any?, only: Set<String>? = null, without: Set<String> = emptySet(), label: String = "annotations", unless: String? = null, value: (String, Any?) -> Any? = { _, v -> v },
        ): Aspect {
            val found = optionsList.asList().map { it.asMap() }.map { it["name"].toString() to it["value"] }.filter { (name, _) -> name !in without && (only == null || name in only) }
                .mapNotNull { (name, v) -> value(name, v)?.let { name to canonical(it) } }
            return Aspect(label, found.groupBy({ "@" + it.first }, { it.second }).mapValues { it.value.sorted().joinToString() }, unless = unless)
        }

        /** `@transition(from: A, to: B)` is the same as with lists, in any order. */
        private fun transition(value: Any?): String = canonical(value.asMap().mapValues { (key, v) -> if (key == "from" || key == "to") (v as? List<*> ?: listOf(v)).map { it.toString() }.sorted() else v })

        private fun quiet(label: String, value: String?) = Aspect(label, if (value.isNullOrEmpty()) emptyMap() else mapOf("" to value), shown = false)

        private fun text(javadoc: String?): String = Markdown.javadoc(javadoc)

        /** One text for one value, whatever the order of its keys. */
        private fun canonical(value: Any?): String = when (value) {
            is Map<*, *> -> value.entries.map { (k, v) -> JsonPrimitive(k.toString()).toString() + ":" + canonical(v) }.sorted().joinToString(",", "{", "}")
            is Collection<*> -> value.joinToString(",", "[", "]") { canonical(it) }
            is Number, is Boolean, null -> value.toString()
            else -> JsonPrimitive(value.toString()).toString()
        }

        /** A part of a flow without its place in the file. What goes together in any order is sorted, and a description is its text. */
        private fun canonical(value: JsonElement): String = when (value) {
            is JsonObject -> value.filterKeys { it !in PLACES }.map { (key, v) ->
                val shown = when {
                    key in OF_THE_AUTHOR && v is JsonObject -> v.map { (k, x) -> JsonPrimitive(k).toString() + ":" + x }.sorted().joinToString(",", "{", "}")
                    key in SETS && v is JsonArray -> v.map { if (it is JsonArray) it.map(::canonical).sorted().joinToString(",", "[", "]") else canonical(it) }.sorted().joinToString(",", "[", "]")
                    key == "description" && v is JsonPrimitive -> JsonPrimitive(text(v.contentOrNull)).toString()
                    else -> canonical(v)
                }
                "\"$key\":$shown"
            }.sorted().joinToString(",", "{", "}")
            is JsonArray -> value.joinToString(",", "[", "]") { canonical(it) }
            else -> value.toString()
        }

        /** Before the name of a type in the names of [fields], which cannot have it. */
        private const val TYPE = "type "
        private val TRIGGERS = setOf("get", "post", "put", "patch", "delete", "listener", "asyncapi", "timer")

        /** What of the annotation of a trigger is told as the trigger, however it is written: `@get("/a")` is `@get({path: "/a"})`. */
        private val TRIGGER = setOf("path", "event", "zdl", "channel", "api")
        private val PLACES = setOf("sourceRef", "returnsRef", "ruleRef", "line")
        private val SETS = setOf("triggers", "joinGroups", "rules", "states", "unless", "members")
        private val OF_THE_AUTHOR = setOf("options")
        private val JSON = Json { encodeDefaults = true }
    }
}
