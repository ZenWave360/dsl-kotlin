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
): List<ZflFlowVariant> {
    val paths = ZflSequencePaths(flow, maxCommandVisitsPerPath).paths()
    val ordered = flow.end.endOutcomes.keys.flatMap { outcome -> paths.filter { it.endOutcome == outcome } }
    // A cycle is one variant whatever its number of turns (spec:flows/eventflow#ef-r26). The ids count the paths before they
    // are merged, so a variant without a cycle keeps its id; the one that stands for a cycle keeps its first path's.
    val withoutTurns = ordered.mapNotNull { path -> path.withoutTurns()?.let { Triple(path.endOutcome, it.first, it.second) } }.toSet()
    val seen = mutableSetOf<Triple<String, List<SequenceMessage>, List<String>>>()
    return ordered
        .mapIndexed { index, path -> index to path }
        .filter { (_, path) -> path.loop != null || Triple(path.endOutcome, path.messages, path.choices) !in withoutTurns }
        .filter { (_, path) -> path.loop == null || seen.add(Triple(path.endOutcome, path.drawnMessages, path.drawnChoiceLabels)) }
        .map { (index, path) ->
            ZflFlowVariant(
                variant = FlowVariant(
                    id = "sequence:${path.endOutcome}:$index",
                    title = sequenceVariantTitle(path),
                    outcome = path.endOutcome,
                    steps = sequenceVariantSteps(path)
                ),
                path = path
            )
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
