package io.zenwave360.language.docs.tour

import io.zenwave360.language.docs.SpecTour
import io.zenwave360.language.docs.SpecTourDoubt
import io.zenwave360.language.docs.SpecTourDoubtKind
import io.zenwave360.language.docs.SpecTourMode
import io.zenwave360.language.docs.SpecTourProblem
import io.zenwave360.language.docs.SpecTourSlide
import io.zenwave360.language.docs.SpecTourSource
import io.zenwave360.language.docs.SpecTourStory
import io.zenwave360.language.docs.SpecTourView

/** A heading `##` of a file of a tour: its keys, each with its line, and what comes after. */
private class TourSection(val title: String, val line: Int, val keys: Map<String, Pair<String, Int>>, val text: String, val note: String, val signals: List<String>)

private class TourFile(val path: String, val title: String?, val front: Map<String, Pair<String, Int>>, val sections: List<TourSection>)

/** Reads the files of a tour, checks them against [spec] and puts each doubt on its slide (spec:flows/spec-walkthrough#walk-r14, #walk-r15). */
internal class TourReader(private val spec: TourSpec, private val version: String) {
    private val problems = mutableListOf<SpecTourProblem>()
    val tour: SpecTour

    init {
        val stem = spec.useCaseSource.path.substringAfterLast('/').removeSuffix(".md")
        fun files(suffix: String) = spec.files.filter { it.path.substringAfterLast('/') == "$stem.$suffix.md" }.map { file(it.path, it.text) }
        val written = SpecTourMode.entries.mapNotNull { mode -> files(mode.name.lowercase()).firstOrNull()?.let { mode to it } }
        val about = files("doubts")
        for (file in written.map { it.second } + about) for ((key, value) in file.front) if (key !in FRONT) problem(file, value.second, "Unknown key $key: ${FRONT.joinToString(", ")}")
        val doubts = about.flatMap { file -> file.sections.mapNotNull { doubt(file, it) } }
        val stories = written.map { (mode, file) ->
            val slides = file.sections.map { slide(file, it) }
            if (slides.isEmpty()) problem(file, 1, "It has no slides: each one is a ## heading")
            SpecTourStory(mode, file.path, file.title ?: spec.useCase.title, file.front["author"]?.first, file.front["context"]?.let { it.first != version }, joined(slides, doubts, mode))
        }
        tour = SpecTour(
            spec.useCaseSource.path, spec.useCase.title, spec.useCaseSource.content, (written.map { it.second } + about).firstNotNullOfOrNull { it.front["language"]?.first },
            stories, doubts, problems.sortedWith(compareBy({ it.path }, { it.line })),
        )
    }

    private fun problem(file: TourFile, line: Int, message: String) {
        problems += SpecTourProblem(file.path, line, message)
    }

    private fun file(path: String, text: String): TourFile {
        val lines = text.split('\n')
        val end = if (lines.first().trimEnd() == "---") lines.drop(1).indexOfFirst { it.trimEnd() == "---" } + 1 else 0
        val front = keys(lines.withIndex().toList().subList(minOf(1, end), end), FRONT_KEY)
        var title: String? = null
        val sections = mutableListOf<Pair<IndexedValue<String>, MutableList<IndexedValue<String>>>>()
        for (line in lines.withIndex().drop(if (end > 0) end + 1 else 0)) when {
            line.value.startsWith("## ") -> sections += line to mutableListOf()
            sections.isNotEmpty() -> sections.last().second += line
            title == null && line.value.startsWith("# ") -> title = line.value.drop(2).trim()
        }
        return TourFile(path, title, front, sections.map { (heading, body) -> section(heading, body) })
    }

    private fun keys(lines: List<IndexedValue<String>>, form: Regex) = lines.mapNotNull { (index, line) -> form.matchEntire(line.trimEnd())?.let { it.groupValues[1] to (it.groupValues[2].trim().removeSurrounding("\"") to index + 1) } }.toMap()

    private fun section(heading: IndexedValue<String>, body: List<IndexedValue<String>>): TourSection {
        // The keys are the list right below the heading: a list further down is of the text.
        val top = body.dropWhile { it.value.isBlank() }.takeWhile { KEY.matches(it.value.trimEnd()) }
        val rest = body.dropWhile { it.value.isBlank() }.drop(top.size).map { it.value.trimEnd() }
        fun marked(mark: Char) = rest.filter { it.startsWith("$mark ") }.map { it.drop(2).trim() }
        return TourSection(
            heading.value.drop(3).trim().replace(NUMBER, ""), heading.index + 1, keys(top, KEY),
            rest.filterNot { it.startsWith("> ") || it.startsWith("! ") || it == ">" }.joinToString("\n").replace(BLANKS, "\n\n").trim(), marked('>').joinToString(" "), marked('!'),
        )
    }

