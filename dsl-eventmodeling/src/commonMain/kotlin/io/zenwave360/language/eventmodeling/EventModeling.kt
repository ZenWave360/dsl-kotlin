package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.emlang.EmlangReader
import io.zenwave360.language.eventmodeling.lint.EventModelChecks
import io.zenwave360.language.eventmodeling.lint.Paths
import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.lint.ZflFile
import io.zenwave360.language.eventmodeling.model.EventModelFinding
import io.zenwave360.language.eventmodeling.model.EventModelReader
import io.zenwave360.language.eventmodeling.model.EventModelReading
import io.zenwave360.language.source.SourceRef
import io.zenwave360.language.zfl.semantic.Severity
import kotlin.jvm.JvmOverloads

/**
 * Reads event models and checks them against ZDLs and ZFLs: all that a host needs, which supplies the texts and shows the
 * findings (spec:flows/event-modeling). [readers] are the formats, asked in order.
 */
class EventModeling(private val readers: List<EventModelReader> = listOf(EmlangReader())) {

    /** Whether a file with this name is an event model (spec:flows/event-modeling#em-r4). */
    fun isEventModel(fileName: String): Boolean = readers.any { it.acceptsName(fileName) }

    /**
     * Whether to offer a ZDL or a ZFL found in a folder to the event model [eventModelFile] (spec:flows/event-modeling#em-r6): not
     * those in hidden or generated folders. [path] may be a folder too, to skip it whole. A file that the user names is always offered.
     */
    fun isOffered(path: String, eventModelFile: String): Boolean = Paths.isOffered(path, eventModelFile)

    /** The model of a text and the problems found reading it, without checking it against anything. */
    fun read(fileName: String, text: String): EventModelReading {
        val reader = readers.firstOrNull { it.acceptsName(fileName) && it.recognises(text) }
        if (reader != null) return reader.read(fileName, text)
        val message = "This is not an event model of a known format. The formats known are: ${readers.joinToString(", ") { it.format }}."
        return EventModelReading(null, emptyMap(), listOf(EventModelFinding("em.format-unknown", Severity.ERROR, message, UNKNOWN_FORMAT, SourceRef(fileName, 1, 1), 2)))
    }

    /**
     * The model of a text and everything wrong in it, by line. The paths of [zdls] and [zfls] are of the same kind as [fileName],
     * all absolute or all relative to one folder, as the closest of several copies of a ZDL is the one used.
     */
    @JvmOverloads
    fun check(fileName: String, text: String, zdls: List<ZdlFile>, zfls: List<ZflFile> = emptyList()): EventModelReading {
        val reading = read(fileName, text)
        val model = reading.model ?: return reading
        val findings = reading.findings + EventModelChecks(model, reading.references, zdls, zfls).findings()
        return reading.copy(findings = findings.sortedWith(compareBy({ it.sourceRef.line }, { it.sourceRef.column })))
    }

    companion object {
        /** The format of a finding about a file that no reader recognises. */
        const val UNKNOWN_FORMAT: String = "unknown"
    }
}
