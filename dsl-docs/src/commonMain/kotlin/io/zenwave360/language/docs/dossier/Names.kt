package io.zenwave360.language.docs.dossier

/**
 * How a dossier writes the names of the models (spec:flows/dossier#dos-r11): exact, except in the places listed here. This is the only
 * place to change one.
 */
internal object Names {

    /** The heading of a flow: `PlaceOrderFlow` is "Place order flow". */
    fun flowTitle(name: String): String = humanize(name)

    /** `PlaceOrderFlow` and `place-order_flow` are "Place order flow"; an acronym stays: `SendSMSNow` is "Send SMS now". */
    fun humanize(name: String): String {
        val words = name.replace(Regex("([a-z0-9])([A-Z])"), "$1 $2").replace(Regex("([A-Z]+)([A-Z][a-z])"), "$1 $2")
            .split(Regex("[\\s_-]+")).filter { it.isNotEmpty() }
        return words.mapIndexed { i, word ->
            if (word.length > 1 && word.all { it.isUpperCase() || it.isDigit() }) word
            else word.lowercase().let { if (i == 0) it.replaceFirstChar { c -> c.uppercase() } else it }
        }.joinToString(" ")
    }
}
