package io.zenwave360.language.zdl.view

import io.zenwave360.language.zdl.ZdlLookup
import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.zdl.statemachine.ZdlCommandOutcomes
import io.zenwave360.language.zdl.statemachine.ZdlTransition as ZdlStateMachineTransition

/** The kind of a named type declared in a ZDL file. */
enum class ZdlTypeKind { ENTITY, ENUM, INPUT, OUTPUT, EVENT }

/**
 * A type declared in the ZDL. [embedded] is true for inline nested types (`items Item[] { ... }`).
 * [channel], [topic] and [key] (the field that gives the message key) come from `@asyncapi` and are only set on events.
 */
data class ZdlType(
    val name: String,
    val kind: ZdlTypeKind,
    val javadoc: String?,
    val embedded: Boolean,
    val channel: String? = null,
    val topic: String? = null,
    val key: String? = null,
)

/**
 * A field of an entity, input, output or event. [copied] is true when it comes from an `@copy(X)`;
 * [json] is true when the field is annotated with `@json`.
 */
data class ZdlField(
    val name: String,
    val type: String,
    val isArray: Boolean,
    val required: Boolean,
    val javadoc: String?,
    val copied: Boolean = false,
    val json: Boolean = false,
) {
    /** The type as written in the ZDL, with `@json` and `[]` when present: `@json OrderItem[]`. */
    val typeText: String
        get() = (if (json) "@json " else "") + type + (if (isArray) "[]" else "")
}

data class ZdlEnumValue(val name: String, val value: String?, val javadoc: String?)

/**
 * `@transition(from?, to)` of a command, both sides normalized to lists. No `from` means creation. [leftOut] are the pairs of a `from` and
 * a `to` that the outcomes of the command leave out (spec:dsl-kotlin/command-outcomes#co-r6).
 */
data class ZdlTransition(val from: List<String>, val to: List<String>, val leftOut: Set<Pair<String, String>> = emptySet())

/** `@lifecycle(field, initial)` of an aggregate root. */
data class ZdlLifecycle(val field: String, val initial: String?)

/**
 * What triggers a command: a REST endpoint, an event listener or an AsyncAPI channel.
 * Read from the method annotations by [ZdlDomain]; `ArchCommand.adapters` adds the resolved [module].
 */
sealed interface CommandAdapter {
    /**
     * `@get/@post/@put/@patch/@delete` with an optional path (`@post`, `@post("/x")`, `@post({ path: "/x" })`).
     * [method] is upper case; [path] is the service-level `@rest` base joined with the method path,
     * slashes normalized (leading `/`, no double or trailing `/`; `/` when both are empty).
     */
    data class Rest(val method: String, val path: String) : CommandAdapter

    /**
     * `@listener(event: E)` or `@listener(zdl: X, event: E)`. [zdl] is the client name, null for an own event;
     * [module] is the id of the module that owns the event, when it could be resolved.
     */
    data class Listener(val event: String, val zdl: String?, val module: String? = null) : CommandAdapter

    /**
     * `@asyncapi(channel: C)` or `@asyncapi(api: A, channel: C)`. [module] and [event] identify the event of
     * that channel when it belongs to a module in the set (null for a foreign event).
     */
    data class AsyncApi(val channel: String, val api: String?, val module: String? = null, val event: String? = null) : CommandAdapter
}

/**
 * A business rule: [aggregate] is the optional `rules (Aggregate)`. [options] are its free annotations
 * (`@invariant`, `@pre`...) by name, with the value as text or null; [javadoc] its comment.
 */
data class ZdlRule(
    val name: String,
    val value: String,
    val aggregate: String?,
    val options: Map<String, String?> = emptyMap(),
    val javadoc: String? = null,
)

/** An annotation as written on a method. [value] is null for one without a value, such as `@post`; otherwise a text, a number, a list or a map. */
data class ZdlAnnotation(val name: String, val value: Any?)

/** `@calls(zdl: X, command: Service.command)` of a method. [zdl] is the client name, null for a command of the same ZDL. */
data class ZdlCall(val zdl: String?, val service: String, val command: String)

