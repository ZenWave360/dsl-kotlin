package io.zenwave360.language.docs.dossier

import io.zenwave360.language.docs.DocsSource
import io.zenwave360.language.docs.SourceKind
import io.zenwave360.language.docs.internal.asMap
import io.zenwave360.language.docs.internal.resolveRuleRef
import io.zenwave360.language.docs.internal.ruleKey
import io.zenwave360.language.docs.pages.FlowDocument
import io.zenwave360.language.docs.pages.ZdlDocument
import io.zenwave360.language.eventflow.view.SequenceRun
import io.zenwave360.language.eventflow.view.zflFlowVariants
import io.zenwave360.language.zdl.view.ZdlAggregate
import io.zenwave360.language.zdl.view.ZdlCommand
import io.zenwave360.language.zdl.view.ZdlDomain
import io.zenwave360.language.zdl.view.ZdlRule
import io.zenwave360.language.zdl.view.ZdlType
import io.zenwave360.language.zdl.view.ZdlTypeKind
import io.zenwave360.language.zfl.ZflParser
import io.zenwave360.language.zfl.semantic.ZflActionStep
import io.zenwave360.language.zfl.semantic.ZflCallStep
import io.zenwave360.language.zfl.semantic.ZflCommand
import io.zenwave360.language.zfl.semantic.ZflFlow

/** A bounded context: a ZDL with its elements by id. */
internal class Context(val source: DocsSource) {
    val document = ZdlDocument(source)
    val domain = ZdlDomain(document.model)
    val id: String get() = source.path
    val title: String get() = document.title ?: source.path

    val commands: List<ZdlCommand> = domain.services.flatMap { it.methods }
    val aggregates: List<ZdlAggregate> = domain.aggregates.filter { domain.kindOf(it.root) == ZdlTypeKind.ENTITY }
    val events: List<ZdlType> = domain.events
    val rules: List<ZdlRule> = domain.rules

    fun commandId(c: ZdlCommand) = "$id#commands.${c.owner}.${c.name}"
    fun aggregateId(a: ZdlAggregate) = "$id#aggregates.${a.name}"
    fun eventId(event: String) = "$id#events.$event"
    fun ruleId(r: ZdlRule) = "$id#rules.${ruleKey(r.aggregate, r.name)}"

    val allIds: List<String> by lazy { commands.map(::commandId) + aggregates.map(::aggregateId) + events.map { eventId(it.name) } + rules.map(::ruleId) }

    /** What a command brings: itself, the aggregates it works on, the events it emits and the rules on them. */
    fun reach(command: ZdlCommand): List<String> {
        val service = domain.services.first { it.name == command.owner }
        val names = rules.map { it.aggregate to it.name }
        val applied = command.rules.mapNotNull { resolveRuleRef(it, names) }.toSet()
        val events = command.eventNames.filter { domain.kindOf(it) == ZdlTypeKind.EVENT }.map(::eventId)
        return listOf(commandId(command)) + events + domain.aggregatesOf(service).flatMap(::reach) +
            rules.filter { it.aggregate == null || ruleKey(it.aggregate, it.name) in applied }.map(::ruleId)
    }

    fun reach(aggregate: ZdlAggregate): List<String> =
        listOf(aggregateId(aggregate)) + rules.filter { it.aggregate == aggregate.name || it.aggregate == aggregate.root }.map(::ruleId)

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
                    if (roots.isNotEmpty()) found += roots.flatMap(::reach)
                }
                else -> {}
            }
            if (member.isEmpty()) aggregates.filter { it.name == owner && it.root != owner }.forEach { found += reach(it) }
        }
        return found
    }
}

/** A command of a flow, with the one of the ZDL when its system has a ZDL among the sources. */
internal class FlowCommand(val name: String, val system: String?, val context: Context?, val command: ZdlCommand?)

/** A ZFL file with its first flow, and the contexts of its systems. */
internal class Flow(val source: DocsSource, contexts: List<Context>) {
    val document = FlowDocument(source)
    val id: String get() = source.path
    val flow: ZflFlow? = document.rendered?.flow
    val name: String get() = flow?.name ?: source.path
    val title: String get() = flow?.let { Names.flowTitle(it.name) } ?: source.path

