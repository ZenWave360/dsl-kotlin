package io.zenwave360.language.docs.dossier

import io.zenwave360.language.docs.DocsSource
import io.zenwave360.language.docs.DossierProblem
import io.zenwave360.language.docs.DossierProblemKind
import io.zenwave360.language.docs.DossierSeverity
import io.zenwave360.language.docs.DossierSince
import io.zenwave360.language.docs.SourceKind
import io.zenwave360.language.docs.internal.asList
import io.zenwave360.language.docs.internal.asMap
import io.zenwave360.language.docs.internal.problemText
import io.zenwave360.language.docs.internal.resolveRuleRef
import io.zenwave360.language.docs.internal.ruleKey
import io.zenwave360.language.docs.pages.FlowDocument
import io.zenwave360.language.docs.pages.ZdlDocument
import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.zdl.statemachine.ZdlStateMachines
import io.zenwave360.language.zdl.view.CommandAdapter
import io.zenwave360.language.zdl.view.AggregateLifecycle
import io.zenwave360.language.zdl.view.ZdlAggregate
import io.zenwave360.language.zdl.view.ZdlAggregateToMermaidClassDiagramTransformer
import io.zenwave360.language.zdl.view.ZdlLifecycleToMermaidStateDiagramTransformer
import io.zenwave360.language.zdl.view.ZdlCommand
import io.zenwave360.language.zdl.view.ZdlDomain
import io.zenwave360.language.zdl.view.ZdlRule
import io.zenwave360.language.zdl.view.ZdlType
import io.zenwave360.language.zdl.view.ZdlTypeKind
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.calls

/** The kinds of elements that a dossier compares, with how each group is called, in the order of the document. */
internal enum class ElementKind(val title: String) {
    USE_CASE("Use cases"), EVENT_MODEL("Event models"), FLOW("Flows"), COMMAND("Commands"), AGGREGATE("Aggregates"),

    /** An entity that no aggregate has. */
    ENTITY("Entities"),
    EVENT("Events"), RULE("Rules"),
}

/** An element of the design of a ZDL. [name] is the exact one in its file, with its service, and [label] the one to read. */
internal class DesignElement(val id: String, val kind: ElementKind, val name: String, val label: String)

/** A bounded context: a ZDL with its elements by id. */
internal class Context(val source: DocsSource) {
    val document = ZdlDocument(source)
    val domain = ZdlDomain(document.model)
    val id: String get() = source.path
    val title: String get() = document.title ?: source.path

    /** The methods of the services, then the commands of the `aggregate` blocks. */
    val commands: List<ZdlCommand> = domain.services.flatMap { it.methods } + domain.aggregates.flatMap { it.commands }
    private val repeated: Set<String> = commands.groupBy { it.name }.filterValues { it.size > 1 }.keys
    val aggregates: List<ZdlAggregate> = domain.aggregates.filter { domain.kindOf(it.root) == ZdlTypeKind.ENTITY }

    /** The entities that no aggregate reaches. */
    val entities: List<ZdlType> = domain.aggregates.flatMap { a -> domain.reachableFrom(a.root).entities + a.root }.toSet().let { inside ->
        domain.types.values.filter { it.kind == ZdlTypeKind.ENTITY && !it.embedded && it.name !in inside }
    }
    private val entityNames: Set<String> = entities.map { it.name }.toSet()
    val events: List<ZdlType> = domain.events
    val rules: List<ZdlRule> = domain.rules

    /** The name of a command, with its service when another service has one with the same name. */
    fun name(c: ZdlCommand): String = if (c.name in repeated) "${c.owner}.${c.name}" else c.name

    /** The annotations of a command as the parser gives them: `name` and `value`. */
    fun annotations(c: ZdlCommand): List<Map<String, Any?>> = method(c)["optionsList"].asList().map { it.asMap() }