/**
 * A service method or an aggregate command.
 *
 * [events] holds one list per `withEvents` entry; a list with several names is an alternative
 * (`[A | B]`). A command is a [query] when it has no events, no `@transition`, no `@listener`,
 * no `@asyncapi` and no `@calls`; a query changes nothing. EventStorming architecture diagrams show it
 * without event edges, while service diagrams list it outside their command-and-event flowchart.
 */
data class ZdlCommand(
    val owner: String,
    val name: String,
    val hasId: Boolean,
    val parameter: String?,
    val parameterIsOptional: Boolean,
    val returnType: String?,
    val returnIsArray: Boolean,
    val returnIsOptional: Boolean,
    val events: List<List<String>>,
    val query: Boolean,
    val transition: ZdlTransition?,
    val javadoc: String?,
    /** The adapters that trigger the command, in declaration order. Queries may have a REST adapter too. */
    val adapters: List<CommandAdapter> = emptyList(),
    /** Names in the method's `@rules(...)`, in order. */
    val rules: List<String> = emptyList(),
    /** The other types of the return, `Fail` and `Unknown` in `Order | Fail | Unknown`: how the command fails. */
    val errors: List<String> = emptyList(),
    /** The commands of its `@calls(...)`, in the order in which they are written, which is the one of execution. */
    val calls: List<ZdlCall> = emptyList(),
    /** Every annotation, in the order in which they are written, the repeated ones too. */
    val annotations: List<ZdlAnnotation> = emptyList(),
) {
    /** Every event name, in order of appearance, without repeats. */
    val eventNames: List<String>
        get() = events.flatten().distinct()
}

/** A service. [aggregates] are the names in `service X for (A, B)`: aggregate or entity names. */
data class ZdlService(
    val name: String,
    val aggregates: List<String>,
    val javadoc: String?,
    val methods: List<ZdlCommand>,
) {
    val commands: List<ZdlCommand>
        get() = methods.filter { !it.query }
    val queries: List<ZdlCommand>
        get() = methods.filter { it.query }
}

/**
 * An aggregate: an `aggregate X(Root) { ... }` block or an entity annotated `@aggregate`.
 * [name] is the block name, or the entity name when there is no block; [root] is the root entity.
 * [commands] are the commands declared inside an aggregate block.
 */
data class ZdlAggregate(
    val name: String,
    val root: String,
    val javadoc: String?,
    val lifecycle: ZdlLifecycle?,
    val commands: List<ZdlCommand>,
)

/**
 * What an aggregate root reaches. [entities] and [enums] are in discovery order (breadth first,
 * fields before relationships) and exclude the root; [otherRoots] are other aggregate roots met on
 * the way, which are never descended into.
 */
data class ZdlReachable(
    val root: String,
    val entities: List<String>,
    val enums: List<String>,
    val otherRoots: List<String>,
)

/** A relationship as declared: `From{fromField} to To{toField}` with the cardinality of each side. */
internal class ZdlRelationship(
    val from: String,
    val to: String,
    val fromField: String?,
    val toField: String?,
    val fromCardinality: String,
    val toCardinality: String,
    val fromRequired: Boolean = false,
    val toRequired: Boolean = false,
    val fromJavadoc: String? = null,
    val toJavadoc: String? = null,
)

/**
 * Read helpers over a parsed [ZdlModel], shared by the diagram transformers and the documentation
 * pages so nobody re-derives them: types, services and commands (command vs query), aggregates,
 * lifecycle, `@copy` field resolution and reachability from an aggregate root.
 */
class ZdlDomain(private val model: ZdlModel) {

    /** The last part of the `id` of `config`: `bookings` in `urn:gal.pistaaberta:bookings`. Null without one. */
    val module: String? = model.sub("config").text("id")?.substringAfterLast(':')

    private val lookup = ZdlLookup(model)
    private val sections = ZdlTypeKind.entries.associateWith { kind -> model.sub(sectionOf(kind)) }

