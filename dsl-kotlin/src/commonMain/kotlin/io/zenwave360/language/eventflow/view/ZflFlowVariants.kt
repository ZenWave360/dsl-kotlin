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
): List<ZflFlowVariant> = zflFlowPaths(flow, maxCommandVisitsPerPath).filter { it.drawn }.map { it.variant }

/** A path of a flow as a [variant] of its own, and whether the diagrams draw it: another one may stand for it. */
internal class ZflFlowPath(val variant: ZflFlowVariant, val drawn: Boolean)

/**
 * Every path of [flow], the ones that differ only in the turns of their cycles too, which the diagrams draw as one variant
 * (spec:flows/eventflow#ef-r27). The ids count all of them, so a variant without a cycle keeps its id, and the one that stands for
 * the others keeps its first path's.
 */
internal fun zflFlowPaths(flow: ZflFlow, maxCommandVisitsPerPath: Int): List<ZflFlowPath> {
    val paths = ZflSequencePaths(flow, maxCommandVisitsPerPath).paths()
    val ordered = flow.end.endOutcomes.keys.flatMap { outcome -> paths.filter { it.endOutcome == outcome } }
    val withoutACycle = ordered.flatMap { path -> path.withoutACycle().map { path.endOutcome to it } }.toSet()
    val seen = mutableSetOf<Any>()
    return ordered.mapIndexed { index, path ->
        val shown = path.endOutcome to path.drawn
        val drawn = shown !in withoutACycle && (path.parts.isEmpty() || seen.add(shown))
        // a path that is not drawn has every turn in its title, which tells it from the one that is
        val steps = if (drawn) sequenceVariantSteps(path) else listOf(path.start.name) + path.choiceLabels
        ZflFlowPath(ZflFlowVariant(FlowVariant("sequence:${path.endOutcome}:$index", variantTitle(steps, path.endOutcome), path.endOutcome, steps), path), drawn)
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
