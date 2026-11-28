package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zfl.semantic.ZflFlow

/** The data of one instance of a flow, as the [DataExtension] that owns it keeps it: names to values. */
typealias DataState = Map<String, String>

/** A predicate over the control state (member to lifecycle state) and the data, checked in every state. */
interface DataInvariant {
    val name: String
    fun holds(control: Map<String, String>, data: DataState): Boolean
}

/**
 * What the explorer does not know about data, supplied from outside (spec:dsl-kotlin/flow-explorer#fx-r8). v1 ships the
 * interface and no implementation: the explorer runs without one. An extension is derived from the text of the `rules` blocks of
 * one flow, written later by an agent, and says which text in [rulesHash]; [ZflRulesHash.of] is the hash it must match.
 */
interface DataExtension {
    /** The hash of the flow's `rules` text this extension was derived from, as [ZflRulesHash.of] gives it. */
    val rulesHash: String

    /** The data state of a new instance. */
    fun init(): DataState

    /** Whether [command] acts, given the data. */
    fun guard(command: String, data: DataState): Boolean

    /** How the data changes when [command] ends with [outcome] (an event or response name; null when it has none). */
    fun effect(command: String, outcome: String?, data: DataState): DataState

    /** Checked in every state. */
    val invariants: List<DataInvariant>
}

/** The key of a [DataExtension]: a hash of the text of the flow's `rules` (spec:dsl-kotlin/flow-explorer#fx-r8). */
object ZflRulesHash {
    /** 64-bit FNV-1a, in 16 hex digits, over each rule's name, aggregate, value, annotations and javadoc, in source order. Same on every platform. */
    fun of(flow: ZflFlow): String = of(flow.rules.joinToString("\u0001") { rule ->
        listOf(rule.name, rule.aggregate.orEmpty(), rule.value, rule.options.entries.joinToString(",") { "${it.key}=${it.value.orEmpty()}" }, rule.javadoc.orEmpty())
            .joinToString("\u0000")
    })

    internal fun of(text: String): String {
        var hash = 0xcbf29ce484222325uL.toLong()
        text.encodeToByteArray().forEach { hash = (hash xor (it.toLong() and 0xff)) * 0x100000001b3L }
        return hash.toULong().toString(16).padStart(16, '0')
    }

    /**
     * What the run says about [extension] for [flow]: it is ignored when its hash no longer matches, and this version does not
     * apply a matching one either, since it explores control only.
     */
    fun note(flow: ZflFlow, extension: DataExtension): String {
        val actual = of(flow)
        return if (extension.rulesHash == actual) "Data extension for rules $actual not applied: this version explores control only."
        else "Data extension ignored: its rules hash ${extension.rulesHash} does not match the flow's $actual."
    }
}