    private fun known(file: TourFile, section: TourSection, keys: List<String>) {
        for ((key, value) in section.keys) if (key !in keys) problem(file, value.second, "Unknown key $key: ${keys.joinToString(", ")}")
    }

    private fun at(file: TourFile, section: TourSection): String? {
        val (id, line) = section.keys["at"] ?: return null
        if (id in spec.ids) return id
        problem(file, line, "$id is not on the navigation map")
        return null
    }

    private fun flag(file: TourFile, section: TourSection, key: String): Boolean {
        val (value, line) = section.keys[key] ?: return false
        if (value != "yes" && value != "no") problem(file, line, "$key is yes or no")
        return value == "yes"
    }

    private fun slide(file: TourFile, section: TourSection): SpecTourSlide {
        known(file, section, SLIDE)
        var view = when (val asked = section.keys["view"]?.first) {
            null, "map" -> SpecTourView.MAP
            "use-case" -> SpecTourView.USE_CASE
            "source" -> SpecTourView.SOURCE
            else -> SpecTourView.MAP.also { problem(file, section.keys.getValue("view").second, "Unknown view $asked: map, use-case, source") }
        }
        val at = at(file, section)
        val sources = sources(file, section, view == SpecTourView.SOURCE)
        if (sources.isEmpty() && "source" !in section.keys) problem(file, section.line, "The slide names no source")
        if (view == SpecTourView.SOURCE && sources.isEmpty()) view = SpecTourView.MAP
        val highlight = section.keys["highlight"]?.let { (range, line) -> source(file, "${spec.useCaseSource.path}#$range", line, null) }
        if (view == SpecTourView.USE_CASE && "highlight" !in section.keys) problem(file, section.line, "The slide shows the use case and highlights no line")
        var diagram = flag(file, section, "diagram")
        if (diagram && (at == null || !spec.hasDiagram(at))) {
            problem(file, section.keys.getValue("diagram").second, "There is no class diagram: at is not a command, a view or an event of a ZDL")
            diagram = false
        }
        return SpecTourSlide(section.title, view, at, flag(file, section, "open"), diagram, highlight, section.text, section.note, section.signals, sources)
    }

    private fun doubt(file: TourFile, section: TourSection): SpecTourDoubt? {
        known(file, section, DOUBT)
        fun <T> choice(key: String, choices: Map<String, T>): T? {
            val (value, line) = section.keys[key] ?: return null.also { problem(file, section.line, "The doubt has no $key: ${choices.keys.joinToString(", ")}") }
            return choices[value] ?: null.also { problem(file, line, "Unknown $key $value: ${choices.keys.joinToString(", ")}") }
        }
        val kind = choice("kind", KINDS)
        val modes = choice("for", MODES)
        val at = at(file, section)
        val sources = sources(file, section, false)
        if ("source" !in section.keys) problem(file, section.line, "The doubt names no source")
        return SpecTourDoubt(section.title, kind ?: SpecTourDoubtKind.UNSAID, modes ?: SpecTourMode.entries, at, section.text, section.keys["looked"]?.first, section.keys["foundBy"]?.first, sources)
    }

    private fun sources(file: TourFile, section: TourSection, isShown: Boolean): List<SpecTourSource> {
        val (written, line) = section.keys["source"] ?: return emptyList()
        var last: String? = null
        return written.split(SEPARATOR).filter { it.isNotBlank() }.mapNotNull { one ->
            // `models/a.zdl#1-3, #7-9` are two places of one file.
            source(file, if (one.startsWith("#")) last.orEmpty() + one else one, line, if (isShown) CONTEXT else null).also { last = one.substringBefore('#').ifEmpty { last } }
        }
    }

