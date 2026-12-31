package io.zenwave360.language.eventmodeling.navigation

import io.zenwave360.language.eventmodeling.lint.CommandRef
import io.zenwave360.language.eventmodeling.lint.EventRef
import io.zenwave360.language.eventmodeling.lint.Module
import io.zenwave360.language.eventmodeling.lint.ModuleMatch
import io.zenwave360.language.eventmodeling.lint.Modules
import io.zenwave360.language.eventmodeling.lint.Paths
import io.zenwave360.language.eventmodeling.lint.Reactions
import io.zenwave360.language.eventmodeling.lint.SeenBefore
import io.zenwave360.language.eventmodeling.lint.ZdlBlocks
import io.zenwave360.language.eventmodeling.model.EventModelBlock
import io.zenwave360.language.source.SourceRef
import io.zenwave360.language.zdl.ZdlLookup
import io.zenwave360.language.zdl.ZdlMethod
import io.zenwave360.language.zdl.statemachine.ZdlCommandOutcome
import io.zenwave360.language.zdl.statemachine.ZdlCommandOutcomes
import io.zenwave360.language.zdl.view.ZdlCommandToMermaidClassDiagramTransformer
import io.zenwave360.language.zdl.view.ZdlDomain
import io.zenwave360.language.zdl.view.ZdlEventToMermaidClassDiagramTransformer

/** A service of a ZDL. */
internal class Service(val module: Module, val zdl: ZdlLookup, val name: String) {
    private val definition = (zdl.model["services"] as Map<*, *>)[name] as? Map<*, *> ?: emptyMap<Any, Any>()
    private val options = (definition["options"] as? Map<*, *>).orEmpty()

    val description: String? get() = text(definition["javadoc"])
    val aggregates: List<String> get() = (definition["aggregates"] as? List<*>).orEmpty().map { it.toString() }
    val methods: List<ZdlMethod> get() = (definition["methods"] as? Map<*, *>).orEmpty().keys.mapNotNull { zdl.method(name, it.toString()) }

    /** `Coupons`, as the generator names the page of its list. */
    fun pluralOf(aggregate: String): String = (zdl.model.getEntities()[aggregate] as? Map<*, *>)?.get("classNamePlural")?.toString() ?: aggregate

    val hasUi: Boolean get() = "ui" in options

    /** The path of its pages, `/account/bookings`, in parts. */
    val uiPath: List<String>? get() = (options["ui"] as? String)?.let(::pathParts)

    override fun equals(other: Any?) = other is Service && other.module === module && other.name == name

    override fun hashCode() = name.hashCode()
}

/** A command or a query of an event model or a ZDL, or the [response] of a command. [method] and [ownedBy] are null when it is no method of a ZDL. */
internal class Operation(val module: String?, val name: String, val method: ZdlMethod?, val ownedBy: Service?, val response: ZdlBlocks.Response? = null) {
    val isInZdl: Boolean get() = method != null || response != null

    /** The type that it returns, in the ZDL. */
    val type: String? get() = response?.type ?: method?.returnType
    val service: String? get() = ownedBy?.name
    val id: String = listOfNotNull(module, service, name).joinToString(".")
    val description: String? get() = text((method?.definition ?: response?.let { it.zdl.definitionOf(it.type) })?.get("javadoc"))
    val shown: SeenBefore.Shown? by lazy { (method?.shown ?: response?.let { it.zdl.shownBy(it.type) })?.takeIf { it.complete }?.let(SeenBefore::Shown) }

    val isList: Boolean get() = response?.isList ?: (method?.definition?.get("returnTypeIsArray") == true)
    val takesId: Boolean get() = method != null && (method.definition["paramId"] != null || method.definition["naturalId"] == true)
    val errors: List<String> get() = (method?.definition?.get("errors") as? List<*>).orEmpty().mapNotNull { (it as? Map<*, *>)?.get("name")?.toString() }

    /**
     * Whether the ZDL says that [event] is published when the command does not end well: a `@failure` has it and no `@success`
     * (spec:flows/navigation-map#nav-r25).
     */
    fun isFailure(event: String): Boolean = outcomes.filter { event in it.events }.let { all -> all.isNotEmpty() && all.none { it.success } }

    private val outcomes: List<ZdlCommandOutcome> by lazy { method?.definition?.let { ZdlCommandOutcomes.outcomesOf(it, "") }.orEmpty() }

    private fun annotations(name: String): List<Any?> =
        (method?.definition?.get("optionsList") as? List<*>).orEmpty().mapNotNull { it as? Map<*, *> }.filter { it["name"] == name }.map { it["value"] }

    private fun annotation(name: String, key: String): List<Any?> = annotations(name).mapNotNull { (it as? Map<*, *>)?.get(key) }