    /** All declared types by name; entities win over the other kinds on a name clash, like in the class diagram. */
    val types: Map<String, ZdlType>

    val services: List<ZdlService>

    /** The business rules (`rules`, or the deprecated `policies`), in declaration order. */
    val rules: List<ZdlRule>
    val aggregates: List<ZdlAggregate>

    /** Entities that are the root of an aggregate. */
    val aggregateRoots: Set<String>

    init {
        rules = (model["rules"].let { it as? Map<*, *> }?.values ?: model["rules"] as? List<*>).orEmpty().mapNotNull { raw ->
            val rule = raw.asMap()
            val name = rule["name"] as? String ?: return@mapNotNull null
            ZdlRule(
                name, rule["value"]?.toString().orEmpty(), rule.text("aggregate"),
                rule.sub("options").mapValues { (_, v) -> optionText(v) },
                rule.text("javadoc"),
            )
        }
        val all = linkedMapOf<String, ZdlType>()
        for (kind in listOf(ZdlTypeKind.ENTITY, ZdlTypeKind.ENUM, ZdlTypeKind.INPUT, ZdlTypeKind.OUTPUT, ZdlTypeKind.EVENT)) {
            for ((name, declaration) in sections.getValue(kind)) {
                val d = declaration.asMap()
                val options = d.sub("options")
                val asyncapi = options.sub("asyncapi")
                all.getOrPut(name) {
                    ZdlType(
                        name, kind, d.text("javadoc"), options["embedded"] == true,
                        asyncapi.text("channel"), asyncapi.text("topic"), asyncapi.text("key"),
                    )
                }
            }
        }
        types = all

        val found = linkedMapOf<String, ZdlAggregate>()
        for ((name, block) in model.sub("aggregates")) {
            val b = block.asMap()
            val root = b.text("aggregateRoot") ?: continue
            val rootEntity = model.sub("entities").sub(root)
            found[name] = ZdlAggregate(
                name, root, b.text("javadoc") ?: rootEntity.text("javadoc"), lifecycleOf(rootEntity, b),
                b.sub("commands").map { (commandName, c) -> command(name, commandName, c.asMap()) },
            )
        }
        for ((name, entity) in model.sub("entities")) {
            val e = entity.asMap()
            if (e.sub("options")["aggregate"] != true || found.values.any { it.root == name }) continue
            found[name] = ZdlAggregate(name, name, e.text("javadoc"), lifecycleOf(e, emptyMap()), emptyList())
        }
        aggregates = found.values.toList()
        aggregateRoots = aggregates.map { it.root }.toSet()

        services = model.sub("services").map { (name, service) ->
            val s = service.asMap()
            ZdlService(
                name, (s["aggregates"] as? List<*>).orEmpty().filterIsInstance<String>(), s.text("javadoc"),
                s.sub("methods").map { (methodName, m) -> command(name, methodName, m.asMap(), restBase(s)) },
            )
        }
    }

    /** Events declared at the top level of the ZDL (inline nested types are not events). */
    val events: List<ZdlType>
        get() = types.values.filter { it.kind == ZdlTypeKind.EVENT && !it.embedded }

    fun typesOf(kind: ZdlTypeKind): List<ZdlType> = types.values.filter { it.kind == kind }

    fun kindOf(type: String): ZdlTypeKind? = types[type]?.kind

    /** The aggregates a service works on: `for (A, B)` entries matched by aggregate name or root name. */
    fun aggregatesOf(service: ZdlService): List<ZdlAggregate> =
        service.aggregates.mapNotNull { n -> aggregates.firstOrNull { it.name == n } ?: aggregates.firstOrNull { it.root == n } }

    // ---- fields ------------------------------------------------------------------------------

    /** Fields of [type] with `@copy(X)` resolved, by the rule of [ZdlLookup.fieldsOf]. */
    fun fieldsOf(type: String): List<ZdlField> = lookup.fieldsOf(type).map { field(it.name, it.definition.asMap()).copy(copied = it.isCopied) }

