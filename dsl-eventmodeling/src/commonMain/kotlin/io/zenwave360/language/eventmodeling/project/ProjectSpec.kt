package io.zenwave360.language.eventmodeling.project

import io.zenwave360.language.eventmodeling.yaml.problem
import io.zenwave360.language.eventmodeling.yaml.yamlDocuments
import it.krzeminski.snakeyaml.engine.kmp.exceptions.YamlEngineException
import it.krzeminski.snakeyaml.engine.kmp.nodes.MappingNode
import it.krzeminski.snakeyaml.engine.kmp.nodes.Node
import it.krzeminski.snakeyaml.engine.kmp.nodes.ScalarNode
import it.krzeminski.snakeyaml.engine.kmp.nodes.SequenceNode
import kotlin.jvm.JvmStatic

/** The kinds of files of a spec, with their [key] in the block. */
enum class SpecFileKind(val key: String) {
    USE_CASES("useCases"),
    EVENT_MODELS("eventModels"),
    ZDL("zdl"),
    ZFL("zfl"),
    OPENAPI("openapi"),
    ASYNCAPI("asyncapi"),
    ITERATIONS("iterations"),
    GLOSSARY("glossary"),
    ADRS("adrs"),
}

/**
 * What goes with the files of `iterations` (spec:flows/project-spec#ps-r14). [contract] and [report] are names of files in the folder of
 * an iteration. [board] is a path from the root of the repository of the `project.md`, whatever the `from` of the entry, or an address.
 */
class IterationNames(val contract: String, val report: String, val board: String) {
    val isBoardAddress: Boolean get() = ProjectSpec.isAddress(board)

    companion object {
        val DEFAULT = IterationNames("verification-contract.md", "assurance-report.md", "docs/tasks.md")
    }
}

/**
 * One path of the block, as it is written, with its [line] from 1. A `*` stands for any text of one name, and a `**` for any number of
 * folders, none included. One that the block does not write [isDefault], and it is no error that no place has it. [names] are only of `iterations`.
 */
class SpecFile(val kind: SpecFileKind, val path: String, val line: Int, val isDefault: Boolean, val names: IterationNames?) {
    constructor(kind: SpecFileKind, path: String, line: Int) : this(kind, path, line, false, null)

    /** The names of the path, from its place. */
    val segments: List<String> = path.split('/').filter { it.isNotEmpty() && it != "." }
    val isPattern: Boolean get() = '*' in path

    /** Whether the file with these names from the same place is one of them. */
    fun matches(names: List<String>): Boolean = matches(0, names, 0)

    private fun matches(index: Int, names: List<String>, at: Int): Boolean = when {
        index == segments.size -> at == names.size
        isAnyFolders(index) -> matches(index + 1, names, at) || at < names.size && matches(index, names[at]) && matches(index, names, at + 1)
        else -> at < names.size && matches(index, names[at]) && matches(index + 1, names, at + 1)
    }

    /** Whether the name at [index] of the path is a `**`. */
    fun isAnyFolders(index: Int): Boolean = segments[index] == ANY_FOLDERS

    /** Whether [name] may be the one at [index] of the path, or one of the folders of its `**`. A hidden one is only itself. */
    fun matches(index: Int, name: String): Boolean {
        val segment = segments[index]
        if (isAnyFolders(index)) return !name.startsWith('.') && name !in NOT_LOOKED_INTO
        if ('*' !in segment) return segment == name
        return (!name.startsWith('.') || segment.startsWith('.')) && Regex(segment.split('*').joinToString("[^/]*") { Regex.escape(it) }).matches(name)
    }

    internal companion object {
        const val ANY_FOLDERS = "**"
        /** Folders with copies of the files of a project. */
        private val NOT_LOOKED_INTO = setOf("node_modules", "target", "build", "dist")
    }
}

/** Where some [files] are: the first place of [from] that has each one, a folder from the root of the repository or an address. Without [from], the repository. */
class SpecEntry(val from: List<String>, val files: List<SpecFile>)

/** What is wrong in the block, at a [line] from 1. */
class ProjectSpecProblem(val message: String, val line: Int)