    /** A command as the parser gives it. */
    fun method(c: ZdlCommand): Map<String, Any?> =
        (document.model["services"].asMap()[c.owner].asMap()["methods"].asMap()[c.name] ?: document.model["aggregates"].asMap()[c.owner].asMap()["commands"].asMap()[c.name]).asMap()

    /**
     * The aggregates a command touches (spec:flows/dossier#dos-r7): the block it is in, or the ones it returns or takes and the one that
     * it changes for the state machines of the ZDL. When the model does not say, all the ones of its service.
     */
    private fun aggregatesOf(c: ZdlCommand): List<ZdlAggregate> {
        val service = domain.services.firstOrNull { it.name == c.owner } ?: return domain.aggregates.filter { it.name == c.owner }
        val names = typesOf(c) + listOfNotNull(ZdlStateMachines.targetEntity(document.model, service.aggregates, method(c)))
        return domain.aggregates.filter { it.name in names || it.root in names }.ifEmpty { if (names.any { it in entityNames }) emptyList() else domain.aggregatesOf(service) }
    }

    /** As [aggregatesOf], the entities without an aggregate that a command touches. */
    private fun entitiesOf(c: ZdlCommand): List<String> {
        val touched = typesOf(c).filter { it in entityNames }.distinct()
        val service = domain.services.firstOrNull { it.name == c.owner }
        if (touched.isNotEmpty() || service == null) return touched
        return if (aggregatesOf(c) == domain.aggregatesOf(service)) service.aggregates.filter { it in entityNames } else emptyList()
    }

    private fun typesOf(c: ZdlCommand): List<String> = listOfNotNull(c.returnType, c.parameter) + c.errors

    fun commandId(c: ZdlCommand) = "$id#commands.${c.owner}.${c.name}"
    fun aggregateId(a: ZdlAggregate) = "$id#aggregates.${a.name}"
    fun entityId(entity: String) = "$id#entities.$entity"
    fun eventId(event: String) = "$id#events.$event"
    /** The line where an element is declared, by its id. */
    fun lineOf(elementId: String): Int? {
        val name = elementId.removePrefix("$id#").substringAfter('.')
        val path = when (elementId.removePrefix("$id#").substringBefore('.')) {
            "commands" -> {
                val (owner, command) = name.substringBefore('.') to name.substringAfter('.')
                if (domain.services.any { it.name == owner }) "services.$owner.methods.$command" else "aggregates.$owner.commands.$command"
            }
            "aggregates" -> if (name in document.model["aggregates"].asMap()) "aggregates.$name" else "entities.$name"
            // The parser keeps the place of the name of an event, not of the event.
            "events" -> "events.$name.name"
            else -> "entities.$name"
        }
        return document.model.lineOf(path)
    }

    fun ruleId(r: ZdlRule) = "$id#rules.${ruleKey(r.aggregate, r.name)}"

    /** The commands, aggregates, entities and events by id, without the rules, which are not drawn. */
    val design: Map<String, DesignElement> by lazy {
        (commands.map { DesignElement(commandId(it), ElementKind.COMMAND, "${it.owner}.${it.name}", name(it)) } +
            aggregates.map { DesignElement(aggregateId(it), ElementKind.AGGREGATE, it.name, it.name) } +
            entities.map { DesignElement(entityId(it.name), ElementKind.ENTITY, it.name, it.name) } +
            events.map { DesignElement(eventId(it.name), ElementKind.EVENT, it.name, it.name) }).associateBy { it.id }
    }
    val allIds: List<String> by lazy { design.keys.toList() + rules.map(::ruleId) }

    /** The lifecycle of each aggregate that has one with transitions, by its name. */
    val lifecycles: Map<String, AggregateLifecycle> by lazy { ZdlLifecycleToMermaidStateDiagramTransformer().transform(domain).associateBy { it.aggregate } }

