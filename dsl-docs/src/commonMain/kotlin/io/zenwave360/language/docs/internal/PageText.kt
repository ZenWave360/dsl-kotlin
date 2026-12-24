package io.zenwave360.language.docs.internal

/** How a page writes the text and names that the user wrote in the model. */
internal enum class PageText {
    /** The generated folder: as written, on one line. */
    GENERATED,

    /** A preview: markup is escaped, and Javadoc links are left for the preview host (see [Markdown.safeInline]). */
    PREVIEW,

    /**
     * One document made of several sources. As [PREVIEW], and only absolute links stay: a relative link or `#anchor` was written
     * for the place of its own source, so its label is shown without the link.
     */
    DOSSIER,
    ;

    val safe: Boolean get() = this != GENERATED

    /** The text of a heading. */
    fun heading(text: String?): String = if (safe) Markdown.safeHeading(text) else Markdown.inline(text)

    /** Text the model gave (a name, a type, an annotation value) written in a cell, a link label or a line. */
    fun text(text: String): String = if (safe) Markdown.safeInline(text) else text

    /** A code span; in a safe page one whose text has markup or a URL is written escaped instead, so the page carries neither. */
    fun code(text: String): String {
        if (safe && (text.contains('<') || text.contains('>') || text.contains("://") || text.contains('['))) return Markdown.safeLiteral(text)
        return Markdown.code(if (this == DOSSIER) Markdown.inline(text) else text)
    }

    fun javadoc(text: String?): String = when (this) {
        GENERATED -> Markdown.javadoc(text)
        PREVIEW -> Markdown.safeJavadoc(text)
        DOSSIER -> Markdown.safeJavadoc(text, hardBreaks = false, keepLink = Markdown::absoluteLink)
    }

    /** Text that is a paragraph of its own, on one line. In a dossier it cannot start a heading, a quote or a fence. */
    fun paragraph(text: String): String =
        if (this == DOSSIER) Markdown.safeParagraph(text, Markdown::absoluteLink) else text(text.replace(Regex("\\s*[\\r\\n]+\\s*"), " ").trim())

    /** The annotations of a rule, see [ruleTags]. */
    fun tags(options: Map<String, String?>): String = if (this == DOSSIER) ruleTags(options, ::code) else ruleTags(options)
}
