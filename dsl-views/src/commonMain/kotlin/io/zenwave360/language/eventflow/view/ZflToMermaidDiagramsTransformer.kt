package io.zenwave360.language.eventflow.view

import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.ZflPolicy
import io.zenwave360.language.zfl.semantic.ZflSemanticModel
import io.zenwave360.language.zfl.semantic.ZflStart

class ZflToMermaidDiagramsTransformer(
    private val graphTransformer: ZflToFlowGraphTransformer = ZflToFlowGraphTransformer(),
    private val maxCommandVisitsPerPath: Int = 2
) {

    fun transform(semanticModel: ZflSemanticModel): MermaidDiagramsView {
        return transform(semanticModel, MermaidSequenceRenderMode.ALT_BLOCKS)
    }

    fun transform(
        semanticModel: ZflSemanticModel,
        sequenceRenderMode: MermaidSequenceRenderMode
    ): MermaidDiagramsView =
        transform(semanticModel, sequenceRenderMode, semanticModel.flows.firstOrNull()?.let { zflFlowVariants(it, maxCommandVisitsPerPath) }.orEmpty())

    /** As above, with the [variants] of the first flow, for a caller that also needs them: a flow may have many paths. */
    fun transform(
        semanticModel: ZflSemanticModel,
        sequenceRenderMode: MermaidSequenceRenderMode,
        variants: List<ZflFlowVariant>
    ): MermaidDiagramsView {
        val flow = semanticModel.flows.firstOrNull()
            ?: return MermaidDiagramsView(
                flowName = "UnknownFlow",
                flowchart = "flowchart TD",
                sequenceRenderMode = sequenceRenderMode,
                sequences = emptyList()
            )

        val policiesByTrigger = flow.policies
            .flatMap { policy -> policy.triggers.map { trigger -> trigger to policy } }
            .groupBy({ it.first }, { it.second })

        val paths = variants.map { it.path }
        val happy = ZflSequencePaths(flow, maxCommandVisitsPerPath).happy(paths)
        val sequences = renderSequences(flow, paths, happy, sequenceRenderMode)

        return MermaidDiagramsView(
            flowName = flow.name,
            flowchart = renderFlowchart(semanticModel, flow, policiesByTrigger),
            sequenceRenderMode = sequenceRenderMode,
            sequences = sequences
        )
    }

    /**
     * The variants under a variant id or a tree line id (spec:flows/eventflow#ef-r25) as one sequence diagram: a leaf
     * as its own sequence, a line as alt blocks, one per variant, labelled by the steps they do not share.
     * Null when the id names nothing.
     */
    fun transformVariants(semanticModel: ZflSemanticModel, id: String): MermaidSequenceDiagram? =
        transformVariantsWithNode(semanticModel, id)?.first

    /** As [transformVariants], with the tree line the id names, so a caller can say how many variants it stands for. */
    fun transformVariantsWithNode(semanticModel: ZflSemanticModel, id: String): Pair<MermaidSequenceDiagram, FlowVariantNode>? {
        val flow = semanticModel.flows.firstOrNull() ?: return null
        val all = zflFlowVariants(flow, maxCommandVisitsPerPath)
        val node = flowVariantNode(all.map { it.variant }, id) ?: return null
        val chosen = all.filter { it.variant.id in node.variantIds }
        val paths = chosen.map { it.path }
        val outcome = paths.first().endOutcome
        val mermaid = if (paths.size == 1) {
            renderSequenceDiagram(outcome, paths.first())
        } else {
            renderAltSequenceDiagram(outcome, paths, stepLabels(chosen.map { it.variant.steps }))
        }
        return MermaidSequenceDiagram(
            endOutcome = outcome,
            title = node.title,
            startLabel = paths.first().start.name,
            branchLabels = if (paths.size == 1) paths.first().drawnChoiceLabels else stepLabels(chosen.map { it.variant.steps }).distinct(),
            mermaid = withTitleComment(mermaid, flow.name, node.title)
        ) to node
    }

    /** Alt label of each variant: its steps without the ones every variant shares at the start and at the end. */
    private fun stepLabels(all: List<List<String>>): List<String> {
        val shortest = all.minOf { it.size }
        var prefix = 0
        while (prefix < shortest && all.all { it[prefix] == all.first()[prefix] }) prefix++
        var suffix = 0
        while (suffix < shortest - prefix - 1 && all.all { it[it.size - 1 - suffix] == all.first()[all.first().size - 1 - suffix] }) suffix++
        return all.map { steps -> steps.subList(prefix, steps.size - suffix).joinToString(" → ").ifBlank { "variant" } }
    }

    private fun renderFlowchart(
        semanticModel: ZflSemanticModel,
        flow: ZflFlow,
        policiesByTrigger: Map<String, List<ZflPolicy>>
    ): String {
        val graph = graphTransformer.transform(semanticModel)
        val lines = mutableListOf<String>()
        lines += "flowchart TD"

        val nodeLines = linkedSetOf<String>()
        val classAssignments = mutableListOf<String>()
        val outcomeNodes = linkedSetOf<String>()

        val startByName = flow.starts.associateBy { it.name }
        val policyLabelsById = flow.policies.associate { policy ->
            flowchartPolicyNodeId(policy) to policyLabel(policy)
        }

        flow.starts.forEach { start ->
            val startId = flowchartNodeId("start", start.name)
            val startLabel = listOfNotNull(start.actor ?: start.timer, start.name)
                .distinct()
                .joinToString("<br/>") { escape(it) }
            val startShape = "([\"$startLabel\"])"
            nodeLines += "    $startId$startShape"
            classAssignments += "    class $startId start"
        }

        // the flow graph leaves out the policy that only hands an actor start to its command, so does the flowchart
        val drawnPolicyIds = graph.nodes.filter { it.type == FlowGraphNodeType.POLICY }.map { it.id }.toSet()
        fun isDrawn(policy: ZflPolicy) = flowPolicyNodeId(policy) in drawnPolicyIds

        flow.policies.filter(::isDrawn).forEach { policy ->
            val policyId = flowchartPolicyNodeId(policy)
            nodeLines += "    $policyId{{\"${policyLabel(policy)}\"}}"
            classAssignments += "    class $policyId policy"
        }

        graph.nodes.forEach { node ->
            if (node.type == FlowGraphNodeType.START && startByName.containsKey(node.label)) {
                return@forEach
            }
            val nodeId = mermaidNodeId(node)
            val shape = when (node.type) {
                FlowGraphNodeType.START -> "([\"${escape(node.label)}\"])"
                FlowGraphNodeType.ACTION -> "[\"${escape(node.label)}\"]"
                FlowGraphNodeType.OUTCOME -> "(\"${escape(node.label)}\")"
                FlowGraphNodeType.READ_MODEL -> "[\"${escape(node.label)}\"]"
                FlowGraphNodeType.POLICY -> "{{\"${policyLabelsById[nodeId] ?: escape(node.label)}\"}}"
                // a `noop` exit (ZFL-X5)
                FlowGraphNodeType.NOOP -> "([\"${escape(node.label)}\"])"
            }
            nodeLines += "    $nodeId$shape"
            val klass = when (node.type) {
                FlowGraphNodeType.START -> "start"
                FlowGraphNodeType.ACTION -> "command"
                FlowGraphNodeType.OUTCOME -> "event"
                FlowGraphNodeType.READ_MODEL -> "readModel"
                FlowGraphNodeType.POLICY -> "policy"
                FlowGraphNodeType.NOOP -> "noop"
            }
            classAssignments += "    class $nodeId $klass"
        }

        flow.end.endOutcomes.keys.forEach { endOutcome ->
            val terminalId = flowchartNodeId("terminal", endOutcome)
            nodeLines += "    $terminalId((\"${escape(endOutcome)}\"))"
            classAssignments += "    class $terminalId endOutcome"
        }

        val edgeLines = mutableListOf<String>()

        flow.starts.forEach { start ->
            val startPolicies = policiesByTrigger[start.name].orEmpty()
            startPolicies.forEach { policy ->
                val sourceId = flowchartNodeId("start", start.name)
                val policyId = flowchartPolicyNodeId(policy)
                val commandId = flowchartNodeId("action", policy.command)
                if (isDrawn(policy)) {
                    edgeLines += "    $sourceId --> $policyId"
                    edgeLines += "    $policyId --> $commandId"
                } else {
                    edgeLines += "    $sourceId --> $commandId"
                }
            }
        }

        graph.edges.forEach { edge ->
            val sourceNode = graph.nodes.find { it.id == edge.source }
            val targetNode = graph.nodes.find { it.id == edge.target }
            if (sourceNode == null || targetNode == null) {
                return@forEach
            }
            if (sourceNode.type == FlowGraphNodeType.START && startByName.containsKey(sourceNode.label)) {
                return@forEach
            }
            val sourceId = mermaidNodeId(sourceNode)
            val targetId = mermaidNodeId(targetNode)
            if (targetNode.type == FlowGraphNodeType.NOOP) {
                // always dashed, with the condition quoted: it has braces and colons
                val condition = edge.condition?.let { "|\"${escape(it)}\"|" } ?: ""
                edgeLines += "    $sourceId -.->$condition $targetId"
                return@forEach
            }
            // A local copy: dsl-kotlin's properties cannot be smart cast from this module.
            val outcome = edge.outcome
            if (
                sourceNode.type == FlowGraphNodeType.ACTION &&
                targetNode.isOutcomeLike() &&
                outcome == null &&
                graph.edges.any {
                    it.source == edge.source && it.target == edge.target && it.outcome != null
                }
            ) {
                return@forEach
            }
            if (
                sourceNode.type == FlowGraphNodeType.ACTION &&
                targetNode.isOutcomeLike() &&
                outcome != null && outcome != targetNode.label
            ) {
                val outcomeNodeId = flowchartOutcomeNodeId(sourceNode.label, outcome)
                if (outcomeNodes.add(outcomeNodeId)) {
                    nodeLines += "    $outcomeNodeId[/\"${escape(outcome)}\"/]"
                    classAssignments += "    class $outcomeNodeId outcomeNode"
                }
                val label = edge.label?.let { "|${escape(it)}|" } ?: ""
                edgeLines += "    $sourceId -->$label $outcomeNodeId"
                edgeLines += "    $outcomeNodeId --> $targetId"
                return@forEach
            }
            val label = edge.label?.let { "|${escape(it)}|" } ?: ""
            val connector = if (edge.type == FlowGraphEdgeType.CONDITIONAL) "-.->" else "-->"
            edgeLines += "    $sourceId $connector$label $targetId"
        }

        flow.end.endOutcomes.forEach { (endOutcome, eventNames) ->
            val terminalId = flowchartNodeId("terminal", endOutcome)
            eventNames.forEach { eventName ->
                // the terminal hangs from the node the graph drew: the event, else the read model
                val sourceNode = graph.nodes.find { it.type == FlowGraphNodeType.OUTCOME && it.label == eventName }
                    ?: graph.nodes.find { it.type == FlowGraphNodeType.READ_MODEL && it.label == eventName }
                val eventId = flowchartNodeId(
                    sourceNode?.let { flowchartPrefix(it.type) } ?: "event",
                    eventName
                )
                edgeLines += "    $eventId --> $terminalId"
            }
        }

        lines += nodeLines.sorted()
        lines += edgeLines.distinct()
        lines += ""
        lines += "    classDef start fill:#475569,stroke:#1e293b,color:#ffffff"
        lines += "    classDef command fill:#3b82f6,stroke:#1d4ed8,color:#ffffff"
        lines += "    classDef readModel fill:#bbf7d0,stroke:#15803d,color:#0f172a"
        lines += "    classDef event fill:#f97316,stroke:#c2410c,color:#ffffff"
        lines += "    classDef outcomeNode fill:#ede9fe,stroke:#6d28d9,color:#0f172a"
        lines += "    classDef policy fill:#a855f7,stroke:#7e22ce,color:#ffffff"
        lines += "    classDef endOutcome fill:#ef4444,stroke:#b91c1c,color:#ffffff"
        if (classAssignments.any { it.endsWith(" noop") }) {
            lines += "    classDef noop fill:#e2e8f0,stroke:#64748b,color:#0f172a,stroke-dasharray: 4 3"
        }
        lines += classAssignments.distinct()
        return lines.joinToString("\n")
    }


    private fun renderSequences(
        flow: ZflFlow,
        paths: List<SequencePath>,
        happy: SequencePath?,
        sequenceRenderMode: MermaidSequenceRenderMode
    ): List<MermaidSequenceDiagram> =
        flow.end.endOutcomes.keys.flatMap { endOutcome ->
            val ofOutcome = paths.filter { it.endOutcome == endOutcome }
            if (sequenceRenderMode == MermaidSequenceRenderMode.SEPARATE_VARIANTS) {
                ofOutcome.map { path ->
                    val title = sequenceVariantTitle(path)
                    MermaidSequenceDiagram(
                        endOutcome = endOutcome,
                        title = title,
                        startLabel = path.start.name,
                        branchLabels = path.drawnChoiceLabels,
                        mermaid = withTitleComment(renderSequenceDiagram(endOutcome, path), flow.name, title),
                        happy = path === happy
                    )
                }
            } else {
                ofOutcome.groupBy { it.startIndex }.values.map { family ->
                    val startLabel = family.first().start.name
                    val branchLabels = familyLabels(family)
                    val title = if (family.size == 1) sequenceVariantTitle(family.first()) else "from $startLabel to $endOutcome"
                    val mermaid = if (family.size > 1) {
                        renderAltSequenceDiagram(endOutcome, family, branchLabels)
                    } else {
                        renderSequenceDiagram(endOutcome, family.first())
                    }
                    MermaidSequenceDiagram(
                        endOutcome = endOutcome,
                        title = title,
                        startLabel = startLabel,
                        branchLabels = if (family.size > 1) branchLabels.distinct() else family.first().drawnChoiceLabels,
                        mermaid = withTitleComment(mermaid, flow.name, title),
                        happy = family.any { it === happy }
                    )
                }
            }
        }

    /** The flow and variant title as a Mermaid comment after the header, so copied source says what it shows. */
    private fun withTitleComment(mermaid: String, flowName: String, title: String): String {
        val lines = mermaid.lines().toMutableList()
        lines.add(1, "    %% " + "$flowName: $title".replace(Regex("\\s*[\\r\\n]+\\s*"), " "))
        return lines.joinToString("\n")
    }

    private fun renderSequenceDiagram(endOutcome: String, path: SequencePath): String {
        val lines = mutableListOf<String>()
        appendSequenceHeader(lines, collectParticipants(listOf(path)))
        appendMessages(lines, path.drawnMessages)
        lines += "    Note over ${path.terminal.alias}: end $endOutcome"
        return lines.joinToString("\n")
    }

    private fun renderAltSequenceDiagram(
        endOutcome: String,
        paths: List<SequencePath>,
        labels: List<String>
    ): String {
        val drawn = paths.map { it.drawnMessages }
        // a shared part never starts or ends inside a loop block, which an alternative would have to cut in two
        val prefixLength = balancedPrefix(drawn.first(), commonPrefixLength(drawn))
        val suffixLength = balancedSuffix(drawn.first(), commonSuffixLength(drawn, prefixLength))
        val lines = mutableListOf<String>()

        appendSequenceHeader(lines, collectParticipants(paths))
        appendMessages(lines, drawn.first().take(prefixLength))

        val forkAlias = drawn.first().getOrNull(prefixLength - 1)?.to?.alias ?: paths.first().terminal.alias
        paths.forEachIndexed { index, path ->
            val middle = drawn[index].let { it.subList(prefixLength, it.size - suffixLength) }
            lines += if (index == 0) "    alt ${escapeSequence(labels[index])}" else "    else ${escapeSequence(labels[index])}"
            if (middle.isEmpty()) {
                lines += "        Note over $forkAlias: no additional steps"
            } else {
                appendMessages(lines, middle, "        ")
            }
        }
        lines += "    end"

        appendMessages(lines, drawn.first().takeLast(suffixLength))
        lines += "    Note over ${paths.first().terminal.alias}: end $endOutcome"
        return lines.joinToString("\n")
    }

    /** Alt label of each path: its choices without the ones every path of the family shares. */
    private fun familyLabels(paths: List<SequencePath>): List<String> {
        val all = paths.map { it.drawnChoiceLabels }
        val shortest = all.minOf { it.size }
        var prefix = 0
        while (prefix < shortest && all.all { it[prefix] == all.first()[prefix] }) prefix++
        var suffix = 0
        while (suffix < shortest - prefix - 1 && all.all { it[it.size - 1 - suffix] == all.first()[all.first().size - 1 - suffix] }) suffix++
        return all.map { labels ->
            labels.subList(prefix, labels.size - suffix).joinToString(" → ").ifBlank { "variant" }
        }
    }

    private fun appendSequenceHeader(
        lines: MutableList<String>,
        participants: List<SequenceParticipant>
    ) {
        lines += "sequenceDiagram"
        participants.filter { it.kind == ParticipantKind.ACTOR }.forEach { lines += actorLine(it) }
        participants.filter { it.kind != ParticipantKind.ACTOR }.forEach { lines += participantLine(it) }
    }

    /** The display name is kept with `as` when the alias had to be sanitised. */
    private fun actorLine(actor: SequenceParticipant): String =
        if (actor.label == actor.alias) "    actor ${actor.alias}" else "    actor ${actor.alias} as ${escapeSequence(actor.label)}"

    private fun participantLine(participant: SequenceParticipant): String =
        "    participant ${participant.alias} as ${escapeSequence(participant.label)}"

    private fun collectParticipants(paths: List<SequencePath>): List<SequenceParticipant> {
        val participants = linkedMapOf<String, SequenceParticipant>()
        paths.forEach { path ->
            path.messages.forEach { message ->
                if (message.from.alias !in participants) participants[message.from.alias] = message.from
                if (message.to.alias !in participants) participants[message.to.alias] = message.to
            }
        }
        return participants.values.toList()
    }

    private fun appendMessages(
        lines: MutableList<String>,
        messages: List<SequenceMessage>,
        indent: String = "    "
    ) {
        var depth = ""
        messages.forEach { message ->
            when (message.loop) {
                SequenceLoopEdge.OPEN -> {
                    lines += "$indent${depth}loop ${escapeSequence(message.label)}"
                    depth += "    "
                    return@forEach
                }
                SequenceLoopEdge.CLOSE -> {
                    depth = depth.dropLast(4)
                    lines += "$indent${depth}end"
                    return@forEach
                }
                null -> Unit
            }
            val pad = indent + depth
            if (message.note) {
                lines += "${pad}Note over ${message.from.alias}: ${escapeSequence(message.label)}"
                return@forEach
            }
            if (message.rules.isNotEmpty()) {
                lines += "$pad%% rules: " + message.rules.joinToString(", ") { it.replace(Regex("[;\\s]+"), " ").trim() }
            }
            val arrow = if (message.dashed) "-->>" else "->>"
            lines += "$pad${message.from.alias}$arrow${message.to.alias}: ${escapeSequence(message.label)}"
        }
    }

    /** The longest part of the first [length] messages that leaves no loop block open. */
    private fun balancedPrefix(messages: List<SequenceMessage>, length: Int): Int {
        var depth = 0
        var balanced = 0
        messages.take(length).forEachIndexed { index, message ->
            when (message.loop) {
                SequenceLoopEdge.OPEN -> depth++
                SequenceLoopEdge.CLOSE -> depth--
                null -> Unit
            }
            if (depth == 0) balanced = index + 1
        }
        return balanced
    }

    /** The longest part of the last [length] messages that closes every loop block it holds. */
    private fun balancedSuffix(messages: List<SequenceMessage>, length: Int): Int {
        var depth = 0
        var balanced = 0
        messages.takeLast(length).asReversed().forEachIndexed { index, message ->
            when (message.loop) {
                SequenceLoopEdge.CLOSE -> depth++
                SequenceLoopEdge.OPEN -> depth--
                null -> Unit
            }
            if (depth == 0) balanced = index + 1
        }
        return balanced
    }

    private fun commonPrefixLength(messageLists: List<List<SequenceMessage>>): Int {
        val shortestLength = messageLists.minOf { it.size }
        var index = 0
        while (index < shortestLength && messageLists.all { it[index] == messageLists.first()[index] }) {
            index++
        }
        return index
    }

    private fun commonSuffixLength(
        messageLists: List<List<SequenceMessage>>,
        prefixLength: Int
    ): Int {
        val shortestLength = messageLists.minOf { it.size }
        var suffixLength = 0
        while (suffixLength < shortestLength - prefixLength) {
            val candidate = messageLists.first()[messageLists.first().size - 1 - suffixLength]
            if (!messageLists.all { it[it.size - 1 - suffixLength] == candidate }) {
                break
            }
            suffixLength++
        }
        return suffixLength
    }

    private fun flowchartNodeId(prefix: String, value: String): String =
        "${prefix}_${value.replace(Regex("[^A-Za-z0-9_]"), "_")}"

    private fun flowchartPrefix(nodeType: FlowGraphNodeType): String =
        when (nodeType) {
            FlowGraphNodeType.START -> "start"
            FlowGraphNodeType.ACTION -> "action"
            FlowGraphNodeType.OUTCOME -> "event"
            FlowGraphNodeType.READ_MODEL -> "readModel"
            FlowGraphNodeType.POLICY -> "policy"
            FlowGraphNodeType.NOOP -> "noop"
        }

    /** A noop node is told apart by its id: two commands can have the same label. */
    private fun mermaidNodeId(node: FlowGraphNode): String =
        if (node.type == FlowGraphNodeType.NOOP) flowchartNodeId("noop", node.id.removePrefix("noop:").replace(':', '_'))
        // a qualified call (ZFL-X8) is labelled with its command only, which another one may have too
        else flowchartNodeId(flowchartPrefix(node.type), if (node.type == FlowGraphNodeType.ACTION) node.id.removePrefix("command:") else node.label)

    private fun flowchartOutcomeNodeId(commandName: String, outcome: String): String =
        flowchartNodeId("outcome", "${commandName}_$outcome")

    private fun FlowGraphNode.isOutcomeLike(): Boolean =
        type == FlowGraphNodeType.OUTCOME || type == FlowGraphNodeType.READ_MODEL

    /**
     * The policy's title, else its `when … do …` text, with its actor or timer as first line like a start.
     * Already escaped for a quoted flowchart label: its parts are joined with a real `<br/>`.
     */
    private fun policyLabel(policy: ZflPolicy): String {
        val text = policy.title ?: ("when ${policy.triggers.joinToString(", ")} do ${policy.command}" +
            (if (policy.condition != null) " if ${policy.condition}" else ""))
        val marker = policy.timer?.let { "⏳ $it" } ?: policy.actor?.let { "👤 $it" }
        return if (marker == null) escape(text) else "${escape(marker)}<br/>${escape(text)}"
    }

    private fun flowchartPolicyNodeId(policy: ZflPolicy): String =
        flowchartNodeId(
            "policy",
            "when ${policy.triggers.joinToString(",")} do ${policy.command}" +
                (if (policy.condition != null) " if ${policy.condition}" else "")
        )

    /** Entity codes (`#quot;`) are Mermaid's way to write these characters inside a quoted flowchart label. */
    private fun escape(value: String): String = entityCoded(value, flowchartEntities)

    /** `:` is allowed after the first one of a message; `#`, `;` and `<`/`>` get entity codes. */
    private fun escapeSequence(value: String): String = escapeSequenceText(value)

    private val flowchartEntities = mapOf('#' to "#35;", '"' to "#quot;", '<' to "#lt;", '>' to "#gt;")

    private fun entityCoded(value: String, entities: Map<Char, String>): String =
        buildString { value.forEach { append(entities[it] ?: it) } }
}

private const val NL = '\n'
private val sequenceEntities = mapOf('#' to "#35;", ';' to "#59;", '<' to "#lt;", '>' to "#gt;")

/** Text of a sequence diagram message, note or participant label: one line, with entity codes for what Mermaid reads as syntax. */
internal fun escapeSequenceText(value: String): String =
    buildString { value.replace(NL, ' ').forEach { append(sequenceEntities[it] ?: it) } }
