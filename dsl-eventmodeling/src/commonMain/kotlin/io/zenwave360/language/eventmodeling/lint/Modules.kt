package io.zenwave360.language.eventmodeling.lint

import io.zenwave360.language.zdl.ZdlLookup

/** A module: a ZDL among the files of the host or, for a system of a ZFL without one, only its [name]. */
internal class Module(val name: String, val file: ZdlFile?) {
    val zdl: ZdlLookup? get() = file?.zdl
}

internal sealed interface ModuleMatch {
    data class Found(val module: Module, val zdl: ZdlLookup) : ModuleMatch

    data class Failed(val ruleId: String, val message: String) : ModuleMatch
}

/** The modules of the ZDLs of the host, seen from one event model (spec:flows/event-modeling#em-r6). */
internal class Modules(eventModelFile: String, files: List<ZdlFile>) {

    private inner class Candidate(val id: String, val files: List<ZdlFile>, val tied: Boolean) {
        val module = Module(id, files.first())
        val names: Set<String> = id.split(':').map(::normalized).filter { it.isNotEmpty() }.let { parts -> parts.indices.map { parts.drop(it).joinToString("") }.toSet() }
    }

    private val files = files.distinctBy { Paths.key(it.path) }
    private val candidates: List<Candidate> = this.files.groupBy(::identity).filterKeys { it.isNotEmpty() }.map { (id, copies) ->
        val closest = copies.maxOf { Paths.shared(it.path, eventModelFile) }.let { most -> copies.filter { Paths.shared(it.path, eventModelFile) == most } }
        Candidate(id, closest, closest.size > 1)
    }
    private val byPath: Map<String, Module> by lazy {
        val byId = candidates.associate { it.id to it.module }
        this.files.mapNotNull { file -> byId[identity(file)]?.let { Paths.key(file.path) to it } }.toMap()
    }

    val all: List<Module> get() = candidates.map { it.module }

    fun find(name: String): ModuleMatch {
        val found = candidates.filter { normalized(name) in it.names }
        val candidate = found.singleOrNull()
        return when {
            found.isEmpty() -> ModuleMatch.Failed("em.module-missing", "No ZDL has an id that ends in '$name'.")
            candidate == null -> ModuleMatch.Failed("em.module-ambiguous", "'$name' may be ${found.joinToString(" or ") { it.id }}: write the longer name.")
            candidate.tied -> ModuleMatch.Failed("em.module-ambiguous", "'$name' is ${candidate.id}, which several files have: ${candidate.files.joinToString(", ") { it.path }}.")
            else -> candidate.module.zdl?.let { ModuleMatch.Found(candidate.module, it) }
                ?: ModuleMatch.Failed("em.zdl-invalid", "The ZDL of '$name' has syntax errors: ${candidate.files.single().path}.")
        }
    }

    fun named(name: String): Module? = (find(name) as? ModuleMatch.Found)?.module

    /** The module of the ZDL that [file] points to as [relative]. */
    fun at(relative: String, file: String): Module? = byPath[Paths.resolve(relative, file)]

    /** The `id` of a ZDL or, when it has none, the name of its file. */
    private fun identity(file: ZdlFile): String = file.id ?: Paths.name(file.path).removeSuffix(".zdl").removeSuffix("domain-model").removeSuffix("-")

    companion object {
        fun normalized(name: String): String = name.lowercase().filterNot { it in "-_. " }
    }
}
