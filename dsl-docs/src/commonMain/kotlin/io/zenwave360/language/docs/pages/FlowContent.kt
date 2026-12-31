package io.zenwave360.language.docs.pages

import io.zenwave360.language.docs.DocsSource
import io.zenwave360.language.docs.internal.Anchors
import io.zenwave360.language.docs.internal.Markdown
import io.zenwave360.language.docs.internal.PageText
import io.zenwave360.language.docs.internal.problemText
import io.zenwave360.language.docs.internal.resolveRuleRef
import io.zenwave360.language.docs.internal.ruleAnchor
import io.zenwave360.language.docs.internal.ruleKey
import io.zenwave360.language.docs.internal.ruleTags
import io.zenwave360.language.eventflow.view.MermaidDiagramsView
import io.zenwave360.language.eventflow.view.MermaidSequenceDiagram
import io.zenwave360.language.eventflow.view.MermaidSequenceRenderMode
import io.zenwave360.language.eventflow.view.SequencePath
import io.zenwave360.language.eventflow.view.ZflFlowVariant
import io.zenwave360.language.eventflow.view.ZflSequencePaths
import io.zenwave360.language.eventflow.view.ZflToMermaidDiagramsTransformer
import io.zenwave360.language.eventflow.view.zflFlowVariants
import io.zenwave360.language.zfl.ZflParser
import io.zenwave360.language.zfl.semantic.ZflFlow
import io.zenwave360.language.zfl.semantic.ZflSemanticAnalyzer
import io.zenwave360.language.zfl.semantic.ZflSemanticModel

/**
 * A flow of a ZFL file, the first one unless [index] says another, and its diagrams, read once. [rendered] is null when they cannot
 * be made, and [failure] says why. A flow may have very many paths: with [later] their diagrams are made when someone asks for them.
 */
internal class FlowDocument(val source: DocsSource, index: Int = 0, later: Boolean = false) {

    /** [semantic] has only this flow, [happy] is its happy path and [first] has only the diagram of that one. */
    class Rendered(val semantic: ZflSemanticModel, val happy: SequencePath?, val first: MermaidDiagramsView, all: () -> MermaidDiagramsView) {
        val view: MermaidDiagramsView by lazy(all)
        val flow: ZflFlow? = semantic.flows.firstOrNull()

        /** End outcomes in `end {}` order, then any outcome only the diagrams know. */
        val outcomes: List<String> by lazy { ((flow?.end?.endOutcomes?.keys ?: emptySet()) + view.sequences.map { it.endOutcome }).distinct() }
    }

    val syntaxProblems: List<String> = ZflParser().parse(source.content).syntaxProblems.map { problemText(it) }

    /** The file as the parser gives it. */
    val model: Map<String, Any?>

    /** All the flows of the file. */
    val flows: List<ZflFlow>
    val rendered: Rendered?
    val failure: String?

    init {
        var result: Rendered? = null
        var reason: String? = null
        var found = emptyList<ZflFlow>()
        var parsed: Map<String, Any?> = emptyMap()
        try {
            val file = ZflParser().parseModel(source.content)
            parsed = file
            val all = ZflSemanticAnalyzer().analyze(file)
            found = all.flows
            val semantic = all.copy(flows = all.flows.drop(index).take(1))
            val flow = semantic.flows.firstOrNull()
            // Every path of the flow, which may be many: asked for once.
            val variants = flow?.let { zflFlowVariants(it) }.orEmpty()
            fun diagrams(of: List<ZflFlowVariant>) = ZflToMermaidDiagramsTransformer().transform(semantic, MermaidSequenceRenderMode.SEPARATE_VARIANTS, of)
            val happy = flow?.let { ZflSequencePaths(it).happy(variants.map { v -> v.path }) }
            result = Rendered(semantic, happy, diagrams(variants.filter { it.path === happy })) { diagrams(variants) }
            if (!later) result.view
        } catch (e: Exception) {
            reason = "cannot render the flow: ${e.message?.lineSequence()?.firstOrNull() ?: e::class.simpleName}"
        }
        model = parsed
        flows = found
        rendered = result
        failure = reason
    }
}

/**
 * The sections of the page of a flow, shared by `flows/<slug>.md` and the dossier. [context] is null when there are no ZDL
 * files, so no module links. [page] says how the text the user wrote is written.
 */