    /** The class diagram of each aggregate whose root is an entity, by its name. */
    val classDiagrams: Map<String, String> by lazy { ZdlAggregateToMermaidClassDiagramTransformer().transform(domain).aggregates.associate { it.aggregate to it.mermaid } }

    /** The entities that are an element of their own. */
    val ownEntry: Set<String> by lazy { domain.aggregateRoots + entityNames }

    /** [type] and the types that its fields reach and that are no element of their own: they are part of it. */
    fun typesInside(type: String): List<String> {
        val found = linkedSetOf(type)
        val waiting = ArrayDeque(found.toList())
        while (waiting.isNotEmpty()) {
            val current = waiting.removeFirst()
            for (field in domain.fieldsOf(current) + domain.relationshipFieldsOf(current)) {
                if (field.type !in ownEntry && domain.kindOf(field.type) != null && found.add(field.type)) waiting += field.type
            }
        }
        return found.toList()
    }

    /** The elements that show each type that is no element itself, such as an enum. */
    private val shownBy: Map<String, List<String>> by lazy {
        val shown = aggregates.map { aggregateId(it) to listOf(it.root) } + entities.map { entityId(it.name) to listOf(it.name) } + events.map { eventId(it.name) to listOf(it.name) } +
            commands.map { command -> commandId(command) to typesOf(command).filter { it !in ownEntry } }
        shown.flatMap { (id, types) -> types.flatMap(::typesInside).distinct().map { it to id } }.groupBy({ it.first }, { it.second })
    }

    /** What a command brings: itself, the aggregates it touches, the events it emits and the rules on them. */
    fun reach(command: ZdlCommand): List<String> {
        val names = rules.map { it.aggregate to it.name }
        val applied = command.rules.mapNotNull { resolveRuleRef(it, names) }.toSet()
        val events = command.eventNames.filter { domain.kindOf(it) == ZdlTypeKind.EVENT }.map(::eventId)
        return listOf(commandId(command)) + events + aggregatesOf(command).flatMap(::reach) + entitiesOf(command).flatMap(::reachEntity) +
            rules.filter { it.aggregate == null || ruleKey(it.aggregate, it.name) in applied }.map(::ruleId)
    }

    fun reach(aggregate: ZdlAggregate): List<String> =
        listOf(aggregateId(aggregate)) + rules.filter { it.aggregate == aggregate.name || it.aggregate == aggregate.root }.map(::ruleId)

    private fun reachEntity(entity: String): List<String> = listOf(entityId(entity)) + rules.filter { it.aggregate == entity }.map(::ruleId)

    /** The elements with a [name], and a type with it, which is no element itself, with the ones that show it (spec:flows/dossier#dos-r12). */
    fun named(name: String): List<String> =
        aggregates.filter { it.name == name || it.root == name }.map(::aggregateId) + events.filter { it.name == name }.map { eventId(name) } +
            commands.filter { it.name == name }.map(::commandId) + listOfNotNull(domain.types[name]?.let { if (name in entityNames) entityId(name) else "$id#types.$name" }) + shownBy[name].orEmpty().filter { name !in entityNames && events.none { e -> e.name == name } && aggregates.none { a -> a.root == name } }

    /** What a short name (spec:flows/dossier#dos-r3) names, one entry per element that has it. */
    fun find(name: String): List<List<String>> {
        val owner = name.substringBefore('.')
        val member = name.substringAfter('.', "")
        val found = mutableListOf<List<String>>()
        domain.services.filter { it.name == owner }.forEach { service ->
            if (member.isEmpty()) found += service.methods.flatMap(::reach) else service.methods.filter { it.name == member }.forEach { found += reach(it) }
        }
        if (member.isEmpty() || domain.fieldsOf(owner).any { it.name == member }) {
            when (domain.kindOf(owner)) {
                ZdlTypeKind.EVENT -> found += listOf(eventId(owner))
                ZdlTypeKind.ENTITY -> {
                    val roots = aggregates.filter { it.root == owner }.ifEmpty { aggregates.filter { owner in domain.reachableFrom(it.root).entities } }
                    if (roots.isNotEmpty()) found += roots.flatMap(::reach) else if (owner in entityNames) found += reachEntity(owner)
                }
                else -> {}
            }
            if (member.isEmpty()) aggregates.filter { it.name == owner && it.root != owner }.forEach { found += reach(it) + it.commands.flatMap(::reach) }
        }
        domain.aggregates.filter { it.name == owner }.flatMap { it.commands }.filter { it.name == member }.forEach { found += reach(it) }
        return found
    }
}

