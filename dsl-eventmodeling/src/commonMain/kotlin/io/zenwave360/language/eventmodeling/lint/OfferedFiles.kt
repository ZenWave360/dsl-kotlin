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
class ZdlFile private constructor(val path: String, private val text: (() -> String)?, parsed: ZdlModel?) {
    constructor(path: String, text: String) : this(path, { text }, null)

    constructor(path: String, model: ZdlModel) : this(path, null, model)

    private val content: String? by lazy { text?.invoke() }

    /** The `id` of its `config`, read without parsing the rest. */
    internal val id: String? by lazy { (if (parsed != null) ZdlLookup(parsed).id else ZdlParser().readId(content.orEmpty()))?.takeIf { it.isNotBlank() } }

    /** Null when it has syntax errors. */
    internal val zdl: ZdlLookup? by lazy { ZdlLookup(parsed ?: ZdlParser().parseModel(content.orEmpty())).takeUnless { it.hasSyntaxErrors } }

    /** False when it surely has no `@listener` of [event], without parsing it. */
    internal fun mayListenTo(event: String): Boolean = content?.let { "@listener" in it && event in it } ?: true

    companion object {
        /** A file whose text is read when it is needed. */
        @JvmStatic
        fun lazily(path: String, text: () -> String): ZdlFile = ZdlFile(path, text, null)
    }
}

/** A ZFL that the host has, parsed at most once and only if a check needs it, as a [ZdlFile]. */
class ZflFile private constructor(val path: String, private val text: (() -> String)?, parsed: ZflModel?) {
    constructor(path: String, text: String) : this(path, { text }, null)

    constructor(path: String, model: ZflModel) : this(path, null, model)

    private val source: ZflModel by lazy { parsed ?: ZflParser().parseModel(text?.invoke().orEmpty(), path) }

    /** Null when it cannot be parsed. */
    internal val model: ZflSemanticModel? by lazy {
        if (source.getProblems().any { it["path"] == "syntax" || it["path"] == "parser" }) null else ZflSemanticAnalyzer().analyze(source)
    }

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