    /** What `file#from-to` names. With [around], its lines and that many before and after. */
    private fun source(file: TourFile, written: String, line: Int, around: Int?): SpecTourSource? {
        val path = written.substringBefore('#').let { asked -> if (spec.linesOf(asked) != null) asked else spec.paths.of(asked) }
        val lines = spec.linesOf(path) ?: return null.also { problem(file, line, "$path is not a file of the spec") }
        val range = written.substringAfter('#', "")
        val numbers = if (range.isEmpty()) null else RANGE.matchEntire(range)?.let { it.groupValues[1].toInt() to (it.groupValues[2].ifEmpty { it.groupValues[1] }).toInt() }
            ?: return null.also { problem(file, line, "$written: the lines are written as #12 or #12-15") }
        if (numbers != null && (numbers.first < 1 || numbers.second < numbers.first || numbers.second > lines.size)) {
            problem(file, line, "$written: $path has ${lines.size} lines")
            return null
        }
        if (around == null) return SpecTourSource(path, numbers?.first, numbers?.second)
        val from = maxOf(1, (numbers?.first ?: 1) - around)
        val to = minOf(lines.size, (numbers?.second ?: lines.size) + around)
        return SpecTourSource(path, numbers?.first, numbers?.second, from, lines.subList(from - 1, to))
    }

    /** The slides with the doubts of [mode], and one more with all of them. */
    private fun joined(slides: List<SpecTourSlide>, doubts: List<SpecTourDoubt>, mode: SpecTourMode): List<SpecTourSlide> {
        val mine = doubts.indices.filter { mode in doubts[it].modes }
        if (mine.isEmpty()) return slides
        val placed = List(slides.size) { mutableListOf<Int>() }
        // The opening says what will be told, with the lines of many slides: nothing is in doubt there yet (spec:flows/spec-walkthrough#walk-r17).
        val hasOpening = slides.firstOrNull()?.let { it.at == null && it.view == SpecTourView.MAP } == true
        for (index in mine) {
            val best = slides.indices.filter { !(hasOpening && it == 0) && placed[it].size < MAX_ON_SLIDE }.maxByOrNull { closeness(slides[it], doubts[index]) } ?: continue
            if (closeness(slides[best], doubts[index]) > 0) placed[best] += index
        }
        return slides.mapIndexed { i, slide -> slide.copy(doubts = placed[i]) } + SpecTourSlide("", SpecTourView.DOUBTS, doubts = mine)
    }

    /** How much a slide and a doubt are about the same: the element or the screen, and the lines they cite. */
    private fun closeness(slide: SpecTourSlide, doubt: SpecTourDoubt): Double {
        val at = slide.at
        val other = doubt.at
        var result = when {
            at == null || other == null -> 0.0
            bare(at) == bare(other) -> 3.0
            at.substringBefore('/') == other.substringBefore('/') -> 2.0
            else -> 0.0
        }
        for (a in slide.sources) for (b in doubt.sources) {
            if (a.path != b.path || a.from == null || b.from == null) continue
            val shared = minOf(a.to!!, b.to!!) - maxOf(a.from, b.from) + 1
            if (shared > 0) result += 1 + 4.0 * shared / (maxOf(a.to, b.to) - minOf(a.from, b.from) + 1)
        }
        return result
    }

    /** The command of an action and of `command:` are the same. */
    private fun bare(id: String) = id.substringAfter(':').substringAfter('/')

    private companion object {
        const val MAX_ON_SLIDE = 2
        const val CONTEXT = 3
        val FRONT = listOf("language", "author", "context")
        val SLIDE = listOf("at", "open", "view", "highlight", "diagram", "source")
        val DOUBT = listOf("kind", "for", "at", "source", "looked", "foundBy")
        val KINDS = mapOf("no-origin" to SpecTourDoubtKind.NO_ORIGIN, "contradiction" to SpecTourDoubtKind.CONTRADICTION, "unsaid" to SpecTourDoubtKind.UNSAID)
        val MODES = mapOf("stakeholder" to listOf(SpecTourMode.STAKEHOLDER), "architect" to listOf(SpecTourMode.ARCHITECT), "both" to SpecTourMode.entries.toList())
        val KEY = Regex("^- ([A-Za-z]+): *(.*)$")
        val FRONT_KEY = Regex("^([A-Za-z]+): *(.*)$")
        val NUMBER = Regex("^\\d+\\. +")
        val RANGE = Regex("^L?(\\d{1,6})(?:-L?(\\d{1,6}))?$")
        val SEPARATOR = Regex("\\s*[,;]\\s*")
        val BLANKS = Regex("\\n{3,}")
    }
}