/**
 * A command of a flow, with the one of the ZDL when its system has a ZDL among the sources. [candidates] are the ones with its name,
 * of which the flow does not say which when there are several and no [command].
 */
internal class FlowCommand(val name: String, val system: String?, val context: Context?, val command: ZdlCommand?, val candidates: List<ZdlCommand>)

/**
 * A flow of a ZFL file, and the contexts of its systems. Its [id] has its name, `flows/buy.zfl#BuyFlow`, so it does not depend on the
 * other flows of the file; a file whose flows cannot be read is one flow with the id of the file.
 */
internal class Flow(val document: FlowDocument, val id: String, contexts: List<Context>, paths: Paths) {
    val source: DocsSource get() = document.source
    val flow: ZflFlow? = document.rendered?.flow
    val name: String get() = flow?.name ?: source.path
    val title: String get() = flow?.let { Names.flowTitle(it.name) } ?: source.path

    /** The files that the `@zdl` of each system names: the first that is there is the one. */
    val files: Map<String, List<String>>

    /** The context of each system: the file of its `@zdl`, or without one the only ZDL that has one of its services. */
    val systems: Map<String, Context?>

    /** The commands that the `systems` block lists, by system and service. */
    private val listed: Map<String, Map<String, List<String>>>

    val story: FlowStory?

    /** The commands in the order of the happy path, then the others in the order of the file. */
    val commands: List<FlowCommand>

    init {
        val raw = if (flow == null) emptyMap() else document.model["systems"].asMap()
        // A system that only another flow of the file uses is not one of this one.
        val declared = document.rendered?.semantic?.systems.orEmpty().values.let { all -> systemsOf(flow, document.flows, all.map { it.name }).let { own -> all.filter { it.name in own } } }
        files = declared.associate { system -> system.name to files(raw[system.name], source.path, paths) }
        listed = raw.mapValues { (_, system) -> system.asMap()["services"].asMap().mapValues { (_, service) -> strings(service.asMap()["commands"]) } }
        systems = declared.associate { system ->
            val named = files.getValue(system.name)
            system.name to if (named.isNotEmpty()) named.firstNotNullOfOrNull { path -> contexts.firstOrNull { it.id == path } } else contexts.filter { c -> c.domain.services.any { it.name in system.services } }.singleOrNull()
        }
        story = flow?.let { FlowStory(it, document.rendered!!.happy) }
        val others = flow?.commands.orEmpty().flatMap { c -> c.occurrences.ifEmpty { listOf(null) }.map { resolve(c.name, it?.system ?: c.system, (it?.service ?: c.service)?.substringAfterLast('.')) } }
        val called = flow?.commands.orEmpty().flatMap { it.calls() }.mapNotNull { it.target }.map { resolve(it.command, it.system, it.service) }
        commands = (story?.steps.orEmpty().map { command(it.command) } + others + called).distinctBy { Triple(it.name, it.system, it.command?.owner) }
    }

    fun command(command: StoryCommand): FlowCommand = resolve(command.name, command.system, command.service)

    /** Whether another system of the flow has a command with the same name. */
    fun ambiguous(command: FlowCommand): Boolean = commands.any { it.name == command.name && it.system != command.system }

