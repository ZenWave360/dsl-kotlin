package io.zenwave360.language.docs.internal

/**
 * The heading anchors of one page, the way GitHub and VS Code compute them: lowercase, spaces become
 * `-`, punctuation other than `-` and `_` is dropped, and a repeated anchor gets `-1`, `-2`, ... in
 * heading order.
 *
 * A page is rendered twice. The first pass uses an empty registry: [heading] records each heading
 * and [link] returns only the label. [resolve] then gives the registry the second pass links with,
 * so a link can point to a heading that comes later on the page, and a name that appears as two
 * headings still gets the right anchor.
 *
 * A [folded] block is not a heading, so a viewer does not number it: it carries its anchor as its own id, one that no heading
 * of the page has. In a [section] there are only headings.
 */
internal class Anchors private constructor(
    private val resolved: Map<String, String>?,
    private val entries: List<TocEntry> = emptyList(),
    private val scopes: List<String> = listOf(""),
    private val levels: Int = 0,
) {

    constructor() : this(null)

    private class TocEntry(val level: Int, val key: String?, val text: String, val anchor: String, val folded: Boolean)

    /** The anchors of the folded blocks, in page order. */
    private val foldedAnchors: List<String> = entries.filter { it.folded }.map { it.anchor }

    private class Registered(val level: Int, val key: String?, val text: String, val folded: Boolean = false)

    private val headings = mutableListOf<Registered>()

    /**
     * A heading line of the given [level]. [key] is what [link] looks it up by (for example
     * `type:Order`); headings that nobody links to need none.
     */
    fun heading(level: Int, text: String, key: String? = null): String {
        val shown = level + levels
        headings += Registered(shown, key?.let { scopes.first() + it }, text)
        return "#".repeat(shown) + " " + text + "\n\n"
    }

    /**
     * A closed `<details>` with [name] as its summary, [title] (the name as Markdown) as its text in the contents, and [body] inside. It counts as a heading of [level]: [link] and [toc] lead to
     * it. The summary is plain text on one line, and the lines are the only HTML the preview takes (MP-R21).
     */
    fun folded(level: Int, name: String, title: String, key: String? = null, body: () -> String): String {
        val anchor = foldedAnchors.getOrNull(headings.count { it.folded })?.ifEmpty { null }
        headings += Registered(level + levels, key?.let { scopes.first() + it }, title, folded = true)
        val summary = Markdown.inline(name).replace(Regex("[<>&]"), "").ifBlank { "-" }
        return "<details${anchor?.let { " id=\"$it\"" }.orEmpty()}>\n<summary>$summary</summary>\n\n${body().trimEnd()}\n\n</details>\n\n"
    }

    /** True when a heading was registered under [key] (only known in the second pass). */
    fun has(key: String): Boolean = anchorOf(key) != null

    /** `[label](#anchor)` when [key] has a heading, else [label]. A heading without letters of the anchor rule cannot be linked. */
    fun link(key: String, label: String): String {
        val anchor = anchorOf(key)?.ifEmpty { null } ?: return label
        return "[$label](#$anchor)"
    }

    private fun anchorOf(key: String): String? = scopes.firstNotNullOfOrNull { resolved?.get(it + key) }

    /**
     * A part of a page made of several documents. [render] gets a registry whose headings are [levels] deeper and whose keys belong
     * to the first of [scopes], so two documents can both have a `type:Order`; links look in every one of [scopes], in order.
     * When [render] throws, none of its headings count.
     */
    fun section(scopes: List<String>, levels: Int, render: (Anchors) -> String): String {
        val section = Anchors(resolved, entries, scopes, levels)
        val text = render(section)
        headings += section.headings
        return text
    }

    /** The registry for the second pass. A key registered twice points to the first heading. */
    fun resolve(): Anchors {
        val numbered = slugs(headings.filter { !it.folded }.map { it.text })
        val free = slugs(headings.filter { it.folded }.map { it.text }, numbered)
        var heading = 0
        var block = 0
        val anchors = headings.map { if (it.folded) free[block++] else numbered[heading++] }
        val map = linkedMapOf<String, String>()
        headings.forEachIndexed { i, h -> if (h.key != null && h.key !in map) map[h.key] = anchors[i] }
        val entries = headings.mapIndexed { i, h -> TocEntry(h.level, h.key, h.text, anchors[i], h.folded) }
        return Anchors(map, entries)
    }

    /**
     * `## Contents` and, from the second pass on, a nested bullet list of the `##` and `###` headings of the
     * page (the Contents heading itself left out). Nothing in the second pass when the page has no such heading.
     * [include] can leave out headings by their key.
     */
    fun toc(include: (level: Int, key: String?) -> Boolean = { _, _ -> true }): String {
        if (resolved == null) return heading(2, "Contents", CONTENTS_KEY)
        val items = entries.filter { it.level in 2..3 && it.key != CONTENTS_KEY && include(it.level, it.key) }
        if (items.isEmpty()) return ""
        val list = items.joinToString("") { "${"  ".repeat(it.level - 2)}- ${if (it.anchor.isEmpty()) it.text else "[${it.text}](#${it.anchor})"}\n" }
        return heading(2, "Contents", CONTENTS_KEY) + list + "\n"
    }

    companion object {
        private const val CONTENTS_KEY = "toc:contents"

        /** The anchor of each heading, in order, none of them in [taken]. */
        fun slugs(headings: List<String>, taken: Collection<String> = emptyList()): List<String> {
            val used = taken.toMutableSet()
            val counts = mutableMapOf<String, Int>()
            return headings.map { text ->
                val base = Markdown.anchor(text)
                var candidate = base
                while (!used.add(candidate)) {
                    val n = (counts[base] ?: 0) + 1
                    counts[base] = n
                    candidate = "$base-$n"
                }
                candidate
            }
        }
    }
}
