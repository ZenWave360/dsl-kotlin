package io.zenwave360.language.docs.dossier

import io.zenwave360.language.docs.DocsSource
import io.zenwave360.language.docs.SourceKind
import io.zenwave360.language.docs.internal.asMap
import io.zenwave360.language.docs.internal.resolveRuleRef
import io.zenwave360.language.docs.internal.ruleKey
import io.zenwave360.language.docs.pages.FlowDocument
import io.zenwave360.language.docs.pages.SpecDocument
import io.zenwave360.language.docs.pages.ZdlDocument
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

    /** The context of each system: the file of its `@zdl`, else the only ZDL that has one of its services. */
    val systems: Map<String, Context?>

    /** The commands in the order of the happy path, then the others in the order of the file. */
    val commands: List<FlowCommand>

    /** The names of the commands of the happy path, in order. */
    val happy: List<String>

    init {
        val raw = if (flow == null) emptyMap() else ZflParser().parseModel(source.content)["systems"].asMap()
        systems = document.rendered?.semantic?.systems.orEmpty().values.associate { system ->
            val files = strings(raw[system.name].asMap()["options"].asMap()["zdl"]).filterNot { "://" in it }.map { resolvePath(source.path, it) }
            val byService = contexts.filter { c -> c.domain.services.any { it.name in system.services } }
            system.name to (contexts.firstOrNull { it.id in files } ?: byService.singleOrNull())
        }
        val variants = flow?.let { zflFlowVariants(it) }.orEmpty()
        val happyTitle = document.rendered?.view?.sequences?.firstOrNull { it.happy }?.title
        happy = variants.firstOrNull { it.variant.title == happyTitle }?.path?.runs.orEmpty().map { it.command }.distinct()
        val declared = flow?.commands.orEmpty().associate { it.name to resolve(it.name, it.system, it.service?.substringAfterLast('.')) }
        val called = flow?.commands.orEmpty().flatMap(::calls).filter { it.action !in declared }.distinctBy { it.action }
            .associate { it.action to resolve(it.target?.command ?: it.action, it.target?.system, it.target?.service) }
        val all = declared + called
        commands = (happy + all.keys).distinct().mapNotNull { all[it] }
    }

    fun occurrence(command: String) = flow?.commands?.firstOrNull { it.name == command }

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
    val useCases = of(SourceKind.USE_CASE).map(::UseCase)
    val contexts = of(SourceKind.ZDL).map(::Context)
    val flows = of(SourceKind.ZFL).map { Flow(it, contexts) }
    val adrs = of(SourceKind.ADR)
    val glossary = of(SourceKind.GLOSSARY).flatMap { source -> glossaryTerms(source.content).map { source to it } }
    private val asyncapis = of(SourceKind.ASYNCAPI).map { SpecDocument(it) }

    /** Per use case, the ids of the flows and elements it reaches, in the order of the story. */
    val reach: Map<String, Set<String>>

    init {
        for (useCase in useCases) problems += useCase.problems.map { "${useCase.id}: $it" }
        for (flow in flows) {
            problems += (flow.document.syntaxProblems + listOfNotNull(flow.document.failure)).map { "${flow.id}: $it" }
            val others = flow.document.rendered?.semantic?.flows.orEmpty().drop(1).map { it.name }
            if (others.isNotEmpty()) problems += "${flow.id}: only the first flow, ${flow.name}, is shown; the file also has ${others.joinToString(", ")}"
            flow.systems.filterValues { it == null }.keys.forEach { problems += "${flow.id}: the ZDL of the system $it is not among the files" }
            flow.commands.filter { it.context != null && it.command == null }.forEach { problems += "${flow.id}: ${it.context!!.id} has no command ${it.name}" }
        }
        for (context in contexts) problems += context.document.problems.map { "${context.id}: $it" }
        for (spec in asyncapis) spec.problem?.let { problems += "${spec.source.path}: $it" }
        reach = useCases.associate { useCase -> useCase.id to useCase.links.flatMap { ids(useCase, it, problems) }.toSet() }
    }

    private fun of(kind: SourceKind) = unique.filter { it.kind == kind }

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
            problems += "${useCase.id}: the link $shown finds nothing"
            return emptyList()
        }
        val context = contexts.firstOrNull { it.id == link.path }
        if (context == null) {
            problems += "${useCase.id}: the file of the link $shown is not among the files"
            return emptyList()
        }
        if (link.element == null) return context.allIds
        val found = context.find(link.element)
        if (found.isEmpty()) problems += "${useCase.id}: the link $shown finds nothing"
        if (found.size > 1) problems += "${useCase.id}: the link $shown finds ${found.size} elements, all of them are taken"
        return found.flatten()
    }

    /**
     * The key of the messages of an event, from the AsyncAPI file that has its channel: the Kafka binding of the message, or the
     * `kafka_messageKey` header that ZenWave SDK reads. The ZDL has no place for it.
     */
    fun messageKey(event: ZdlType): String? {
        for (document in asyncapis) {
            val spec = document.spec
            for ((name, raw) in spec["channels"].asMap()) {
                val channel = raw.asMap()
                val address = channel["address"] as? String
                if (listOfNotNull(event.channel, event.topic).none { it == name || it == address }) continue
                val messages = channel["messages"].asMap() + listOf("publish", "subscribe").mapNotNull { op -> channel[op].asMap()["message"]?.let { op to it } }
                val resolved = messages.map { (key, message) -> key to local(spec, message) }
                val message = resolved.firstOrNull { (key, m) -> key == event.name || m["name"] == event.name } ?: resolved.singleOrNull() ?: continue
                return key(spec, message.second)
            }
        }
        return null
    }

    private fun key(spec: Map<String, Any?>, message: Map<String, Any?>): String? {
        val binding = local(spec, local(spec, local(spec, message["bindings"])["kafka"])["key"])
        val header = local(spec, local(spec, message["headers"])["properties"].asMap()["kafka_messageKey"])
        val expression = listOf(binding, header).firstNotNullOfOrNull { it["x-runtime-expression"] as? String }
        return expression?.removePrefix("\$message.payload#/")?.removePrefix("\$message.payload#")?.replace('/', '.') ?: binding["type"] as? String
    }

    /** [value] with its local `$ref`s followed. A reference to another file gives an empty map. */
    private fun local(spec: Map<String, Any?>, value: Any?): Map<String, Any?> {
        var map = value.asMap()
        repeat(MAX_REFS) {
            val ref = map["\$ref"] as? String ?: return map
            if (!ref.startsWith("#/")) return emptyMap()
            map = ref.drop(2).split('/').fold<String, Any?>(spec) { node, key -> node.asMap()[key.replace("~1", "/").replace("~0", "~")] }.asMap()
        }
        return emptyMap()
    }

    private companion object {
        const val MAX_REFS = 10
    }
}