    private fun resolve(name: String, system: String?, service: String?): FlowCommand {
        val context = systems[system]
        val method = name.substringAfterLast('.')
        val candidates = context?.commands.orEmpty().filter { it.name == method }
        val command = candidates.firstOrNull { it.owner == service }
            ?: candidates.filter { method in listed[system]?.get(it.owner).orEmpty() }.singleOrNull()
            ?: candidates.singleOrNull()
        return FlowCommand(method, system, context, command, candidates)
    }

    companion object {
        /** The flows of a file, in its order. */
        fun all(source: DocsSource, contexts: List<Context>, paths: Paths): List<Flow> {
            val first = FlowDocument(source, later = true)
            return ids(source.path, first.flows.map { it.name }.ifEmpty { listOf("") }).mapIndexed { i, id -> Flow(if (i == 0) first else FlowDocument(source, i, later = true), id, contexts, paths) }
        }

        /** The systems, of [all] the ones of its file, that are of [flow]: one that only another of the [flows] uses is not. */
        fun systemsOf(flow: ZflFlow?, flows: List<ZflFlow>, all: Collection<String>): Set<String> =
            all.toSet() - (flows.filter { it.name != flow?.name }.flatMap { it.systemNames() } - flow?.systemNames().orEmpty()).toSet()

        /** The files that the `@zdl` of a [system] of the file [path] names, in order. */
        fun files(system: Any?, path: String, paths: Paths): List<String> = strings(system.asMap()["options"].asMap()["zdl"]).map { paths.resolve(path, it) }

        private fun ZflFlow.systemNames(): Set<String> =
            commands.flatMap { c -> listOfNotNull(c.system) + c.occurrences.mapNotNull { it.system } + c.calls().mapNotNull { it.target?.system } }.toSet()

        private fun strings(value: Any?): List<String> = when (value) {
            is String -> listOf(value)
            is Collection<*> -> value.flatMap(::strings)
            is Map<*, *> -> value.values.flatMap(::strings)
            else -> emptyList()
        }

        /** The ids of the flows of the file [path] with these [names]. */
        fun ids(path: String, names: List<String>): List<String> {
            val used = mutableMapOf<String, Int>()
            return names.map { name ->
                val id = if (name.isBlank()) path else "$path#$name"
                val times = (used[id] ?: 0) + 1
                used[id] = times
                if (times == 1) id else "$id~$times"
            }
        }
    }

}

/**
 * A word of the glossary: the one that [written] defines, or an aggregate it does not. It goes with its [elements], the ones of the
 * models with that name, and is always there when no model has it, as a word of the business (spec:flows/dossier#dos-r12).
 */
internal class Term(val title: String, val elements: Set<String>, val written: GlossaryTerm?)

/** The sources of a dossier read once, with what each use case reaches. */
internal class DossierModel(sources: List<DocsSource>, base: String? = null, since: DossierSince? = null, from: String? = null, root: String? = null) {
    val paths = Paths(base, root)
    val problems = mutableListOf<DossierProblem>()
    private val unique = sources.map { it.copy(path = paths.of(it.path)) }.let { all ->
        all.groupBy { it.path }.filter { it.value.size > 1 }.keys.forEach { problem(DossierProblemKind.SOURCE, it, "the file is given more than once, only the first one is read") }
        all.distinctBy { it.path }
    }

    /** The iteration that the dossier is about, null for a whole project, and its contract when it has one (spec:flows/dossier#dos-r35). */
    val iteration: Iteration? = from?.let(paths::of)?.let { path -> read(SourceKind.ITERATION) { Iteration(it, paths) }.firstOrNull { it.source.path == path } }
    val contract: VerificationContract? = if (iteration == null) null else read(SourceKind.VERIFICATION_CONTRACT, ::VerificationContract).firstOrNull()

