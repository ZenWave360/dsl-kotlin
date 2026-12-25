package io.zenwave360.language.eventmodeling.lint

/** Paths and file URIs of any system, compared by their folders: with `/` or `\`, and whatever their case. */
internal object Paths {
    private val GENERATED = setOf("target", "build", "node_modules")
    private val ENCODED = Regex("(?:%[0-9A-Fa-f]{2})+")

    fun segments(path: String): List<String> = path.replace('\\', '/').split('/').map(::decoded).fold(emptyList()) { done, segment ->
        when {
            segment.isEmpty() || segment == "." -> done
            segment == ".." && done.isNotEmpty() && done.last() != ".." -> done.dropLast(1)
            else -> done + segment
        }
    }

    /** A file URI has `my%20models` where a ZFL has `my models`. */
    private fun decoded(segment: String): String =
        if ('%' !in segment) segment else ENCODED.replace(segment) { run -> run.value.split('%').drop(1).map { it.toInt(16).toByte() }.toByteArray().decodeToString() }

    fun key(path: String): String = segments(path).joinToString("/").lowercase()

    fun name(path: String): String = segments(path).lastOrNull().orEmpty()

    /** [relative] as it is written in [file], as a key. */
    fun resolve(relative: String, file: String): String =
        if (isAbsolute(relative)) key(relative) else key(file.replace('\\', '/').substringBeforeLast('/', "") + "/" + relative)

    private fun isAbsolute(path: String) = path.startsWith("/") || path.startsWith("\\") || Regex("^[A-Za-z][A-Za-z0-9+.-]*:").containsMatchIn(path)

    /** How many folders two files share from the root. */
    fun shared(a: String, b: String): Int = segments(a).dropLast(1).zip(segments(b).dropLast(1)).takeWhile { (x, y) -> x.equals(y, ignoreCase = true) }.size

    /** Whether [path], a file or a folder, is outside every hidden or generated folder that [from] is not in too. */
    fun isOffered(path: String, from: String): Boolean {
        val folders = segments(path).let { if (it.lastOrNull()?.contains(Regex("\\.z[df]l$")) == true) it.dropLast(1) else it }
        val own = segments(from).dropLast(1)
        val common = folders.zip(own).takeWhile { (x, y) -> x.equals(y, ignoreCase = true) }.size
        return folders.drop(common).none { (it.startsWith(".") && it != "..") || it in GENERATED }
    }
}