    /** The context of each system: the file of its `@zdl`, else the only ZDL that has one of its services. */
    val systems: Map<String, Context?>

    /** The commands in the order of the happy path, then the others in the order of the file. */
    val commands: List<FlowCommand>

    /**
     * The commands of the happy path as they first run, in order, and then the ones that its events also run, which lead to no end.
     */
    val happy: List<SequenceRun>

    /** Where a path leaves the happy one, each once. */
    val branches: List<FlowBranch>

    init {
        val raw = if (flow == null) emptyMap() else ZflParser().parseModel(source.content)["systems"].asMap()
        systems = document.rendered?.semantic?.systems.orEmpty().values.associate { system ->
            val files = strings(raw[system.name].asMap()["options"].asMap()["zdl"]).filterNot { "://" in it }.map { resolvePath(source.path, it) }
            val byService = contexts.filter { c -> c.domain.services.any { it.name in system.services } }
            system.name to (contexts.firstOrNull { it.id in files } ?: byService.singleOrNull())
        }
        val variants = flow?.let { zflFlowVariants(it) }.orEmpty()
        val happyTitle = document.rendered?.view?.sequences?.firstOrNull { it.happy }?.title
        val path = variants.firstOrNull { it.variant.title == happyTitle }?.path
        val runs = path?.runs.orEmpty().distinctBy { it.command }
        val events = runs.flatMap { it.events }
        val besides = flow?.commands.orEmpty().mapNotNull { command ->
            val trigger = flow!!.policies.filter { it.command == command.name && it.timer == null && !it.fromTimerBlock }.flatMap { it.triggers }.firstOrNull { it in events }
            trigger?.let { SequenceRun(command.name, it) }
        }
        happy = (runs + besides).distinctBy { it.command }
        val declared = flow?.commands.orEmpty().associate { it.name to resolve(it.name, it.system, it.service?.substringAfterLast('.')) }
        val called = flow?.commands.orEmpty().flatMap(::calls).filter { it.action !in declared }.distinctBy { it.action }
            .associate { it.action to resolve(it.target?.command ?: it.action, it.target?.system, it.target?.service) }
        val all = declared + called
        commands = (happy.map { it.command } + all.keys).distinct().mapNotNull { all[it] }
        val timers = flow?.policies.orEmpty().filter { it.timer != null || it.fromTimerBlock }.map { it.command }.toSet()
        branches = if (path == null) emptyList() else flowBranches(path, variants.map { it.path }, timers).sortedBy { b -> commands.indexOfFirst { it.name == b.command } }
    }

    private fun resolve(name: String, system: String?, service: String?): FlowCommand {
        val context = systems[system]
        val method = name.substringAfterLast('.')
        val candidates = context?.commands.orEmpty().filter { it.name == method }
        return FlowCommand(method, system, context, candidates.firstOrNull { it.owner == service } ?: candidates.singleOrNull())
    }

    private fun calls(command: ZflCommand): List<ZflCallStep> {
        fun scan(call: ZflCallStep): List<ZflCallStep> = listOf(call) + call.handlers.flatMap { handler -> handler.chainedCall?.let(::scan).orEmpty() }
        val steps: List<ZflActionStep> = command.steps + command.occurrences.flatMap { it.steps }
        return steps.filterIsInstance<ZflCallStep>().flatMap(::scan)
    }

    private fun strings(value: Any?): List<String> = when (value) {
        is String -> listOf(value)
        is List<*> -> value.flatMap(::strings)
        is Map<*, *> -> value.values.flatMap(::strings)
        else -> emptyList()
    }
}

/** The sources of a dossier read once, with what each use case reaches. */
internal class DossierModel(sources: List<DocsSource>) {
    val problems = mutableListOf<String>()
    private val unique = sources.map { it.copy(path = resolvePath("", it.path)) }.let { all ->
        all.groupBy { it.path }.filter { it.value.size > 1 }.keys.forEach { problems += "$it: the file is given more than once, only the first one is read" }
        all.distinctBy { it.path }
    }
    val useCases = read(SourceKind.USE_CASE, ::UseCase)
    val contexts = read(SourceKind.ZDL, ::Context)
    val flows = read(SourceKind.ZFL) { Flow(it, contexts) }
    val adrs = of(SourceKind.ADR)
    val glossary = of(SourceKind.GLOSSARY).flatMap { source -> glossaryTerms(source.content).map { source to it } }