    /** The use cases that count: the ones of the iteration. */
    private val scope: Set<String>? = iteration?.useCases?.map { it.path }?.toSet()
    private fun inScope(source: DocsSource) = source.kind != SourceKind.USE_CASE || scope == null || source.path in scope
    val useCases = read(SourceKind.USE_CASE) { UseCase(it, paths) { path -> unique.any { source -> source.path == path } } }.filter { inScope(it.source) }
        .let { all -> iteration?.useCases?.map { it.path }?.let { order -> all.sortedBy { order.indexOf(it.source.path) } } ?: all }
    val contexts = read(SourceKind.ZDL, ::Context)
    val flows = read(SourceKind.ZFL) { Flow.all(it, contexts, paths) }.flatten()
    val eventModels = contexts.filter { failure(it.document.model) == null }.map { ZdlFile(it.id, it.document.model) }.let { zdls -> read(SourceKind.EVENT_MODEL) { EventModelDocument(it, zdls) } }

    /** The ones of a project, or the ones that the iteration, its use cases or its contract link to. */
    val adrs = of(SourceKind.ADR).let { all ->
        if (iteration == null) return@let all
        val linked = (useCases.map { it.source } + listOfNotNull(iteration.source, contract?.source)).flatMap { file ->
            markdownText(file.content).flatMap { line -> LINK.findAll(line) }.map { paths.resolve(file.path, it.groupValues[2].substringBefore('#')) }
        }.toSet()
        all.filter { it.path in linked }
    }
    val glossary = of(SourceKind.GLOSSARY).flatMap { source -> glossaryTerms(source.content).map { source to it } }

    /** What the titles of all contexts start with, see [Names.system]. */
    val system: String? = Names.system(contexts.map { it.title })

    /** What is different since another version, when there is one to compare with. */
    val changes: Changes?

    /** Per use case, the ids of the flows and elements it reaches, in the order of the story. */
    val reach: Map<String, Set<String>>

    /**
     * The ids of the flows and elements that the dossier is about, in the order of the story: what the use cases reach and, for a
     * project, then everything else.
     */
    val elements: Set<String>

    init {
        iteration?.useCases.orEmpty().filter { listed -> useCases.none { it.source.path == listed.path } }.forEach { problem(DossierProblemKind.LINK, iteration!!.source.path, "the use case ${it.path} is not among the files") }
        for (useCase in useCases) useCase.problems.forEach { problem(DossierProblemKind.USE_CASE, useCase.source.path, it) }
        for (flow in flows) {
            flow.document.syntaxProblems.forEach { problem(DossierProblemKind.MODEL, flow.source.path, it, DossierSeverity.ERROR) }
            flow.document.failure?.let { problem(DossierProblemKind.UNREADABLE, flow.source.path, it, DossierSeverity.ERROR) }
            flow.systems.filterValues { it == null }.keys.forEach { system ->
                val files = flow.files.getValue(system)
                val candidates = if (files.isEmpty()) "it has no @zdl, and not exactly one of the files has its services" else files.joinToString(", ")
                problem(DossierProblemKind.FLOW, flow.source.path, "the ZDL of the system $system is not among the files: $candidates")
            }
            flow.commands.filter { it.context != null && it.command == null }.forEach { command ->
                val which = command.candidates.joinToString(", ") { "${it.owner}.${it.name}" }
                val message = if (which.isEmpty()) "has no command ${command.name}" else "has more than one command ${command.name}: $which, and the flow does not say which"
                problem(DossierProblemKind.FLOW, flow.source.path, "${command.context!!.id} $message")
            }
        }
        for (context in contexts) for (found in context.document.model.getProblems()) {
            problem(DossierProblemKind.MODEL, context.id, problemText(found), if (found["severity"] == "WARNING") DossierSeverity.WARNING else DossierSeverity.ERROR)
        }
        unique.filter { it.kind !in KINDS }.forEach { problem(DossierProblemKind.SOURCE, it.path, "a dossier does not read ${it.kind} files") }
        reach = useCases.associate { useCase -> useCase.source.path to useCase.links.flatMap { ids(useCase, it) }.toSet() }
        elements = reach.values.flatten().toSet() + if (iteration == null) flows.flatMap(::reach) + contexts.flatMap { it.allIds } else emptyList()
        // An iteration does not have to reach everything.
        if (iteration == null) { unreached(); unlinked() }
        val before = since?.copy(sources = since.sources.filter { inScope(it.copy(path = paths.of(it.path))) })
        changes = before?.let { Changes.of(this, unique.filter(::inScope), it, { DossierModel(it.sources + listOfNotNull(iteration?.source), base, from = from) }) { path, message -> problem(if (path == null) DossierProblemKind.SOURCE else DossierProblemKind.UNREADABLE, path, message) } }
    }