    /** Own fields only, ignoring `@copy`. */
    fun ownFieldsOf(type: String): List<ZdlField> =
        declaration(type)?.sub("fields")?.map { (name, f) -> field(name, f.asMap()) }.orEmpty()

    /** Names given to `@copy` on [type], in order. */
    fun copiesOf(type: String): List<String> = names(declaration(type).asMap().sub("options")["copy"])

    fun enumValues(name: String): List<ZdlEnumValue> =
        model.sub("enums").sub(name).sub("values").map { (valueName, v) ->
            val value = v.asMap()
            ZdlEnumValue(valueName, value["value"]?.toString(), value.text("javadoc"))
        }

    /**
     * Types declared inline inside [type] (`items Item[] { ... }`), recursively, in order of
     * appearance. The parser stores them as separate embedded entries; this finds the ones that
     * belong to [type].
     */
    fun nestedTypesOf(type: String): List<String> {
        val result = linkedSetOf<String>()
        fun visit(name: String) {
            for (f in ownFieldsOf(name)) {
                val t = types[f.type] ?: continue
                if (t.embedded && t.kind == types[type]?.kind && t.name != type && result.add(t.name)) visit(t.name)
            }
        }
        visit(type)
        return result.toList()
    }

    // ---- reachability ------------------------------------------------------------------------

    internal val relationships: List<ZdlRelationship> by lazy {
        val result = mutableListOf<ZdlRelationship>()
        for ((relationshipType, byName) in model.sub("relationships")) {
            val (fromCardinality, toCardinality) = when (relationshipType) {
                "OneToOne" -> "1" to "1"
                "OneToMany" -> "1" to "*"
                "ManyToOne" -> "*" to "1"
                "ManyToMany" -> "*" to "*"
                else -> continue
            }
            for (relationship in byName.asMap().values) {
                val r = relationship.asMap()
                val from = r.text("from") ?: continue
                val to = r.text("to") ?: continue
                result += ZdlRelationship(from, to, r.text("injectedFieldInFrom"), r.text("injectedFieldInTo"), fromCardinality, toCardinality,
                    r["isInjectedFieldInFromRequired"] == true, r["isInjectedFieldInToRequired"] == true, r.text("commentInFrom"), r.text("commentInTo"))
            }
        }
        result
    }

    /** The fields that the relationships give [type], after its own: `items` of type `Item[]` in `OneToMany { Order{items} to Item }`. The comment of a side without a field is of the other. */
    fun relationshipFieldsOf(type: String): List<ZdlField> = relationships.flatMap { r ->
        listOfNotNull(
            r.fromField?.takeIf { r.from == type }?.let { ZdlField(it, r.to, r.toCardinality == "*", r.fromRequired, r.fromJavadoc ?: r.toJavadoc.takeIf { r.toField == null }) },
            r.toField?.takeIf { r.to == type }?.let { ZdlField(it, r.from, r.fromCardinality == "*", r.toRequired, r.toJavadoc ?: r.fromJavadoc.takeIf { r.fromField == null }) },
        )
    }

    /** `A{b} to B` reaches B from A, `A to B{a}` reaches A from B, both fields reach both ways. */
    private val relationshipTargets: Map<String, List<String>> by lazy {
        val result = linkedMapOf<String, MutableList<String>>()
        for (r in relationships) {
            if (r.fromField != null || r.toField == null) result.getOrPut(r.from) { mutableListOf() } += r.to
            if (r.toField != null) result.getOrPut(r.to) { mutableListOf() } += r.from
        }
        result
    }

