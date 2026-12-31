package io.zenwave360.language.docs.dossier

/**
 * The paths of a dossier, relative to its base folder and without `.` or inner `..`, or addresses such as `https://…`. With [base], the
 * place of that folder, a path that leaves it and comes back is the one inside it.
 */
internal class Paths(base: String?, root: String? = null) {
    private val base: List<String> = place(base)

    /** The folder of the repository, when it is above [base]. */
    private val root: List<String>? = root?.let(::place)?.takeIf { this.base.take(it.size) == it }

    private fun place(path: String?) = path.orEmpty().replace('\\', '/').split('/').filter { it.isNotEmpty() && it != "." }

    /** How the document names a file: from the root of its repository, or else from the folder of the dossier. */
    fun shown(path: String): String {
        val root = root ?: return path
        if (ADDRESS.containsMatchIn(path)) return path
        val place = normal(base + path.segments())
        return if (place.take(root.size) == root) place.drop(root.size).joinToString("/") else path
    }

    /** A path as the caller gives it: nothing in it is encoded. */
    fun of(path: String): String = if (ADDRESS.containsMatchIn(path)) path else join(path.segments())

    /** What [href], a link written in the file [from], names. */
    fun resolve(from: String, href: String): String {
        if (ADDRESS.containsMatchIn(href)) return href
        val address = ADDRESS.find(from)?.value ?: return join(from.segments().dropLast(1) + href.segments().map(::decoded))
        // An address stays encoded, and nothing is above its root.
        return address + "/" + normal(from.drop(address.length).segments().dropLast(1) + href.segments()).dropWhile { it == ".." }.joinToString("/")
    }

    private fun String.segments() = replace('\\', '/').split('/')

    private fun join(segments: List<String>): String {
        val path = normal(segments)
        val up = path.takeWhile { it == ".." }.size
        if (up == 0 || up > base.size) return path.joinToString("/")
        val place = base.dropLast(up) + path.drop(up)
        val shared = place.zip(base).takeWhile { (a, b) -> a == b }.size
        return (List(base.size - shared) { ".." } + place.drop(shared)).joinToString("/")
    }

    private fun normal(segments: List<String>): List<String> {
        val result = mutableListOf<String>()
        for (segment in segments) when {
            segment.isEmpty() || segment == "." -> {}
            segment == ".." && result.isNotEmpty() && result.last() != ".." -> result.removeAt(result.lastIndex)
            else -> result += segment
        }
        return result
    }

    /** Every `%XX` as UTF-8; what is not a character stays as written. */
    private fun decoded(text: String): String = ENCODED.replace(text) { match ->
        val bytes = match.value.split('%').drop(1).map { it.toInt(16).toByte() }.toByteArray()
        buildString {
            var i = 0
            while (i < bytes.size) {
                val character = (1..minOf(4, bytes.size - i)).firstNotNullOfOrNull { size ->
                    try { bytes.decodeToString(i, i + size, throwOnInvalidSequence = true).let { it to size } } catch (_: CharacterCodingException) { null }
                }
                append(character?.first ?: match.value.substring(i * 3, i * 3 + 3))
                i += character?.second ?: 1
            }
        }
    }

    private companion object {
        val ADDRESS = Regex("^[A-Za-z][A-Za-z0-9+.-]*://[^/]*")
        val ENCODED = Regex("(?:%[0-9A-Fa-f]{2})+")
    }
}
