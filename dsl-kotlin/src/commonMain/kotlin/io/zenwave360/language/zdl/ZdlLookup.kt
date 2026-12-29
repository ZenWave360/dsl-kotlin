package io.zenwave360.language.zdl

import io.zenwave360.language.zdl.statemachine.ZdlCommandOutcomes
import io.zenwave360.language.zdl.statemachine.ZdlStateMachines

/**
 * What a parsed ZDL says of a service, a method or an event by its name, for the checks that cross other models with it
 * (spec:flows/event-modeling#em-r7).
 */
class ZdlLookup(val model: ZdlModel) {

    /** The `id` of the `config` of the ZDL. */
    val id: String? get() = (model["config"] as? Map<*, *>)?.get("id") as? String

    /** Whether the text could not be read as a ZDL. A ZDL with semantic problems only can still be looked up. */
    val hasSyntaxErrors: Boolean get() = model.getProblems().any { it["path"] == "syntax" || it["path"] == "parser" }

    private val services: Map<*, *> get() = (model["services"] as? Map<*, *>).orEmpty()

    fun hasService(name: String): Boolean = name in services

    fun hasEvent(name: String): Boolean = name in model.getEvents()

    fun method(service: String, name: String): ZdlMethod? = methods(service, name).firstOrNull()

    /** The methods called [name] of [service], or of every service when it is null, in the order of the ZDL. */
    fun methods(service: String?, name: String): List<ZdlMethod> =
        services.filterKeys { service == null || it == service }.mapNotNull { (owner, value) -> method(owner.toString(), value as? Map<*, *>, name) }

    /** Every method of every service. */
    fun methods(): List<ZdlMethod> = services.flatMap { (owner, value) ->
        val service = value as? Map<*, *>
        (service?.get("methods") as? Map<*, *>).orEmpty().keys.mapNotNull { method(owner.toString(), service, it.toString()) }
    }

    private fun method(owner: String, service: Map<*, *>?, name: String): ZdlMethod? {
        val method = (service?.get("methods") as? Map<*, *>)?.get(name) as? Map<*, *> ?: return null
        val aggregates = (service["aggregates"] as? List<*>).orEmpty().map { it.toString() }
        return ZdlMethod(this, owner, name, method, ZdlStateMachines.targetEntity(model, aggregates, method))
    }

    /** The aggregates that [service] is for, by the name that it writes and, for an `aggregate` block, its root entity too. */
    fun aggregatesOf(service: String): List<String> = ((services[service] as? Map<*, *>)?.get("aggregates") as? List<*>).orEmpty().map { it.toString() }
        .flatMap { listOfNotNull(it, (model.getAggregates()[it] as? Map<*, *>)?.get("aggregateRoot") as? String) }.distinct()

    /** The services and the aggregates that each one is for. */
    val aggregatesByService: Map<String, List<String>> by lazy { services.keys.map { it.toString() }.associateWith(::aggregatesOf) }

    /** Whether [name] is an entity, an input or an output, which a method may return. */
    fun hasType(name: String): Boolean = listOf(model.getEntities(), model.getInputs(), model.getOutputs()).any { name in it }

    /** An entity, an input, an output or an event, as the parser gives it. */
    fun definitionOf(type: String): Map<*, *>? = type(type)

    /** The commands called [name] of the `aggregate` blocks. */
    fun aggregateCommands(name: String): List<ZdlMethod> = model.getAggregates().mapNotNull { (owner, value) ->
        val aggregate = value as? Map<*, *> ?: return@mapNotNull null
        val command = (aggregate["commands"] as? Map<*, *>)?.get(name) as? Map<*, *> ?: return@mapNotNull null
        ZdlMethod(this, owner, name, command, aggregate["aggregateRoot"] as? String)
    }

    /** The file that the `zdl` api called [api] points to, as it is written. */
    fun zdlUri(api: String): String? = ((model["apis"] as? Map<*, *>)?.get(api) as? Map<*, *>)?.get("uri") as? String

