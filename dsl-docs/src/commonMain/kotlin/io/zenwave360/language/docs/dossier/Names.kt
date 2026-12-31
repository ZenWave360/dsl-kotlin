package io.zenwave360.language.docs.dossier

/**
 * How a dossier writes the names of the models (spec:flows/dossier#dos-r11): exact, except in the places listed here. This is the only
 * place to change one.
 */
internal object Names {

    /** The heading of a flow: `PlaceOrderFlow` is "Place order flow". */
    fun flowTitle(name: String): String = humanize(name)

    /** The heading of a context: "Shop - Orders" is "Orders" when [system] is "Shop". */
    fun contextTitle(title: String, system: String?): String = if (system == null) title else title.removePrefix(system + SEPARATOR)

    /** The name before ` - ` that all [titles] start with, when there are several: "Shop" of "Shop - Orders" and "Shop - Payments". */
    fun system(titles: List<String>): String? {
        if (titles.size < 2) return null
        return titles.map { it.substringBefore(SEPARATOR, "") }.distinct().singleOrNull()?.ifBlank { null }
    }

    /** `PlaceOrderFlow` and `place-order_flow` are "Place order flow"; an acronym stays: `SendSMSNow` is "Send SMS now". */
    private fun humanize(name: String): String {
        val words = name.replace(Regex("([a-z0-9])([A-Z])"), "$1 $2").replace(Regex("([A-Z]+)([A-Z][a-z])"), "$1 $2")
            .split(Regex("[\\s_-]+")).filter { it.isNotEmpty() }
        return words.mapIndexed { i, word ->
            if (word.length > 1 && word.all { it.isUpperCase() || it.isDigit() }) word
            else word.lowercase().let { if (i == 0) it.replaceFirstChar { c -> c.uppercase() } else it }
        }.joinToString(" ")
    }

    private const val SEPARATOR = " - "
}