    /** The aggregate that it changes, when the ZDL says which (spec:flows/navigation-map#nav-r18). */
    val aggregate: String? get() = method?.entity ?: ownedBy?.aggregates?.singleOrNull()

    /** The states in the `from` of its `@transition`. */
    val states: List<String> get() = annotation("transition", "from").flatMap { if (it is List<*>) it else listOf(it) }.map { it.toString() }.distinct()

    val onSuccess: String? get() = annotation("ui", "onSuccess").firstOrNull()?.toString()

    fun onFailure(error: String): String? = annotation("ui", "onFailure").firstNotNullOfOrNull { (it as? Map<*, *>)?.get(error) }?.toString()

    /**
     * Whether it only reads. A ZDL does not say it, so it is what changes nothing by its events, its states or its verb. One with an
     * input that returns an entity is taken as the command that makes it, unless it is a `@get`, and so is one that is not named as a
     * query, `approveOrder(id) Order`.
     */
    val isQuery: Boolean get() {
        val returned = method?.returnType ?: return false
        if (method.events.isNotEmpty() || method.hasTransition || method.listensTo.isNotEmpty()) return false
        if (listOf("put", "patch", "delete").any { annotations(it).isNotEmpty() }) return false
        if (isGet || isList || ownedBy?.zdl?.isEntity(returned) != true) return true
        return annotations("post").isEmpty() && method.definition["parameter"] == null && Names.isQuery(name)
    }

    val isGet: Boolean get() = annotations("get").isNotEmpty()

    val isWrite: Boolean get() = listOf("post", "put", "patch", "delete").any { annotations(it).isNotEmpty() }

    val isPaginated: Boolean get() = annotations("paginated").isNotEmpty()

    /** What each of its `@ui` says. */
    val ui: List<Any?> get() = annotations("ui")

    override fun equals(other: Any?) = other is Operation && other.id == id

    override fun hashCode() = id.hashCode()
}

/** Everything that the map takes from the ZDLs. */
internal class NavigationZdls(private val modules: Modules, models: List<NavigationModel>, private val reactions: Reactions) {

    /**
     * The name of each module that the event models use: the longest that they write, so that `Checkout` in one format and
     * `OrdersCheckout` in another are one.
     */
    private val lanes: List<Pair<String, ModuleMatch.Found>> = models.flatMap { it.references.values }.map { it.module }.distinct()
        .mapNotNull { written -> (modules.findLane(written) as? ModuleMatch.Found)?.let { written to it } }

    /** An aggregate is no name of its module, unless that is written before it. */
    private val names: Map<Module, String> = lanes.mapNotNull { (written, lane) -> (if (lane.aggregate == null) written else lane.prefix)?.let { lane.module to Names.id(it) } }
        .groupBy({ it.first }, { it.second }).mapValues { (_, written) -> written.sorted().maxBy { it.length } }

    private val inModels: Set<Module> = lanes.map { it.second.module }.toSet()

    private val operations = mutableMapOf<CommandRef, Operation>()

    private fun nameOf(module: Module): String = names[module]
        ?: module.name.split(':').filter { it.isNotEmpty() }.map(Names::id).ifEmpty { listOf(module.name) }.let { parts -> parts.last().takeIf { it !in names.values } ?: parts.joinToString("") }

    /** What a command or a view is, in a ZDL or as it is written. */
    fun operation(model: NavigationModel, block: EventModelBlock, context: String?): Operation {
        val method = model.blocks.methods[block.id]
        if (method != null) return operations.getOrPut(method.ref) { operation(Service(method.ref.module, method.ref.module.zdl!!, method.zdl.owner), method.zdl) }
        val reference = model.references[block.id]
        model.blocks.responses[block.id]?.let { return Operation(nameOf(it.module), it.type, null, null, it) }
        return Operation((reference?.module ?: context)?.let { known(it) }, reference?.name ?: block.name, null, null)
    }

    private fun operation(service: Service, method: ZdlMethod) = Operation(nameOf(service.module), method.name, method, service)

    private fun known(module: String): String = (modules.findLane(module) as? ModuleMatch.Found)?.let { if (it.aggregate == null) names[it.module] else nameOf(it.module) } ?: Names.id(module)

    /** An event, by its module and its name. */
    fun event(model: NavigationModel, block: EventModelBlock.Event): String {
        val module = model.blocks.events[block.id]?.let { nameOf(it.module) } ?: (model.references[block.id]?.module ?: block.context)?.let(::known)
        return listOfNotNull(module, model.references[block.id]?.name ?: block.name).joinToString(".")
    }

