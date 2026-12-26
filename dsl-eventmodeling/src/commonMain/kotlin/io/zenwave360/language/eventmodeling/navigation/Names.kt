package io.zenwave360.language.eventmodeling.navigation

/** `Bookings of the day` and `BookingsOfTheDay` are the same name: each format writes its own. */
internal object Names {
    private val QUERY_VERBS = setOf("get", "list", "find", "search", "fetch", "read", "show", "view", "load")

    private fun words(name: String): List<String> {
        val words = mutableListOf(StringBuilder())
        name.forEachIndexed { at, char ->
            val before = name.getOrNull(at - 1)
            val isSeparator = char.isWhitespace() || char == '-' || char == '_'
            val startsWord = char.isUpperCase() && before != null &&
                (before.isLowerCase() || before.isDigit() || (before.isUpperCase() && name.getOrNull(at + 1)?.isLowerCase() == true))
            if (isSeparator || startsWord) words += StringBuilder()
            if (!isSeparator) words.last().append(char)
        }
        return words.map { it.toString() }.filter { it.isNotEmpty() }
    }

    /** `BookingsOfTheDay`, for an id. */
    fun id(name: String): String = words(name).joinToString("") { word -> word.replaceFirstChar { it.uppercase() } }

    /** `Bookings of the day`, for a person. */
    fun title(name: String): String = words(name).joinToString(" ") { if (it.length > 1 && it == it.uppercase()) it else it.lowercase() }.replaceFirstChar { it.uppercase() }

    fun isQuery(name: String): Boolean = words(name).let { it.size > 1 && it.first().lowercase() in QUERY_VERBS }

    fun isList(name: String): Boolean = words(name).firstOrNull()?.lowercase() == "list"

    /** `My bookings`, of `listMyBookings`. */
    fun titleOfQuery(name: String): String = words(name).let { words -> title(if (isQuery(name)) words.drop(1).joinToString(" ") else name) }
}