    private fun problem(kind: DossierProblemKind, source: String?, message: String, severity: DossierSeverity = DossierSeverity.WARNING) {
        // Two flows of a file have the same problems of the file.
        val found = DossierProblem(severity, kind, message, source)
        if (found !in problems) problems += found
    }

    /**
     * The commands of an API that no use case reaches, in the services where one does: a use case may lack a link (spec:flows/dossier#dos-r27).
     * One that reads changes nothing, and one that something else runs has its use case there.
     */
    private fun unreached() {
        val reached = reach.values.flatten().toSet()
        for (context in contexts) {
            val services = context.commands.filter { context.commandId(it) in reached }.map { it.owner }.toSet()
            val left = context.commands.filter { command ->
                command.owner in services && context.commandId(command) !in reached && command.adapters.any { it is CommandAdapter.Rest && !it.method.equals("get", ignoreCase = true) }
            }
            if (left.isNotEmpty()) problem(DossierProblemKind.UNREACHED, context.id, "no use case reaches ${left.joinToString(", ") { it.owner + "." + it.name }}")
        }
    }

    /** The event models of a project that are in no use case, so the document does not have them. */
    private fun unlinked() {
        val linked = useCases.flatMap { it.links }.map { it.path }.toSet()
        if (useCases.isNotEmpty()) eventModels.filter { it.source.path !in linked }.forEach { problem(DossierProblemKind.UNREACHED, it.source.path, "no use case links to this event model") }
    }

    /** Whether the dossier has an element: only the changes of those are told (spec:flows/dossier#dos-r40). */
    fun has(element: Element): Boolean = when (element.kind) {
        ElementKind.USE_CASE -> true
        ElementKind.EVENT_MODEL -> useCases.any { useCase -> useCase.links.flatMap(::eventModelParts).any { it.id == element.id } }
        else -> element.id in elements
    }

    private fun of(kind: SourceKind) = unique.filter { it.kind == kind }

    /** The sources of a [kind]; one that cannot be read at all is a problem and is left out. */
    private fun <T : Any> read(kind: SourceKind, read: (DocsSource) -> T): List<T> = of(kind).mapNotNull {
        try {
            read(it)
        } catch (e: Exception) {
            problem(DossierProblemKind.UNREADABLE, it.path, "cannot read the file: ${reason(e)}", DossierSeverity.ERROR)
            null
        }
    }

    /** How the document names a context. */
    fun title(context: Context): String = Names.contextTitle(context.title, system)

    /** How the document names a file: without its folders, unless another source has the same name. */
    fun fileName(path: String): String {
        val name = path.substringAfterLast('/')
        return if (unique.count { it.path.substringAfterLast('/') == name } > 1) path else name
    }