    /** The name of the module of an event, as it is in its id. */
    fun moduleOf(model: NavigationModel, block: EventModelBlock.Event): String? = event(model, block).substringBeforeLast('.', "").ifEmpty { null }

    private val domains = mutableMapOf<Module, ZdlDomain?>()

    private fun domainOf(module: Module): ZdlDomain? = domains.getOrPut(module) { module.zdl?.let { ZdlDomain(it.model) } }

    /** spec:dsl-kotlin/zdl-diagrams#zd-r1, of a command or a query. */
    fun diagramOf(operation: Operation): String? {
        val service = operation.ownedBy ?: return null
        val domain = domainOf(service.module) ?: return null
        return ZdlCommandToMermaidClassDiagramTransformer { api -> reactions.moduleOf(service.module, api)?.let(::domainOf) }.transform(domain, service.name, operation.name)?.mermaid
    }

    /** spec:dsl-kotlin/zdl-diagrams#zd-r2 */
    fun diagramOf(event: EventRef): String? = domainOf(event.module)?.let { ZdlEventToMermaidClassDiagramTransformer().transform(it, event.name) }

    fun placeOf(event: EventRef): NavigationPlace? = event.module.zdl?.let { place(event.module, it, "events.${event.name}.name") }

    fun fieldsOf(event: EventRef): List<NavigationField> = event.module.zdl?.let { fieldsOf(it, event.name) }.orEmpty()

    fun descriptionOf(event: EventRef): String? = text(event.module.zdl?.definitionOf(event.name)?.get("javadoc"))

    /** What the ZFLs and the ZDLs do with [event] (spec:flows/navigation-map#nav-r20): the flows that start with it, the ones that wait for it, and the listeners. */
    fun reactionsTo(event: EventRef): List<NavigationReaction> {
        val inFlows = reactions.flowsWith(event).flatMap { of ->
            fun reaction(kind: NavigationReactionKind, command: String?, at: SourceRef) =
                NavigationReaction(kind, of.flow.name, null, null, command, NavigationPlace(of.file, at.line, at.column, at.column))
            of.starts.map { reaction(NavigationReactionKind.START, null, it.sourceRef) } +
                of.policies.map { reaction(if (it.fromTimerBlock) NavigationReactionKind.TIMER else NavigationReactionKind.WHEN, it.command, it.sourceRef) }
        }
        val listeners = reactions.listenersTo(event).mapNotNull { command ->
            val zdl = command.module.zdl ?: return@mapNotNull null
            place(command.module, zdl, "services.${command.service}.methods.${command.name}.name")
                ?.let { NavigationReaction(NavigationReactionKind.LISTENER, null, nameOf(command.module), command.service, command.name, it) }
        }
        return inFlows.distinct().sortedBy { it.kind } + listeners
    }

    /** False when neither [command] nor anything after it emits [event]. */
    fun mayLeadTo(command: CommandRef?, event: EventRef?): Boolean = command == null || event == null || reactions.leadsTo(command, event) != false

    /** The queries of the details of a list, or of the lists inside what [view] returns (spec:flows/navigation-map#nav-r5, nav-r16). */
    fun detailsOf(view: Operation): List<Operation> {
        val service = view.ownedBy?.takeIf { it.hasUi } ?: return emptyList()
        val types = if (view.isList) listOf(view.method?.returnType) else outputOf(view).filter { it.isList }.map { it.type }
        return types.filterNotNull().distinct().mapNotNull { type -> detailOf(service, type) }
    }

    private fun detailOf(service: Service, type: String): Operation? = service.methods.map { operation(service, it) }
        .filter { it.takesId && !it.isList && it.isQuery && (it.isGet || Names.isQuery(it.name)) && it.method?.returnType == type }
        .minWithOrNull(compareBy({ !it.isGet }, { it.method?.definition?.get("parameter") != null }))

    fun placeOf(operation: Operation): NavigationPlace? = operation.ownedBy?.let { place(it, "${location(operation)}.name") }
        ?: operation.response?.let { response -> listOf("entities", "inputs", "outputs").firstNotNullOfOrNull { place(response.module, response.zdl, "$it.${response.type}.name") } }

    private fun location(operation: Operation) = "services.${operation.service}.methods.${operation.name}"

    /** The text that makes [command] go to [page] (spec:flows/navigation-map#nav-r17); null when there is no place for it. */
    fun fix(command: Operation, page: String): NavigationFix? {
        val file = command.ownedBy?.module?.file ?: return null
        val edit = file.content?.let { OnSuccessEdit(it, command.ownedBy.zdl.model.getLocations(), location(command), command.ui).to(page) } ?: return null
        return NavigationFix("Write @ui(onSuccess: \"$page\") in '${command.name}'", file.path, listOf(edit))
    }