internal class FlowContent(
    private val document: FlowDocument.Rendered,
    private val anchors: Anchors,
    private val context: ArchitectureContext? = null,
    private val page: PageText = PageText.GENERATED,
) {
    private val flow = document.flow
    private val happy = document.first.sequences.firstOrNull()
    private val others by lazy { document.view.sequences.filter { !it.happy } }
    private val rules = flow?.rules.orEmpty()
    private val ruleList = rules.map { it.aggregate to it.name }

    private fun key(d: MermaidSequenceDiagram) = if (d.happy) "happy" else "variant:${d.title}"

    private fun code(text: String) = page.code(text)

    /** `## Happy path`: the sequence diagram of the path that takes the first alternative at every choice. */
    fun happyPath(): String {
        if (happy == null) return ""
        return buildString {
            append(anchors.heading(2, "Happy path", "happy"))
            append("Starts with ").append(code(happy.startLabel)).append(" and ends with the outcome ")
            append(code(happy.endOutcome)).append(".\n\n")
            append(Markdown.mermaid(happy.mermaid)).append('\n')
        }
    }

    /** `## Flowchart`. The page of a flow always has it; a dossier leaves out one without nodes. */
    fun flowchart(): String {
        if (page == PageText.DOSSIER && document.first.flowchart.lines().count { it.isNotBlank() } <= 1) return ""
        return buildString {
            append(anchors.heading(2, "Flowchart"))
            append("Every command and event of the flow, whichever path they belong to.\n\n")
            append(Markdown.mermaid(document.first.flowchart)).append('\n')
        }
    }

    /** `## Outcomes`: how the flow ends, with links to the paths. */
    fun outcomes(): String {
        val outcomes = document.outcomes
        if (outcomes.isEmpty()) return ""
        return buildString {
            append(anchors.heading(2, "Outcomes"))
            append("How the flow can end, the events that end it and the paths that lead there.\n\n")
            val rows = outcomes.map { outcome ->
                val paths = document.view.sequences.filter { it.endOutcome == outcome }.joinToString("<br>") { d ->
                    if (d.happy) anchors.link("happy", "Happy path") else anchors.link(key(d), page.heading(d.title))
                }
                listOf(code(outcome), flow?.end?.endOutcomes?.get(outcome)?.joinToString(", ") { code(it) }, paths)
            }
            append(Markdown.table(listOf("Outcome", "Terminal events", "Paths"), rows)).append('\n')
        }
    }

    /** `## Systems`. */
    fun systems(): String {
        val systems = document.semantic.systems.values
        if (systems.isEmpty()) return ""
        return buildString {
            append(anchors.heading(2, "Systems"))
            append("The systems that take part, the services they expose in this flow and the commands they run.")
            if (context != null) append(" A system with the name of a module links to the page of that module.")
            append("\n\n")
            val rows = systems.map { system ->
                val commands = flow?.commands.orEmpty().filter { it.system == system.name }.distinctBy { it.name }
                listOf(
                    code(system.name),
                    system.services.keys.joinToString(", ") { code(it) },
                    commands.joinToString(", ") { c ->
                        code(c.name) + if (c.rules.isEmpty()) "" else " (rules: " + c.rules.joinToString(", ") { ruleLink(it) } + ")"
                    },
                ) + listOf(moduleLink(system.name))
            }
            append(Markdown.table(listOf("System", "Services", "Commands", "Module"), rows)).append('\n')
        }
    }

    /** `## Rules`: the business rules of the flow and the commands that apply them. */
    fun rules(): String {
        if (rules.isEmpty()) return ""
        return buildString {
            append(anchors.heading(2, "Rules"))
            append("The business rules of the flow, and the commands that apply them.\n\n")
            for (rule in rules) {
                append(anchors.heading(3, page.heading(rule.name), ruleAnchor(rule.aggregate, rule.name)))
                if (rule.options.isNotEmpty()) append(ruleTags(rule.options)).append("\n\n")
                rule.javadoc?.takeIf { it.isNotBlank() }?.let { append(Markdown.javadoc(it)).append("\n\n") }
                rule.aggregate?.let { append("Aggregate: ").append(code(it)).append("\n\n") }
                if (rule.value.isNotBlank()) append(Markdown.inline(rule.value)).append("\n\n")
                val appliedBy = flow?.commands.orEmpty().filter { c -> c.rules.any { resolveRuleRef(it, ruleList) == ruleKey(rule.aggregate, rule.name) } }.map { it.name }
                if (appliedBy.isNotEmpty()) append("Applied by: ").append(appliedBy.joinToString(", ") { code(it) }).append("\n\n")
            }
        }
    }

    /** `## Alternative paths`: every path but the happy one, grouped by outcome. */
    fun alternativePaths(): String {
        if (others.isEmpty()) return ""
        return buildString {
            append(anchors.heading(2, "Alternative paths"))
            append("Every other way through the flow, one diagram per path, grouped by the outcome where it ends. ")
            append("The title of a path lists the choices it takes.\n\n")
            for (outcome in document.outcomes.filter { o -> others.any { it.endOutcome == o } }) {
                append(anchors.heading(3, if (page.safe) page.heading(outcome) else outcome))
                for (d in others.filter { it.endOutcome == outcome }) {
                    append(anchors.heading(4, page.heading(d.title), key(d)))
                    append(Markdown.mermaid(d.mermaid)).append('\n')
                }
            }
        }
    }

    private fun ruleLink(ref: String): String =
        resolveRuleRef(ref, ruleList)?.let { key -> anchors.link("rule:$key", page.heading(ref)) } ?: page.heading(ref)

    /** `../modules/<slug>.md` (or `../domain.md` for a single ZDL) when a module has the id of the system. */
    private fun moduleLink(system: String): String? {
        val module = context?.architecture?.modules?.firstOrNull { it.id == system && !it.referenced } ?: return null
        val page = context.pagePath(module) ?: return null
        return "[${Markdown.inline(module.name)}](../$page)"
    }

    companion object {
        /**
         * The Javadoc of the flow without its first words when they are the name of the flow ("Place Order Flow"), which the
         * heading already shows.
         */
        fun description(flow: ZflFlow?, name: String, page: PageText): String {
            var text = if (page.safe) flow?.description.orEmpty().trim().removePrefix("*").trim() else Markdown.javadoc(flow?.description)
            val words = name.replace(Regex("([a-z0-9])([A-Z])"), "$1 $2")
            if (words.isNotBlank() && text.startsWith(words, ignoreCase = true)) text = text.substring(words.length)
            // Lines that have only the comment marker, left at the start when the name was the first line.
            text = if (page.safe) text.lines().dropWhile { it.trim().removePrefix("*").isBlank() }.joinToString("\n") else text.trim()
            return if (text.isBlank()) "" else (if (page.safe) page.javadoc(text) else text) + "\n\n"
        }
    }
}
