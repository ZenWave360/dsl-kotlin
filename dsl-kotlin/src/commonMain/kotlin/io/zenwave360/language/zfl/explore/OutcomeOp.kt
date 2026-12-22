package io.zenwave360.language.zfl.explore

import io.zenwave360.language.eventflow.view.SequenceAnswer
import io.zenwave360.language.eventflow.view.SequenceMark
import io.zenwave360.language.eventflow.view.SequenceRunOutcome

/** What an outcome of a command does, an operation at a time ([operationsOf]); shared by the explorer and the walk. */
internal sealed interface OutcomeOp {
    /** The run the operation is of. */
    val run: Int

    data class Enter(override val run: Int) : OutcomeOp
    data class Move(override val run: Int) : OutcomeOp
    data class Mark(val mark: SequenceMark) : OutcomeOp {
        override val run: Int get() = mark.run
    }
}

/**
 * What [option] does, in order: the runs start, their conditions are evaluated and their members read, and each run moves
 * its own member. A run moves it when it starts, before its calls, unless a condition or a read of it, or of a call under
 * it, comes later: then after the last of them, so that they see the state the command found. Whether a call answered does
 * not hold it back. A run that ends in a `noop` does not move it (spec:dsl-kotlin/flow-explorer#fx-r15).
 */
internal fun operationsOf(option: SequenceRunOutcome): List<OutcomeOp> {
    val base = option.runs.indices.flatMap { run -> listOf(OutcomeOp.Enter(run)) + option.marks.filter { it.after == run + 1 }.map { OutcomeOp.Mark(it) } }
    val moves = option.runs.indices.filter { option.runs[it].noop == null }.groupBy { run ->
        base.indexOfLast { it is OutcomeOp.Mark && it.mark !is SequenceAnswer && (it.run == run || isUnder(it.run, run, option)) }.takeIf { it >= 0 } ?: base.indexOf(OutcomeOp.Enter(run))
    }
    return base.flatMapIndexed { index, op -> listOf(op) + moves[index].orEmpty().map { OutcomeOp.Move(it) } }
}

/** Whether the run [ancestor] called the run [index], at any depth. */
internal fun isUnder(index: Int, ancestor: Int, option: SequenceRunOutcome): Boolean {
    var at = option.callers.getOrNull(index)
    while (at != null) {
        if (at == ancestor) return true
        at = option.callers.getOrNull(at)
    }
    return false
}