    private fun place(service: Service, location: String): NavigationPlace? = place(service.module, service.zdl, location)

    private fun place(module: Module, zdl: ZdlLookup, location: String): NavigationPlace? {
        val at = zdl.model.getLocations()[location] as? IntArray ?: return null
        return NavigationPlace(module.file!!.path, at[2], at[3] + 1, at[5] + 1)
    }

    fun inputOf(operation: Operation): List<NavigationField> {
        val method = operation.method ?: return emptyList()
        val zdl = operation.ownedBy!!.zdl
        val definitions = (method.definition["parameter"] as? String)?.let(zdl::fieldsOf).orEmpty().associate { it.name to it.definition }
        return method.input.map { field(zdl, it.name, it.type, it.isArray, it.required, definitions[it.name]) }
    }

    fun outputOf(operation: Operation): List<NavigationField> {
        val zdl = operation.response?.zdl ?: operation.ownedBy?.zdl ?: return emptyList()
        return operation.type?.let { fieldsOf(zdl, it) }.orEmpty()
    }

    private fun fieldsOf(zdl: ZdlLookup, type: String, isInList: Boolean = false): List<NavigationField> = zdl.fieldsOf(type).map { (name, definition) ->
        val isRequired = (definition["validations"] as? Map<*, *>)?.containsKey("required") == true
        field(zdl, name, definition["type"] as? String, definition["isArray"] == true, isRequired, definition, isInList)
    }

    private fun field(zdl: ZdlLookup, name: String, type: String?, isList: Boolean, required: Boolean, definition: Map<*, *>?, isInList: Boolean = false): NavigationField {
        val columns = if (isList && !isInList && type != null) fieldsOf(zdl, type, isInList = true) else emptyList()
        val values = ((zdl.model.getEnums()[type] as? Map<*, *>)?.get("values") as? Map<*, *>).orEmpty().keys.map { it.toString() }
        return NavigationField(name, Names.title(name), type, isList, required, values, text(definition?.get("javadoc")), columns)
    }

    /** Whether nobody can know [field] by heart (spec:flows/navigation-map#nav-r7). What is chosen among a few is not so, whatever its name. */
    fun hasToBeShown(operation: Operation, field: NavigationField): Boolean = when {
        field.values.isNotEmpty() || field.type == "Boolean" -> false
        field.name == "id" || KEY.containsMatchIn(field.name) -> true
        else -> field.type != null && operation.ownedBy?.zdl?.isEntity(field.type) == true
    }

    fun descriptionOfError(operation: Operation, error: String): String? = text((operation.ownedBy?.zdl?.model?.getOutputs()?.get(error) as? Map<*, *>)?.get("javadoc"))

    /**
     * What is not in [used] of the services with `@ui`, without what runs by itself (spec:flows/navigation-map#nav-r8). The host may offer the ZDLs of several
     * systems, so the modules are those that the event models use and the ones in a folder with them.
     */
    fun unused(used: Set<Operation>): List<NavigationUnused> {
        val folders = inModels.mapNotNull { it.file?.path }.map(::folder).toSet()
        return modules.all.filter { module -> module in inModels || module.file?.path?.let(::folder) in folders && modules.find(module.name) is ModuleMatch.Found }
            .flatMap { module ->
                val zdl = module.zdl ?: return@flatMap emptyList()
                (zdl.model["services"] as? Map<*, *>).orEmpty().keys.map { Service(module, zdl, it.toString()) }.filter { it.hasUi }
            }
            .mapNotNull { service ->
                val others = service.methods.map { operation(service, it) }
                    .filter { it !in used && !reactions.runsByItself(CommandRef(service.module, service.name, it.name)) }
                    .map { NavigationUnusedOperation(it.name, Names.title(it.name), it.description, it.isQuery) }
                if (others.isEmpty()) null else NavigationUnused("${nameOf(service.module)}.${service.name}", nameOf(service.module), service.name, service.description, others, place(service, "services.${service.name}.name"))
            }
            .sortedWith(compareBy({ it.module }, { it.zdl?.line }))
    }

    private fun folder(path: String): String = Paths.key(path).substringBeforeLast('/', "")

    private companion object {
        val KEY = Regex("[a-z0-9](Id|Ids|Version)$")
    }
}

internal fun text(value: Any?): String? = value?.toString()?.trim()?.ifEmpty { null }

internal fun pathParts(path: String): List<String> = path.substringBefore('?').split('/').filter { it.isNotEmpty() }

/** One with an id of its own, not written inside a field. */
private fun ZdlLookup.isEntity(type: String): Boolean {
    val entity = model.getEntities()[type] as? Map<*, *> ?: return false
    return (entity["options"] as? Map<*, *>)?.get("embedded") != true
}
