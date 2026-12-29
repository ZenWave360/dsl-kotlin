package io.zenwave360.language.eventmodeling.navigation

/**
 * The screens and the actions as a flowchart of Mermaid, for a document (spec:flows/navigation-map#nav-r9): each actor is a group, the
 * errors are dotted, and the ids are numbers, as a name may be a word of Mermaid.
 */
fun NavigationGraph.toMermaid(): String {
    val ids = (screens.map { it.id } + actions.map { it.id }).withIndex().associate { (at, id) -> id to "n${at + 1}" }
    val lines = mutableListOf("flowchart LR")
    screens.groupBy { it.actor }.entries.forEachIndexed { at, (actor, own) ->
        val margin = if (actor == null) "  " else "    "
        if (actor != null) lines += "  subgraph g${at + 1}[${quoted(own.first().actorTitle ?: actor)}]"
        own.forEach { screen ->
            lines += "$margin${ids[screen.id]}[${quoted(screen.title)}]"
            actions.filter { it.screen == screen.id }.forEach { lines += "$margin${ids[it.id]}([${quoted(it.title)}])" }
        }
        if (actor != null) lines += "  end"
    }
    edges.forEach { edge ->
        val label = when (edge.kind) {
            NavigationEdgeKind.SUCCESS, NavigationEdgeKind.FAILURE -> "|${quoted(edge.names.joinToString(", "))}|"
            NavigationEdgeKind.OPEN -> "|\"open\"|"
            NavigationEdgeKind.ACTION, NavigationEdgeKind.NEXT -> ""
        }
        val arrow = if (edge.kind == NavigationEdgeKind.FAILURE || edge.kind == NavigationEdgeKind.NEXT) "-.->" else "-->"
        lines += "  ${ids[edge.from]} $arrow$label ${ids[edge.to]}"
    }
    return lines.joinToString("\n", postfix = "\n")
}

/** Between quotes only the characters that mean something to Mermaid or to HTML have to be written by their code. */
private fun quoted(text: String): String =
    text.map { if (it in "\"#&<>`\\") "#${it.code};" else if (it.isWhitespace()) " " else it.toString() }.joinToString("", "\"", "\"")