    /** Everything [root] reaches through fields of entity or enum type and relationships. */
    fun reachableFrom(root: String): ZdlReachable {
        val entities = mutableListOf<String>()
        val enums = mutableListOf<String>()
        val others = mutableListOf<String>()
        val seen = mutableSetOf(root)
        val queue = ArrayDeque(listOf(root))
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (target in fieldsOf(current).map { it.type } + relationshipTargets[current].orEmpty()) {
                val kind = kindOf(target)
                if (kind != ZdlTypeKind.ENTITY && kind != ZdlTypeKind.ENUM) continue
                if (!seen.add(target)) continue
                when {
                    kind == ZdlTypeKind.ENUM -> enums += target
                    target in aggregateRoots -> others += target
                    else -> { entities += target; queue.addLast(target) }
                }
            }
        }
        return ZdlReachable(root, entities, enums, others)
    }

    /**
     * Entities and enums that no aggregate, input, output, event or service method reaches, in declaration order.
     * Aggregate roots, top-level inputs, outputs and events are the starting points; a service method contributes
     * its parameter and return type.
     */
    fun unusedTypes(): List<String> {
        val reached = mutableSetOf<String>()
        val starts = aggregateRoots +
            typesOf(ZdlTypeKind.INPUT).map { it.name } +
            typesOf(ZdlTypeKind.OUTPUT).map { it.name } +
            events.map { it.name } +
            services.flatMap { service -> service.methods.flatMap { listOfNotNull(it.parameter, it.returnType) } }
        reached += reachableEntityAndEnumsFrom(starts)
        return types.values
            .filter { (it.kind == ZdlTypeKind.ENTITY || it.kind == ZdlTypeKind.ENUM) && it.name !in reached }
            .map { it.name }
    }

    /** Entities and enums [starts] reach through fields and relationships, including entity and enum starts. */
    fun reachableEntityAndEnumsFrom(starts: Collection<String>): List<String> {
        val result = linkedSetOf<String>()
        val seen = starts.toMutableSet()
        val queue = ArrayDeque(starts)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            if (kindOf(current) in setOf(ZdlTypeKind.ENTITY, ZdlTypeKind.ENUM)) result += current
            for (target in fieldsOf(current).map { it.type } + relationshipTargets[current].orEmpty()) {
                if (seen.add(target)) queue.addLast(target)
            }
        }
        return result.toList()
    }

    // ---- internals ---------------------------------------------------------------------------

    private fun declaration(type: String): Map<String, Any?>? {
        val kind = types[type]?.kind ?: return null
        return sections.getValue(kind)[type].asMap()
    }

    private fun lifecycleOf(entity: Map<String, Any?>, block: Map<String, Any?>): ZdlLifecycle? {
        val map = entity.sub("lifecycle").ifEmpty { entity.sub("options").sub("lifecycle") }
            .ifEmpty { block.sub("lifecycle") }.ifEmpty { block.sub("options").sub("lifecycle") }
        val field = map.text("field") ?: return null
        return ZdlLifecycle(field, map.text("initial"))
    }

    private fun field(name: String, f: Map<String, Any?>) = ZdlField(
        name, f.text("type") ?: "", f["isArray"] == true, f.sub("validations").containsKey("required"), f.text("javadoc"),
        json = f.sub("options").containsKey("json"),
    )

    /** The service-level `@rest("/base")`: `@rest` alone or `@rest({ path: ... })` are also read. */
    private fun restBase(service: Map<String, Any?>): String = pathOf(service.sub("options")["rest"]).orEmpty()

    private fun adaptersOf(m: Map<String, Any?>, base: String): List<CommandAdapter> {
        val result = mutableListOf<CommandAdapter>()
        for (option in (m["optionsList"] as? List<*>).orEmpty()) {
            val o = option.asMap()
            val value = o["value"]
            val args = value.asMap()
            when (val optionName = o["name"] as? String) {
                in REST_METHODS -> result += CommandAdapter.Rest(optionName!!.uppercase(), joinPath(base, pathOf(value)))
                "listener" -> args.text("event")?.let { result += CommandAdapter.Listener(it, args.text("zdl")) }
                "asyncapi" -> args.text("channel")?.let { result += CommandAdapter.AsyncApi(it, args.text("api")) }
            }
        }
        return result
    }

    /** `"/x"` or `{ path: "/x" }`; `true` (annotation without arguments) and anything else is no path. */
    private fun pathOf(value: Any?): String? = when (value) {
        is String -> value
        is Map<*, *> -> value["path"] as? String
        else -> null
    }

    private fun joinPath(base: String, path: String?): String {
        val joined = "/" + (base + "/" + path.orEmpty()).split('/').filter { it.isNotEmpty() }.joinToString("/")
        return joined
    }

    private fun command(owner: String, name: String, m: Map<String, Any?>, restBase: String = ""): ZdlCommand {
        val events = (m["withEvents"] as? List<*>).orEmpty().map { e ->
            when (e) {
                is List<*> -> e.filterIsInstance<String>()
                else -> listOf(e.toString())
            }
        }.filter { it.isNotEmpty() }
        val transition = m.sub("transition").ifEmpty { m.sub("options").sub("transition") }
        val parsed = transition.takeIf { it.isNotEmpty() }?.let {
            val to = names(it["to"])
            val from = names(it["from"])
            val row = ZdlStateMachineTransition(owner, name, from, to, "", outcomes = ZdlCommandOutcomes.outcomesOf(m, name))
            if (to.isEmpty()) null else ZdlTransition(from, to, from.flatMap { start -> to.filter { row.leavesOut(start, it) }.map { start to it } }.toSet())
        }
        val optionNames = (m["optionsList"] as? List<*>).orEmpty().mapNotNull { it.asMap()["name"] as? String } + m.sub("options").keys
        val query = events.isEmpty() && transition.isEmpty() && optionNames.none { it in TRIGGERS }
        return ZdlCommand(
            owner, name, m["paramId"] != null, m.text("parameter"), m["parameterIsOptional"] == true,
            m.text("returnType"), m["returnTypeIsArray"] == true, m["returnTypeIsOptional"] == true,
            events, query, parsed, m.text("javadoc"), adaptersOf(m, restBase),
            (m["rules"] as? List<*>).orEmpty().mapNotNull { it?.toString() },
            (m["errors"] as? List<*>).orEmpty().mapNotNull { it.asMap().text("name") },
            (m["optionsList"] as? List<*>).orEmpty().mapNotNull { raw ->
                val option = raw.asMap()
                val args = option["value"].asMap()
                val target = args.text("command")
                if (option["name"] != "calls" || target == null || !target.contains('.')) null
                else ZdlCall(args.text("zdl"), target.substringBeforeLast('.'), target.substringAfterLast('.'))
            },
            (m["optionsList"] as? List<*>).orEmpty().map { it.asMap() }.let { written ->
                // The parser copies `@rules` into a `policy` that nobody wrote.
                val copied = written.any { it["name"] == "rules" }
                written.filter { it["name"] is String && !(copied && it["name"] == "policy") }
                    .map { ZdlAnnotation(it["name"] as String, it["value"].takeIf { value -> value != true }) }
            },
        )
    }

    private companion object {
        val TRIGGERS = setOf("transition", "listener", "asyncapi", "calls")
        val REST_METHODS = setOf("get", "post", "put", "patch", "delete")

        fun sectionOf(kind: ZdlTypeKind) = when (kind) {
            ZdlTypeKind.ENTITY -> "entities"
            ZdlTypeKind.ENUM -> "enums"
            ZdlTypeKind.INPUT -> "inputs"
            ZdlTypeKind.OUTPUT -> "outputs"
            ZdlTypeKind.EVENT -> "events"
        }

        fun names(value: Any?): List<String> = when (value) {
            is List<*> -> value.mapNotNull { it?.toString() }
            null -> emptyList()
            else -> listOf(value.toString())
        }
    }
}

@Suppress("UNCHECKED_CAST")
private fun Any?.asMap(): Map<String, Any?> = this as? Map<String, Any?> ?: emptyMap()

/** The value of an annotation as text; null for one written without a value (`true`). */
private fun optionText(value: Any?): String? = when (value) {
    null, true -> null
    is Map<*, *> -> value.entries.joinToString(", ") { "${it.key}: ${it.value}" }
    else -> value.toString()
}

private fun Map<String, Any?>.sub(key: String): Map<String, Any?> = this[key].asMap()

private fun Map<String, Any?>.text(key: String): String? = (this[key] as? String)?.takeIf { it.isNotBlank() }