    /** The entity, input, output or event called [name]. */
    internal fun type(name: String): Map<*, *>? =
        listOf(model.getEntities(), model.getInputs(), model.getOutputs(), model.getEvents()).firstNotNullOfOrNull { it[name] as? Map<*, *> }

    /**
     * The fields of [type], with those of `@copy(X)`: X's come first, and an own one with the same name takes the place of the copied
     * one. Relationships are not copied. X may be any entity, input, output or event of the ZDL, with copies of its own; one that is
     * not there, an enum or a cycle gives nothing.
     */
    fun fieldsOf(type: String): List<ZdlTypeField> = fieldsOf(type, emptySet()).values.toList()

    /** The type of [field] of [type], its own or copied. */
    internal fun fieldType(type: String, field: String): String? = fieldsOf(type).firstOrNull { it.name == field }?.definition?.get("type") as? String

    private fun fieldsOf(type: String, copying: Set<String>): Map<String, ZdlTypeField> {
        val definition = type(type) ?: return emptyMap()
        val fields = linkedMapOf<String, ZdlTypeField>()
        val copies = when (val copy = (definition["options"] as? Map<*, *>)?.get("copy")) {
            null -> emptyList()
            is List<*> -> copy.mapNotNull { it?.toString() }
            else -> listOf(copy.toString())
        }
        copies.filterNot { it == type || it in copying }.forEach { source ->
            fieldsOf(source, copying + type).forEach { (name, field) -> fields[name] = field.copy(isCopied = true) }
        }
        (definition["fields"] as? Map<*, *>).orEmpty().forEach { (name, field) ->
            fields[name.toString()] = ZdlTypeField(name.toString(), field as? Map<*, *> ?: emptyMap<Any, Any>(), isCopied = false)
        }
        return fields
    }

    /** The data that something of [type] has; none when it is null. */
    fun shownBy(type: String?): ZdlShownData {
        val fields = mutableSetOf<String>()
        val identified = mutableSetOf<String>()
        val seen = mutableSetOf<String>()
        fun read(type: String) {
            if (type(type) == null || !seen.add(type)) return
            val ofType = fieldsOf(type)
            val isIdentified = isIdentified(type)
            if (isIdentified) identified += type
            fields += ofType.map { it.name }.filterNot { isIdentified && it == "id" }
            ofType.forEach { field -> (field.definition["type"] as? String)?.let(::read) }
        }
        type?.let(::read)
        return ZdlShownData(fields, identified, complete = type == null || seen.isNotEmpty())
    }

    /** Whether [type] is an entity with an id of its own: not one written inside a field. */
    internal fun isIdentified(type: String): Boolean {
        val entity = model.getEntities()[type] as? Map<*, *> ?: return false
        return (entity["options"] as? Map<*, *>)?.get("embedded") != true
    }
}

/** A field of a type, its [definition] as the parser gives it. */
data class ZdlTypeField(val name: String, val definition: Map<*, *>, val isCopied: Boolean)

/** A field of an input, or the `id` that a method takes, whose [type] is null: the ZDL does not give it one. */
data class ZdlInputField(val name: String, val type: String?, val isArray: Boolean, val required: Boolean) {
    /** As it is written in a ZDL: `String`, `LocalDate[]`. */
    val typeName: String? get() = type?.let { if (isArray) "$it[]" else it }
}

/** An event that a method has in a `@listener`, with the name in `apis` of its ZDL when it is of another module. */
data class ZdlListenedEvent(val event: String, val api: String?)

/** A command that a method has in a `@calls`, with the name in `apis` of its ZDL when it is of another module. */
data class ZdlCalledCommand(val service: String?, val command: String, val api: String?)

/**
 * The data that a method returns: the [fields] of its return type and of the types inside it, and the entities whose id is there.
 * Not [complete] when the ZDL does not define the return type, so what it has is not known.
 */
data class ZdlShownData(val fields: Set<String>, val identified: Set<String>, val complete: Boolean) {

