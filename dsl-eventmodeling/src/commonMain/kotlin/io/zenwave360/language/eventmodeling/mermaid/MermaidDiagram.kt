package io.zenwave360.language.eventmodeling.mermaid

import io.zenwave360.language.eventmodeling.mermaid.TokenKind.ARROW
import io.zenwave360.language.eventmodeling.mermaid.TokenKind.CLOSE
import io.zenwave360.language.eventmodeling.mermaid.TokenKind.DATA_BLOCK
import io.zenwave360.language.eventmodeling.mermaid.TokenKind.DOT
import io.zenwave360.language.eventmodeling.mermaid.TokenKind.INLINE_DATA
import io.zenwave360.language.eventmodeling.mermaid.TokenKind.NUMBER
import io.zenwave360.language.eventmodeling.mermaid.TokenKind.OPEN
import io.zenwave360.language.eventmodeling.mermaid.TokenKind.TICK
import io.zenwave360.language.eventmodeling.mermaid.TokenKind.TITLE
import io.zenwave360.language.eventmodeling.mermaid.TokenKind.UNKNOWN
import io.zenwave360.language.eventmodeling.mermaid.TokenKind.WORD

/** [band] is the row of lanes where Mermaid draws it. */
internal enum class FrameKind(val band: Int, vararg val words: String) {
    UI(0, "ui"), PROCESSOR(0, "pcr", "processor"), COMMAND(1, "cmd", "command"), VIEW(1, "rmo", "readmodel"), EVENT(2, "evt", "event");

    companion object {
        val byWord: Map<String, FrameKind> = entries.flatMap { kind -> kind.words.map { it to kind } }.toMap()
    }
}

/** A piece of the text of a diagram. */
internal class Piece(val text: String, val start: Int, val end: Int)

internal class Frame(
    val number: String, val isReset: Boolean, val kind: FrameKind, val name: Piece,
    /** What `->>` names, each with its arrow. */
    val sources: List<Piece>,
    val dataName: Piece?, val inlineData: Piece?,
) {
    /** Mermaid draws a lane for each module, and sees one only in a name of two parts. */
    val lane: Pair<Int, String?> = kind.band to name.text.split('.').let { if (it.size == 2) it[0] else null }

    /** An event from outside, which is in no module. */
    val isExternal: Boolean get() = kind == FrameKind.EVENT && name.text.startsWith("External.")

    /** Whether it says what module it is in: a screen or an automation is in none. */
    val hasModule: Boolean get() = kind.band > 0 && '.' in name.text && !isExternal
}

/** An arrow that Mermaid draws, between two frames by their order; [stated] is null when no `->>` says it. */
internal class Arrow(val from: Int, val to: Int, val stated: Piece?)

/** Reads an `eventmodeling` diagram as Mermaid 13 does. What is wrong is an error, and the rest is read. */
internal class MermaidDiagram(val source: MermaidText) {
    private val text = source.text
    private val tokens = MermaidLexer(text, source.start).tokens()
    private var next = 0

    private val found = mutableListOf<Frame>()
    private val numbers = mutableMapOf<String, Int>()
    private val failed = mutableSetOf<String>()

    /** The order that each frame that is wrong would have. */
    private val failedAt = mutableSetOf<Int>()
    private val data = mutableMapOf<String, Piece>()
    private val problems = mutableListOf<Pair<String, Piece>>()

    val frames: List<Frame> get() = found
    val errors: List<Pair<String, Piece>> get() = problems

    /** Only one, as the stack of each costs more than reading the statement. */
    private object Unexpected : Exception() {
        private fun readResolve(): Any = Unexpected
    }

    init {
        val header = tokens.firstOrNull()
        when {
            header == null -> Unit
            header.text == "eventmodeling" && (header.end == text.length || isSpace(text[header.end]) || text.startsWith("%%", header.end)) -> next = 1
            else -> {
                problem("The diagram starts with 'eventmodeling', and a blank after it.", header.piece())
                skip(0)
            }
        }
        while (next < tokens.size) {
            val first = next
            try {
                statement(tokens[next++])
            } catch (e: Unexpected) {
                skip(first)
            }
        }
        found.forEachIndexed(::checkSources)
        found.mapNotNull { it.dataName }.filter { it.text !in data }.forEach { problem("There is no data '${it.text}'.", it) }
    }

