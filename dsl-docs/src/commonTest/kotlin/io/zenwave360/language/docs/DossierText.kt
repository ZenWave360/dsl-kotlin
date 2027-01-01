package io.zenwave360.language.docs

import kotlin.test.assertContains
import kotlin.test.assertTrue

/** What the tests of the dossier read in its document. */

internal fun prose(page: String): List<String> {
    var fenced = false
    return page.lines().filter { line -> if (line.startsWith("```")) { fenced = !fenced; false } else !fenced }
}

/** Every link to a heading lands on one, by the rule of `anchorSlugs` in the VS Code client; written again here on purpose. */
internal fun assertLinks(page: String) {
    val used = mutableSetOf<String>()
    val counts = mutableMapOf<String, Int>()
    for (line in prose(page)) {
        val text = Regex("^#{1,6} (.+)$").find(line)?.groupValues?.get(1) ?: continue
        val base = text.lowercase().replace(Regex("[^a-z0-9 _-]"), "").replace(" ", "-")
        var slug = base
        while (slug in used) { counts[base] = (counts[base] ?: 0) + 1; slug = "$base-${counts[base]}" }
        used += slug
    }
    for (link in Regex("\\]\\(#([^)]*)\\)").findAll(prose(page).joinToString("\n"))) assertContains(used, link.groupValues[1], "no heading for the link")
}

/** The part of [page] under the heading [title], up to the next heading of its level or above. */
internal fun section(page: String, title: String): String {
    val lines = page.lines()
    val start = lines.indexOf(title)
    assertTrue(start >= 0, "no heading $title in:\n$page")
    val level = title.takeWhile { it == '#' }.length
    val rest = lines.drop(start + 1)
    val end = rest.indexOfFirst { l -> l.startsWith("#") && l.takeWhile { it == '#' }.length <= level }
    return (if (end < 0) rest else rest.take(end)).joinToString("\n")
}

/** What the *Design* line of the use case [title] links to: `Command S.run`, `Aggregate Order`. */
internal fun design(page: String, title: String): List<String> =
    section(page, "### $title").lines().firstOrNull { it.startsWith("- **Design:** ") }?.let { line -> Regex("\\([^)]* \"([^\"]*)\"\\)").findAll(line).map { it.groupValues[1] }.toList() }.orEmpty()
