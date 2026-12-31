package io.zenwave360.language.eventmodeling.yaml

import it.krzeminski.snakeyaml.engine.kmp.api.LoadSettings
import it.krzeminski.snakeyaml.engine.kmp.api.lowlevel.Compose
import it.krzeminski.snakeyaml.engine.kmp.api.lowlevel.Parse
import it.krzeminski.snakeyaml.engine.kmp.events.CollectionEndEvent
import it.krzeminski.snakeyaml.engine.kmp.events.CollectionStartEvent
import it.krzeminski.snakeyaml.engine.kmp.exceptions.MarkedYamlEngineException
import it.krzeminski.snakeyaml.engine.kmp.exceptions.ParserException
import it.krzeminski.snakeyaml.engine.kmp.exceptions.YamlEngineException
import it.krzeminski.snakeyaml.engine.kmp.nodes.Node

private const val MAX_DEPTH = 100

/** Why a text is not YAML and where, from 0 and in code points. */
internal class YamlProblem(val message: String, val line: Int, val column: Int)

internal fun YamlEngineException.problem(): YamlProblem {
    val marked = this as? MarkedYamlEngineException
    val mark = marked?.let { it.problemMark ?: it.contextMark }
    return YamlProblem("This is not YAML: ${marked?.problem ?: message}.", mark?.line ?: 0, mark?.column ?: 0)
}

/** The documents of a text; it throws a [YamlEngineException] when it is not YAML. */
internal fun yamlDocuments(text: String): List<Node> {
    checkDepth(text)
    return Compose(LoadSettings()).composeAll(text).toList()
}

/** The composer calls itself for each level, and thousands of them overflow the stack. The events come one by one. */
private fun checkDepth(text: String) {
    var depth = 0
    Parse(LoadSettings()).parse(text).forEach { event ->
        if (event is CollectionStartEvent && ++depth > MAX_DEPTH) throw ParserException("it has more than $MAX_DEPTH levels", event.startMark)
        if (event is CollectionEndEvent) depth--
    }
}