    /**
     * Whether [field] is there. `bookingId` and the `id` of a Booking are the same datum, so for an `id` [idOf] is its entity;
     * any id will do when it is null. With `bookingId` there, a list of them, `bookingIds`, can be made.
     */
    fun shows(field: String, idOf: String? = null): Boolean = when {
        field in fields -> true
        field.endsWith("Ids") -> shows(field.dropLast(1))
        field != "id" -> identified.any { idName(it) == field }
        idOf == null -> identified.isNotEmpty()
        else -> idOf in identified || idName(idOf) in fields
    }

    private fun idName(entity: String) = entity.replaceFirstChar { it.lowercase() } + "Id"
}

/** A service method, or a command of an `aggregate` block, of a ZDL. [entity] is the one it changes, when the ZDL says it. */
class ZdlMethod internal constructor(
    private val zdl: ZdlLookup,
    /** The service, or the aggregate. */
    val owner: String,
    val name: String,
    /** As the parser gives it. */
    val definition: Map<*, *>,
    val entity: String?,
) {
    private val options: List<Map<*, *>> get() = (definition["optionsList"] as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }

    private fun optionValues(name: String): List<Map<*, *>> = options.filter { it["name"] == name }.mapNotNull { it["value"] as? Map<*, *> }

    val returnType: String? get() = definition["returnType"] as? String

    val hasTransition: Boolean get() = options.any { it["name"] == "transition" }

    /** The events of `withEvents`, each alternative included. */
    val withEvents: List<String> get() = ZdlCommandOutcomes.withEventsOf(definition)

    /** The events it can emit: those of `withEvents` and those of its outcomes (spec:dsl-kotlin/command-outcomes#co-r4). */
    val events: List<String> get() = (withEvents + ZdlCommandOutcomes.outcomesOf(definition, "").flatMap { it.events }).distinct()

    val listensTo: List<ZdlListenedEvent> get() = optionValues("listener").mapNotNull { listener ->
        listener["event"]?.let { ZdlListenedEvent(it.toString(), listener["zdl"]?.toString()) }
    }

    val calls: List<ZdlCalledCommand> get() = optionValues("calls").mapNotNull { call ->
        val command = call["command"]?.toString() ?: return@mapNotNull null
        ZdlCalledCommand(command.substringBeforeLast('.', "").ifEmpty { null }, command.substringAfterLast('.'), call["zdl"]?.toString())
    }

    private val parameterType: Map<*, *>? get() = (definition["parameter"] as? String)?.let { zdl.type(it) }

    /** Whether [input] is all it takes: false when the ZDL does not define the type of its parameter. */
    val inputComplete: Boolean get() = definition["parameter"] == null || parameterType != null

    /** What it takes: `id`, when it does, and the fields of its input or entity type. */
    val input: List<ZdlInputField> get() {
        val id = if (definition["paramId"] == null) null else ZdlInputField("id", null, isArray = false, required = definition["paramIdIsOptional"] != true)
        val fields = (definition["parameter"] as? String)?.let(zdl::fieldsOf).orEmpty().map { (name, field) ->
            ZdlInputField(
                name = name,
                type = field["type"] as? String,
                isArray = field["isArray"] == true,
                required = definition["parameterIsOptional"] != true && (field["validations"] as? Map<*, *>)?.containsKey("required") == true,
            )
        }
        return (listOfNotNull(id) + fields).distinctBy { it.name }
    }

    /** The entity that the `id` it takes is of, when the ZDL says it. */
    val idOf: String? get() =
        (options.firstOrNull { it["name"] == "entityForId" }?.get("value") as? String) ?: entity ?: returnType?.takeIf { zdl.isIdentified(it) }

    val shown: ZdlShownData get() = zdl.shownBy(returnType)

    /** Whether [type] is what it returns, or one of the others of its result union. */
    fun returns(type: String): Boolean = type == returnType || (definition["errors"] as? List<*>).orEmpty().any { (it as? Map<*, *>)?.get("name") == type }
}