    /** What the titles of all contexts start with, see [Names.system]. */
    val system: String? = Names.system(contexts.map { it.title })

    /** Per use case, the ids of the flows and elements it reaches, in the order of the story. */
    val reach: Map<String, Set<String>>

    init {
        for (useCase in useCases) problems += useCase.problems.map { "${useCase.source.path}: $it" }
        for (flow in flows) {
            problems += (flow.document.syntaxProblems + listOfNotNull(flow.document.failure)).map { "${flow.id}: $it" }
            val others = flow.document.rendered?.semantic?.flows.orEmpty().drop(1).map { it.name }
            if (others.isNotEmpty()) problems += "${flow.id}: only the first flow, ${flow.name}, is shown; the file also has ${others.joinToString(", ")}"
            flow.systems.filterValues { it == null }.keys.forEach { problems += "${flow.id}: the ZDL of the system $it is not among the files" }
            flow.commands.filter { it.context != null && it.command == null }.forEach { problems += "${flow.id}: ${it.context!!.id} has no command ${it.name}" }
        }
        for (context in contexts) problems += context.document.problems.map { "${context.id}: $it" }
        unique.filter { it.kind !in KINDS }.forEach { problems += "${it.path}: a dossier does not read ${it.kind} files" }
        reach = useCases.associate { useCase -> useCase.source.path to useCase.links.flatMap { ids(useCase, it, problems) }.toSet() }
    }

    private fun of(kind: SourceKind) = unique.filter { it.kind == kind }

    /** The sources of a [kind]; one that cannot be read at all is a problem and is left out. */
    private fun <T : Any> read(kind: SourceKind, read: (DocsSource) -> T): List<T> = of(kind).mapNotNull {
        try {
            read(it)
        } catch (e: Exception) {
            problems += "${it.path}: cannot read the file: ${reason(e)}"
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

    fun reach(flow: Flow): List<String> = listOf(flow.id) + flow.commands.flatMap { c -> c.command?.let { c.context!!.reach(it) }.orEmpty() }

    /** The id of what a link names first: a flow, a context or an element. Null when it names nothing. */
    fun target(link: ModelLink): String? {
        flows.firstOrNull { it.id == link.path }?.let { flow -> return flow.id.takeIf { link.element == null || link.element == flow.name } }
        val context = contexts.firstOrNull { it.id == link.path } ?: return null
        return if (link.element == null) context.id else context.find(link.element).firstOrNull()?.firstOrNull()
    }

    fun contextOf(elementId: String): Context? = contexts.firstOrNull { elementId == it.id || elementId.startsWith(it.id + "#") }

    private fun ids(useCase: UseCase, link: ModelLink, problems: MutableList<String>): List<String> {
        val shown = link.path + link.element?.let { "#$it" }.orEmpty()
        flows.firstOrNull { it.id == link.path }?.let { flow ->
            if (link.element == null || link.element == flow.name) return reach(flow)
            problems += "${useCase.source.path}: the link $shown finds nothing"
            return emptyList()
        }
        val context = contexts.firstOrNull { it.id == link.path }
        if (context == null) {
            problems += "${useCase.source.path}: the file of the link $shown is not among the files"
            return emptyList()
        }
        if (link.element == null) return context.allIds
        val found = context.find(link.element)
        if (found.isEmpty()) problems += "${useCase.source.path}: the link $shown finds nothing"
        if (found.size > 1) problems += "${useCase.source.path}: the link $shown finds ${found.size} elements, all of them are taken"
        return found.flatten()
    }

    private companion object {
        val KINDS = setOf(SourceKind.USE_CASE, SourceKind.ZFL, SourceKind.ZDL, SourceKind.ADR, SourceKind.GLOSSARY)
    }
}

internal fun reason(e: Exception): String = e.message?.lineSequence()?.firstOrNull() ?: e::class.simpleName.orEmpty()
