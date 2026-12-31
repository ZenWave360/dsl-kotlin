package io.zenwave360.language.eventmodeling

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** spec:flows/event-modeling#em-r2: the model and the checks know no format. */
class FormatBoundaryTest {

    private fun assertNothingOf(words: String, vararg packages: String) = packages.forEach { name ->
        val files = File("src/commonMain/kotlin/io/zenwave360/language/eventmodeling", name).walk().filter { it.extension == "kt" }.toList()
        assertTrue(files.isNotEmpty(), name)
        assertEquals(emptyList(), files.filter { Regex(words, RegexOption.IGNORE_CASE).containsMatchIn(it.readText()) }.map { it.path })
    }

    @Test
    fun theModelAndTheChecksKnowNoFormat() = assertNothingOf("emlang|snakeyaml|mermaid", "model", "lint")

    /** spec:flows/event-modeling#em-r18 */
    @Test
    fun markdownAndTheFormatsInItAreApart() {
        assertNothingOf("emlang|mermaid", "markdown")
        assertNothingOf("markdown|emlang", "mermaid")
    }
}
