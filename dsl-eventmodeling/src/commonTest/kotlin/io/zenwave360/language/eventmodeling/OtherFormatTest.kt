package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.emlang.EmlangReader
import io.zenwave360.language.eventmodeling.model.EventModel
import io.zenwave360.language.eventmodeling.model.EventModelElement
import io.zenwave360.language.eventmodeling.model.EventModelPlace
import io.zenwave360.language.eventmodeling.model.EventModelReader
import io.zenwave360.language.eventmodeling.model.EventModelReading
import io.zenwave360.language.eventmodeling.model.EventModelSlice
import io.zenwave360.language.source.SourceRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** spec:flows/event-modeling#em-r2: another format is another reader, and no check changes. */
class OtherFormatTest {

    /** `! Module Service command` and `* Module Event`, one per line, in one slice. */
    private class LinesReader : EventModelReader {
        override val format = "lines"
        override fun acceptsName(fileName: String) = fileName.endsWith(".lines")
        override fun recognises(text: String) = text.startsWith("!") || text.startsWith("*")
        override fun read(fileName: String, text: String): EventModelReading {
            val elements = text.lines().mapIndexed { index, line ->
                val place = EventModelPlace(SourceRef(fileName, index + 1, 3), line.length + 1)
                val words = line.split(" ")
                if (words[0] == "!") EventModelElement.Command(words[1], words[2], words[3], null, place) else EventModelElement.Event(words[1], words[2], place)
            }
            return EventModelReading(EventModel(format, fileName, listOf(EventModelSlice("all", elements, elements.first().place)), emptyList()), emptyList())
        }
    }

    private val modeling = EventModeling(listOf(EmlangReader(), LinesReader()))

    @Test
    fun theChecksGiveTheirFindingsWithTheFormatAndThePlaceOfTheOther() {
        assertTrue(modeling.isEventModel("a.lines") && modeling.isEventModel("a.em.yaml"))
        val findings = modeling.check("a.lines", "! Shop OrderService cancelOrder\n* Shop OrderPlaced\n* Shop Nothing", Fixture.zdls).findings
        assertEquals(
            listOf("WARNING em.input-not-shown lines a.lines:1:3-32", "ERROR em.event-not-emitted lines a.lines:2:3-19", "ERROR em.event-missing lines a.lines:3:3-15"),
            findings.map { it.at },
        )
    }

    @Test
    fun theFormatsKnownAreInTheError() {
        assertTrue(modeling.read("a.lines", "?").findings.single().message.endsWith("The formats known are: emlang, lines."))
    }
}