/**
 * The `spec` block of `docs/project.md` (spec:flows/project-spec#ps-r2): the files that a project uses. It only says what is written;
 * the host finds the files, place by place (spec:flows/project-spec#ps-r3). What is wrong is a problem and is left out of [entries].
 * [defaults] are the files of the repository to look for, of the kinds that the block does not name and have a place by convention.
 */
class ProjectSpec private constructor(val entries: List<SpecEntry>, val problems: List<ProjectSpecProblem>, val defaults: SpecEntry) {
    companion object {
        /** The block of a `project.md`, or null when it has none. */
        @JvmStatic
        fun read(text: String): ProjectSpec? {
            val lines = text.removePrefix("\uFEFF").lines()
            if (lines.first().trimEnd() != "---") return null
            val end = lines.withIndex().drop(1).firstOrNull { it.value.trimEnd() == "---" || it.value.trimEnd() == "..." }?.index ?: return null
            val root = try {
                yamlDocuments(lines.subList(1, end).joinToString("\n")).firstOrNull()
            } catch (e: YamlEngineException) {
                return ProjectSpec(emptyList(), listOf(e.problem().let { ProjectSpecProblem(it.message, it.line + 2) }), SpecEntry(emptyList(), emptyList()))
            }
            val spec = (root as? MappingNode)?.value?.firstOrNull { (it.keyNode as? ScalarNode)?.value == "spec" } ?: return null
            return Reader().read(spec.keyNode, spec.valueNode)
        }

        internal fun isAddress(place: String): Boolean = ADDRESS.containsMatchIn(place)
        private val ADDRESS = Regex("^[A-Za-z][A-Za-z0-9+.-]+:")
        private val DRIVE = Regex("^[A-Za-z]:")
        private const val FROM = "from"
        private const val FILES = "files"
        private val GROUP = listOf(FILES, "contract", "report", "board")
        private val WEB = Regex("^https?://[^/]", RegexOption.IGNORE_CASE)
        private val DEFAULTS = mapOf(SpecFileKind.ITERATIONS to "docs/iterations/*/iteration.md", SpecFileKind.GLOSSARY to "GLOSSARY.md", SpecFileKind.ADRS to "docs/adr/*.md")
        private val KINDS = SpecFileKind.entries.associateBy { it.key }
    }

    private class Reader {
        private val problems = mutableListOf<ProjectSpecProblem>()
        /** The kinds that the block names, also in a wrong way: the convention does not count for them. */
        private val named = mutableSetOf<SpecFileKind>()

        fun read(key: Node, value: Node): ProjectSpec {
            val entries = (value as? SequenceNode)?.value
            if (entries.isNullOrEmpty()) problem(key, "spec is a list of places with their files")
            val read = entries.orEmpty().mapNotNull(::entry)
            val defaults = DEFAULTS.filterKeys { it !in named }.map { (kind, path) -> SpecFile(kind, path, key.line(), true, namesOf(kind)) }
            return ProjectSpec(read, problems, SpecEntry(emptyList(), defaults))
        }

        private fun entry(node: Node): SpecEntry? {
            if (node !is MappingNode) {
                problem(node, "An entry of spec has its files by kind: ${KINDS.keys.joinToString(", ")}")
                return null
            }
            val fields = node.value.map { ((it.keyNode as? ScalarNode)?.value).orEmpty() to it }
            val from = fields.filter { it.first == FROM }.flatMap { (_, field) -> texts(FROM, field.keyNode, field.valueNode) }.map { it.first.replace('\\', '/').trimEnd('/').ifEmpty { "." } }
            val files = mutableListOf<SpecFile>()
            var known = false
            for ((name, field) in fields) {
                if (name == FROM) continue
                val kind = KINDS[name]
                if (kind == null) {
                    problem(field.keyNode, "Unknown key $name: an entry of spec has from, ${KINDS.keys.joinToString(", ")}")
                    continue
                }
                known = true
                named += kind
                val group = field.valueNode
                if (kind == SpecFileKind.ITERATIONS && group is MappingNode) {
                    files += iterations(field.keyNode, group, from)
                    continue
                }
                for ((path, at) in texts(name, field.keyNode, field.valueNode)) file(kind, path, at, from)?.let { files += it }
            }
            if (!known) problem(node, "This entry of spec has no files")
            return SpecEntry(from, files).takeIf { files.isNotEmpty() }
        }

