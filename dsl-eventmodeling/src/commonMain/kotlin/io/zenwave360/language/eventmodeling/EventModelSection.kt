package io.zenwave360.language.eventmodeling

/**
 * One diagram of a Markdown event model, as a document that shows it apart needs it (spec:flows/dossier#dos-r26): the [heading] it is
 * under, its [language] and [text], and what it names in the ZDLs, in its order. [problems] say what of it is in none, or that the
 * diagram cannot be read.
 */
class EventModelSection(val heading: String?, val language: String, val text: String, val elements: List<EventModelElement>, val problems: List<String>)

/** A method of a [service], or an event when it has none, of the ZDL at [zdl]. */
data class EventModelElement(val zdl: String, val service: String?, val name: String)
