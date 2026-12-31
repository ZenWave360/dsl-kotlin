package io.zenwave360.language.eventflow.view

import io.zenwave360.language.zfl.semantic.ZflFlow

/** A selectable execution path through a ZFL flow. */
data class FlowVariant(
    val id: String,
    val title: String,
    /** The end outcome of the path. Empty when the variant does not say. */
    val outcome: String = "",
    /** The start followed by the choices taken, in order: what [title] is written from (spec:flows/eventflow#ef-r25). */
    val steps: List<String> = emptyList()
)

data class ZflFlowVariant(
    val variant: FlowVariant,
    val path: SequencePath
)

/**
 * Enumerates variants in precisely the order used by ZFL sequence diagrams.
 * Keeping the identifier and title construction here lets every consumer name
 * the same execution path without depending on dsl-views.
 */
fun zflFlowVariants(
    flow: ZflFlow,
    maxCommandVisitsPerPath: Int = 2
): List<ZflFlowVariant> = zflFlowPaths(flow, maxCommandVisitsPerPath).filter { it.drawn }.map { ZflFlowVariant(it.variant, it.path) }

/** A [path] of a flow and the [variant] it is of, and whether the diagrams draw that variant with this path. */
internal class ZflFlowPath(val variant: FlowVariant, val path: SequencePath, val drawn: Boolean)

/**
 * Every path of [flow], the ones that differ only in the turns of their cycles too, which the diagrams draw as one variant
 * (spec:flows/eventflow#ef-r27). The ids count all of them, so a variant without a cycle keeps its id, and the one that stands for
 * the others keeps its first path's. A path that is not drawn is of the variant that is: the one drawn the same, else the first
 * that draws it with one more cycle.
 */
internal fun zflFlowPaths(flow: ZflFlow, maxCommandVisitsPerPath: Int): List<ZflFlowPath> {
    val paths = ZflSequencePaths(flow, maxCommandVisitsPerPath).paths()
    val ordered = flow.end.endOutcomes.keys.flatMap { outcome -> paths.filter { it.endOutcome == outcome } }
    val shown: List<Any> = ordered.map { it.endOutcome to it.drawn }
    val withMore = mutableMapOf<Any, Int>()
    ordered.forEachIndexed { index, path -> path.withoutACycle().forEach { withMore.getOrPut(path.endOutcome to it) { index } } }
    // a path without a cycle is only ever itself, but one with cycles may be drawn as another is
    fun drawnBy(index: Int): Int = withMore[shown[index]]?.let(::drawnBy) ?: if (ordered[index].parts.isEmpty()) index else shown.indexOf(shown[index])
    return ordered.mapIndexed { index, path ->
        val drawn = drawnBy(index)
        val of = ordered[drawn]
        val steps = sequenceVariantSteps(of)
        ZflFlowPath(FlowVariant("sequence:${of.endOutcome}:$drawn", variantTitle(steps, of.endOutcome), of.endOutcome, steps), path, drawn == index)
    }
}

fun sequenceVariantSteps(path: SequencePath): List<String> = listOf(path.start.name) + path.drawnChoiceLabels

fun sequenceVariantTitle(path: SequencePath): String = variantTitle(sequenceVariantSteps(path), path.endOutcome)

/** `from X → a → b to Z`: the start, the choices taken and the end outcome (spec:flows/eventflow#ef-r20). */
fun variantTitle(steps: List<String>, outcome: String): String = buildString {
    append("from ")
    append(steps.firstOrNull().orEmpty())
    steps.drop(1).forEach { append(" → ").append(it) }
    append(" to ")
    append(outcome)
}
