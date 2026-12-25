package io.zenwave360.language.eventmodeling

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** spec:flows/event-modeling#em-r2: the model and the checks know no format. */
class FormatBoundaryTest {

    @Test
    fun theModelAndTheChecksUseNoReaderAndNoYaml() {
        val files = listOf("model", "lint").flatMap { File("src/commonMain/kotlin/io/zenwave360/language/eventmodeling", it).walk().filter { file -> file.extension == "kt" } }
        assertTrue(files.size > 3)
        val forbidden = Regex("emlang|snakeyaml", RegexOption.IGNORE_CASE)
        assertEquals(emptyList(), files.filter { forbidden.containsMatchIn(it.readText()) }.map { it.path })
    }
}