    /** The data of a frame: those of the block it names or, without it, its own. */
    fun dataOf(frame: Frame): Piece? = frame.dataName?.let { data[it.text] } ?: frame.inlineData

    /**
     * A frame without `->>` comes from the nearest one before it in another lane, but the first and the reset ones. One that is
     * not there or comes later draws nothing.
     */
    fun arrows(): List<Arrow> {
        // the frame before those in a row in one lane
        val other = IntArray(found.size) { -1 }
        return found.flatMapIndexed { to, frame ->
            if (to > 0) other[to] = if (found[to - 1].lane == frame.lane) other[to - 1] else to - 1
            when {
                frame.sources.isNotEmpty() -> frame.sources.distinctBy { it.text }.mapNotNull { source -> numbers[source.text]?.takeIf { it <= to }?.let { Arrow(it, to, source) } }.sortedBy { it.from }
                frame.isReset || other[to] < 0 -> emptyList()
                else -> listOf(Arrow(other[to], to, null))
            }
        }
    }

    /** The frames whose inferred arrow may not be the one meant: one that is wrong is nearer than where it comes from. */
    private val afterFailed: BooleanArray by lazy {
        val after = BooleanArray(found.size)
        found.indices.forEach { at -> after[at] = at in failedAt || (at > 0 && after[at - 1] && found[at - 1].lane == found[at].lane) }
        after
    }

    /** Whether an arrow of a frame is not drawn, or may be another, because of something that is an error already. */
    fun isMissingArrows(at: Int): Boolean = found[at].sources.let { sources ->
        if (sources.isEmpty()) afterFailed[at] else sources.any { source -> numbers[source.text].let { it == null || it > at } }
    }

    /** Whether a frame that is wrong was right before this one. */
    fun followsFailed(at: Int): Boolean = at in failedAt

    private fun checkSources(index: Int, frame: Frame) = frame.sources.forEach { source ->
        val at = numbers[source.text]
        when {
            at == null && source.text !in failed -> problem("Frame ${frame.number} comes from frame ${source.text}, which does not exist.", source)
            at != null && at > index -> problem("Frame ${frame.number} comes from frame ${source.text}, which is after it.", source)
        }
    }

    private fun statement(first: Token) {
        when (first.takeIf { it.kind == WORD }?.text) {
            "tf", "timeframe" -> frame(isReset = false)
            "rf", "resetframe" -> frame(isReset = true)
            "data" -> {
                val name = name("the name of the data")
                data(DATA_BLOCK)?.let { if (name.text !in data) data[name.text] = it }
            }
            "note" -> {
                take(NUMBER, "the number of a frame")
                data(DATA_BLOCK)
            }
            "entity" -> qualifiedName()
            "gwt" -> {
                take(NUMBER, "the number of a frame")
                steps("given")
                if (peek()?.text == "when") steps("when")
                steps("then")
            }
            else -> if (first.kind != TITLE) {
                problem("There has to be tf, rf, data, note, entity or gwt, not '${shown(first)}'.", first.piece())
                throw Unexpected
            }
        }
    }

    private fun frame(isReset: Boolean) {
        val number = take(NUMBER, "the number of the frame, of one to three digits")
        if (number.text in numbers) problem("There is another frame ${number.text}.", number.piece())
        try {
            val kind = kind()
            val name = qualifiedName()
            val sources = mutableListOf<Piece>()
            while (peek()?.kind == ARROW) {
                val arrow = tokens[next++]
                val source = take(NUMBER, "the number of a frame")
                sources += Piece(source.text, arrow.start, source.end)
            }
            val dataName = if (peek()?.kind == OPEN) {
                next++
                name("the name of the data").also { take(CLOSE, "']]'") }
            } else null
            val inline = if (peek()?.kind == TICK || peek()?.kind == INLINE_DATA || isBrace(peek())) data(INLINE_DATA, name) else null
            if (number.text !in numbers) numbers[number.text] = found.size
            found += Frame(number.text, isReset, kind, name, sources, dataName, inline)
        } catch (e: Unexpected) {
            failed += number.text
            failedAt += found.size
            throw e
        }
    }

    private fun kind(): FrameKind = FrameKind.byWord[peek()?.text]?.also { next++ } ?: unexpected("ui, pcr, cmd, rmo or evt")

