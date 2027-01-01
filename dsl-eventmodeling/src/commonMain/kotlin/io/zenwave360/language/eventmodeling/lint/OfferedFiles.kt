package io.zenwave360.language.eventmodeling.lint

import io.zenwave360.language.zdl.ZdlLookup
import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.ZflModel
import io.zenwave360.language.zfl.ZflParser
import io.zenwave360.language.zfl.semantic.ZflSemanticAnalyzer
import io.zenwave360.language.zfl.semantic.ZflSemanticModel
import kotlin.jvm.JvmStatic

/**
 * A ZDL that the host has. It is parsed at most once, and only if a check needs it, so a host with many files can offer all of
 * them; one that checks often keeps the same object while the text does not change.
 */
class ZdlFile private constructor(
    val path: String,
    private val text: (() -> String)?,
    parsed: ZdlModel?,
    /** Whether the project names it in its `spec` block: it goes before the others with its `id` (spec:flows/project-spec#ps-r5). */
    val isOfProject: Boolean = false,
) {
    constructor(path: String, text: String) : this(path, { text }, null)

    constructor(path: String, text: String, isOfProject: Boolean) : this(path, { text }, null, isOfProject)

    constructor(path: String, model: ZdlModel) : this(path, null, model)

    /** Null when it was given parsed. */
    internal val content: String? by lazy { text?.invoke() }

    /** The `id` of its `config`, read without parsing the rest. */
    internal val id: String? by lazy { (if (parsed != null) ZdlLookup(parsed).id else ZdlParser().readId(content.orEmpty()))?.takeIf { it.isNotBlank() } }

    private val source: ZdlModel by lazy { parsed ?: ZdlParser().parseModel(content.orEmpty()) }

    /** Null when it has syntax errors. */
    internal val zdl: ZdlLookup? by lazy { ZdlLookup(source).takeUnless { it.hasSyntaxErrors } }

    /** The first one, with its line. */
    internal val syntaxError: String? get() = syntaxError(source.getProblems())

    /** False when it surely has no `@listener` of [event], without parsing it. */
    internal fun mayListenTo(event: String): Boolean = content?.let { "@listener" in it && event in it } ?: true

    private val words: String? by lazy { content?.replace("_", "")?.lowercase() }

    /** False when it surely has nothing called [normalized], without parsing it. */
    internal fun mayName(normalized: String): Boolean = words?.contains(normalized) ?: true

    companion object {
        /** A file whose text is read when it is needed. */
        @JvmStatic
        fun lazily(path: String, text: () -> String): ZdlFile = ZdlFile(path, text, null)
    }
}

private fun syntaxError(problems: List<Map<String, Any?>>): String? =
    problems.filter { it["path"] == "syntax" || it["path"] == "parser" }.map { (it["location"] as? IntArray)?.getOrNull(2) to it["message"] }
        .minByOrNull { (line, _) -> line ?: 1 }?.let { (line, message) -> "Line ${line ?: 1}: $message" }

/** A ZFL that the host has, parsed at most once and only if a check needs it, as a [ZdlFile]. */
class ZflFile private constructor(val path: String, private val text: (() -> String)?, parsed: ZflModel?) {
    constructor(path: String, text: String) : this(path, { text }, null)

    constructor(path: String, model: ZflModel) : this(path, null, model)

    private val content: String? by lazy { text?.invoke() }

    private val source: ZflModel by lazy { parsed ?: ZflParser().parseModel(content.orEmpty(), path) }

    /** False when it surely names none of [names], whatever their case, without parsing it. */
    internal fun mayNameAnyOf(names: Collection<String>): Boolean = content?.let { text -> names.any { text.contains(it, ignoreCase = true) } } ?: true

    /** The first one, with its line. */
    internal val syntaxError: String? get() = syntaxError(source.getProblems())

    /** Null when it cannot be parsed. */
    internal val model: ZflSemanticModel? by lazy { if (syntaxError != null) null else ZflSemanticAnalyzer().analyze(source) }

    /** The files in the `@zdl` of [system], as they are written. */
    internal fun zdlsOf(system: String): List<String> {
        val declared = ((source.getSystems()[system] as? Map<*, *>)?.get("options") as? Map<*, *>)?.get("zdl")
        return (if (declared is List<*>) declared else listOf(declared)).filterNotNull().map { it.toString() }
    }

    companion object {
        /** A file whose text is read when it is needed. */
        @JvmStatic
        fun lazily(path: String, text: () -> String): ZflFile = ZflFile(path, text, null)
    }
}