        /** The files of a group of `iterations`, with the names of what goes with them. */
        private fun iterations(key: Node, group: MappingNode, from: List<String>): List<SpecFile> {
            val fields = group.value.associateBy { ((it.keyNode as? ScalarNode)?.value).orEmpty() }
            for ((name, field) in fields) if (name !in GROUP) problem(field.keyNode, "Unknown key $name: iterations has ${GROUP.joinToString(", ")}")
            fun one(name: String, default: String, wrong: (String) -> String?): String {
                val field = fields[name] ?: return default
                val text = (field.valueNode as? ScalarNode)?.value?.trim()?.replace('\\', '/').orEmpty()
                val problem = if (text.isEmpty()) "$name has no value" else wrong(text)?.let { "$text $it" } ?: return text
                problem(if (text.isEmpty()) field.keyNode else field.valueNode, problem)
                return default
            }
            fun nameOnly(text: String) = if ('/' in text || '*' in text || text == "..") "is not a name: it is a file in the folder of each iteration" else null
            val names = IterationNames(
                one("contract", IterationNames.DEFAULT.contract, ::nameOnly),
                one("report", IterationNames.DEFAULT.report, ::nameOnly),
                one("board", IterationNames.DEFAULT.board) { text ->
                    when {
                        WEB.containsMatchIn(text) -> null
                        isAddress(text) || DRIVE.containsMatchIn(text) || text.startsWith('/') || text.split('/').any { it == ".." } -> "is neither a path from the root of the repository nor an address of the web"
                        '*' in text -> "has a *, and there is one board"
                        else -> null
                    }
                },
            )
            val files = fields[FILES] ?: return listOfNotNull(file(SpecFileKind.ITERATIONS, DEFAULTS.getValue(SpecFileKind.ITERATIONS), key, from, true, names))
            return texts(FILES, files.keyNode, files.valueNode).mapNotNull { (path, at) -> file(SpecFileKind.ITERATIONS, path, at, from, false, names) }
        }

        private fun namesOf(kind: SpecFileKind) = if (kind == SpecFileKind.ITERATIONS) IterationNames.DEFAULT else null

        private fun file(kind: SpecFileKind, written: String, node: Node, from: List<String>, isDefault: Boolean = false, names: IterationNames? = namesOf(kind)): SpecFile? {
            val path = written.replace('\\', '/')
            val wrong = when {
                isAddress(path) || path.startsWith('/') || DRIVE.containsMatchIn(path) -> "is not a relative path: its place goes in from"
                path.split('/').any { it == ".." } -> "leaves its place: another folder goes in from"
                path.endsWith('/') -> "is a folder"
                path.split('/').any { SpecFile.ANY_FOLDERS in it && it != SpecFile.ANY_FOLDERS } -> "has ** in a name: ** is a whole name of the path, any number of folders"
                path.split('/').last() == SpecFile.ANY_FOLDERS -> "is every folder: the name of its files is missing"
                '*' in path && from.any(::isAddress) -> "has a *, and an address does not list its files"
                else -> return SpecFile(kind, path, node.line(), isDefault, names)
            }
            problem(node, "$written $wrong")
            return null
        }

        /** A text or a list of them. */
        private fun texts(name: String, key: Node, value: Node): List<Pair<String, Node>> {
            val nodes = (value as? SequenceNode)?.value ?: listOf(value)
            val texts = nodes.mapNotNull { node -> (node as? ScalarNode)?.value?.trim()?.ifEmpty { null }?.let { it to node } }
            if (texts.isEmpty() || texts.size < nodes.size) problem(if (texts.isEmpty()) key else value, "$name is a path or a list of paths")
            return texts
        }

        private fun problem(node: Node, message: String) {
            problems += ProjectSpecProblem(message, node.line())
        }

        /** The first line of the block is the second one of the file. */
        private fun Node.line(): Int = (startMark?.line ?: 0) + 2
    }
}