    private fun qualifiedName(): Piece {
        val first = name("a name")
        val text = StringBuilder(first.text)
        var end = first.end
        while (peek()?.kind == DOT) {
            next++
            val part = name("a name after the '.'")
            text.append('.').append(part.text)
            end = part.end
        }
        return Piece(text.toString(), first.start, end)
    }

    private fun steps(word: String) {
        if (peek()?.text != word) unexpected("'$word'")
        next++
        do {
            kind()
            name("a name")
        } while (peek()?.text in FrameKind.byWord)
    }

    /** The data that go here, of the frame called [of] when they are not of a block. */
    private fun data(kind: TokenKind, of: Piece? = null): Piece? {
        if (peek()?.kind == TICK) {
            next++
            if (peek()?.text !in DATA_TYPES) unexpected("one of ${DATA_TYPES.joinToString(", ")}")
            next++
            take(TICK, "'`'")
        }
        if (of != null && peek()?.kind != kind && isBrace(peek())) {
            skipBraces(of)
            return null
        }
        return take(kind, if (kind == INLINE_DATA) "'{ … }' in one line" else "'{', and '}' in a line of its own").piece()
    }

    private fun isBrace(token: Token?): Boolean = token?.text?.startsWith("{") == true

    /** The data of a frame in several lines, which Mermaid does not draw: they are one error, and the frame is read without them. */
    private fun skipBraces(frame: Piece) {
        val name = frame.text.substringAfterLast('.').replaceFirstChar { it.uppercase() }
        val brace = tokens[next].start
        problem("The data of a frame go in one line, or in a block apart: [[$name]] here and data $name { … } below.", Piece("{", brace, brace + 1))
        var depth = 0
        do {
            depth += tokens[next].text.let { text -> text.count { it == '{' } - text.count { it == '}' } }
            next++
            // a field may have the name of a title, and no other statement starts among them
        } while (next < tokens.size && depth > 0 && (tokens[next].kind == TITLE || !isStatement(next)))
    }

    private fun name(what: String): Piece {
        if (peek()?.text in KEYWORDS) unexpected(what)
        return take(WORD, what).piece()
    }

    private fun peek(): Token? = tokens.getOrNull(next)

    private fun take(kind: TokenKind, what: String): Token = peek()?.takeIf { it.kind == kind }?.also { next++ } ?: unexpected(what)

    private fun unexpected(what: String): Nothing {
        val before = tokens[next - 1]
        val token = peek()?.takeIf { text.substring(before.end, it.start).none(::isBreak) }
        // what is half written is wrong where it ends, not at the next line
        if (token == null) problem("There has to be $what after '${shown(before)}'.", before.piece())
        else problem("There has to be $what, not '${shown(token)}'${if (token.text in KEYWORDS) ", a word of the diagram" else ""}.", token.piece())
        throw Unexpected
    }

    private fun shown(token: Token): String = token.text.trim().let { text ->
        val start = text.take(24).lineSequence().first()
        if (start == text) text else "$start…"
    }

    private fun problem(message: String, place: Piece) {
        problems += message to place
    }

    private fun Token.piece() = Piece(text, start, end)

    /** Goes on at the next statement after the one that starts at [first] and is wrong at [next]. */
    private fun skip(first: Int) {
        if (next <= first || !isStatement(next)) {
            next = maxOf(next, first) + 1
            while (next < tokens.size && !(tokens[next].kind == TITLE || (tokens[next].kind == WORD && tokens[next].text in STATEMENTS))) next++
        }
    }

    /** A word that starts a statement and is followed by what it takes, so it is not meant as a name. */
    private fun isStatement(at: Int): Boolean {
        val token = tokens.getOrNull(at) ?: return false
        if (token.kind == TITLE) return true
        if (token.kind != WORD || token.text !in STATEMENTS) return false
        val after = tokens.getOrNull(at + 1) ?: return false
        return if (token.text == "data" || token.text == "entity") after.kind == WORD && after.text !in KEYWORDS else after.kind == NUMBER
    }

    private companion object {
        val STATEMENTS = setOf("tf", "timeframe", "rf", "resetframe", "data", "note", "entity", "gwt")
        val DATA_TYPES = setOf("json", "jsobj", "figma", "salt", "uri", "md", "html", "text")
        val KEYWORDS = STATEMENTS + DATA_TYPES + FrameKind.byWord.keys + setOf("eventmodeling", "given", "when", "then")
    }
}