    /** The words that `GLOSSARY.md` defines first, then the aggregates it does not define, both sorted: only the ones of the dossier. */
    fun terms(): List<Term> {
        val written = glossary.map { (_, term) ->
            val named = contexts.map { it to it.named(term.identifier) }.filter { it.second.isNotEmpty() }
            val own = named.filter { (c, _) -> term.group == c.title || term.group == title(c) }.ifEmpty { named }
            Term(term.name, own.flatMap { it.second }.toSet(), term)
        }.sortedBy { it.title.lowercase() }
        // The first element of a word is the one it defines.
        val defined = written.mapNotNull { it.elements.firstOrNull() }.toSet()
        val others = contexts.flatMap { c -> c.aggregates.map { c to it } }.filter { (c, a) -> c.aggregateId(a) !in defined }
            .sortedWith(compareBy({ it.second.name.lowercase() }, { it.first.title }))
            .map { (c, a) -> Term(a.name, setOf(c.aggregateId(a)), null) }
        return (written + others).filter { term -> term.elements.isEmpty() || term.elements.any { it in elements } }
    }

    fun reach(flow: Flow): List<String> = listOf(flow.id) + flow.commands.flatMap { c -> c.command?.let { c.context!!.reach(it) }.orEmpty() }

    /** The flows a link names: the one with its name, or all the ones of the file. */
    fun flows(link: ModelLink): List<Flow> = flows.filter { it.source.path == link.path && (link.element == null || link.element == it.name) }

    /** The parts of an event model that a link names. */
    fun eventModelParts(link: ModelLink): List<EventModelPart> = eventModels.firstOrNull { it.source.path == link.path }?.named(link.element).orEmpty()

    /** The ids of what the diagrams of [part] name, in their order: a command brings what it touches, and an event only itself. */
    fun reach(part: EventModelPart): List<String> = part.diagrams.flatMap { it.elements }.flatMap { element ->
        val context = contexts.firstOrNull { it.id == element.zdl } ?: return@flatMap emptyList()
        if (element.service == null) listOf(context.eventId(element.name)) else context.commands.filter { it.owner == element.service && it.name == element.name }.flatMap(context::reach)
    }

    fun contextOf(elementId: String): Context? = contexts.firstOrNull { elementId == it.id || elementId.startsWith(it.id + "#") }

    private fun ids(useCase: UseCase, link: ModelLink): List<String> {
        fun warn(message: String) = problem(DossierProblemKind.LINK, useCase.source.path, message)
        val shown = link.path + link.element?.let { "#$it" }.orEmpty()
        if (flows.any { it.source.path == link.path }) return flows(link).also { if (it.isEmpty()) warn("the link $shown finds nothing") }.flatMap(::reach)
        if (eventModels.any { it.source.path == link.path }) {
            val parts = eventModelParts(link)
            if (parts.isEmpty()) warn("the link $shown finds no diagram")
            for (part in parts) part.diagrams.flatMap { it.problems }.forEach { problem(DossierProblemKind.MODEL, link.path, (part.title?.let { "$it: " }.orEmpty()) + it) }
            return parts.flatMap(::reach)
        }
        val context = contexts.firstOrNull { it.id == link.path }
        if (context == null) {
            warn("the file of the link $shown is not among the files")
            return emptyList()
        }
        if (link.element == null) return context.allIds
        val found = context.find(link.element)
        if (found.isEmpty()) warn("the link $shown finds nothing")
        if (found.size > 1) warn("the link $shown finds ${found.size} elements, all of them are taken")
        return found.flatten()
    }

    companion object {
        private val KINDS = setOf(SourceKind.USE_CASE, SourceKind.EVENT_MODEL, SourceKind.ZFL, SourceKind.ZDL, SourceKind.ADR, SourceKind.GLOSSARY, SourceKind.ITERATION, SourceKind.VERIFICATION_CONTRACT, SourceKind.PROJECT)
    }
}

/** Why a file is read only in part: what it lacks may be there. The other problems of a model leave all its elements. */
internal fun failure(file: Map<String, Any?>): String? =
    file["problems"].asList().map { it.asMap() }.firstOrNull { it["path"] == "syntax" || it["path"] == "parser" }?.let(::problemText)

internal fun reason(e: Exception): String = e.message?.lineSequence()?.firstOrNull() ?: e::class.simpleName.orEmpty()
