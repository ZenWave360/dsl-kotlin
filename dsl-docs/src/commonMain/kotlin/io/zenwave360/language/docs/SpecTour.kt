package io.zenwave360.language.docs

import io.zenwave360.language.docs.tour.TourContexts
import io.zenwave360.language.docs.tour.TourReader
import io.zenwave360.language.docs.tour.TourSpec
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** A text file beside the models. [path] is as the one of a [DocsSource]. */
data class SpecTourFile(val path: String, val text: String)

/**
 * What the tour of one use case needs (spec:flows/spec-walkthrough#walk-r13): nothing is read from the filesystem.
 *
 * [useCase] is the path of one of the [sources], which are the use cases, event models, ZDLs and ZFLs of the project. [background] is
 * what explains them: the brief, the scope, the ADRs and the verification contracts. [files] are the ones of the tour, told by
 * their names; the ones of other use cases are ignored. All the paths are relative to the folder of `project.md`, which is at [base] from the root of
 * the disk or of the workspace, as in [DossierInput].
 */
data class SpecTourInput(
    val useCase: String,
    val sources: List<DocsSource>,
    val background: List<SpecTourFile> = emptyList(),
    val files: List<SpecTourFile> = emptyList(),
    val base: String? = null,
)

/**
 * What the authors of a tour read (spec:flows/spec-walkthrough#walk-r13): [text] has the [ids] that a slide can point to and the parts of the sources
 * that the use case reaches, with their line numbers. [version] changes when any of them does.
 */
data class SpecTourContext(val text: String, val ids: List<String>, val version: String)

@Serializable
enum class SpecTourMode {
    @SerialName("stakeholder") STAKEHOLDER,
    @SerialName("architect") ARCHITECT,
}

@Serializable
enum class SpecTourView {
    @SerialName("map") MAP,
    @SerialName("use-case") USE_CASE,
    @SerialName("source") SOURCE,

    /** The last slide, with all the doubts: no author writes it. */
    @SerialName("doubts") DOUBTS,
}

/** Lines [from] to [to] of a file, from 1, or all of it when they are null. Only a slide that shows its sources has the [lines], which begin at [firstLine]. */
@Serializable
data class SpecTourSource(val path: String, val from: Int? = null, val to: Int? = null, val firstLine: Int? = null, val lines: List<String> = emptyList())

/** A slide (spec:flows/spec-walkthrough#walk-r14). [at] is an id of the navigation map. [doubts] are places in [SpecTour.doubts]. The texts are Markdown. */
@Serializable
data class SpecTourSlide(
    val title: String,
    val view: SpecTourView,
    val at: String? = null,
    val open: Boolean = false,
    val diagram: Boolean = false,
    val highlight: SpecTourSource? = null,
    val text: String = "",
    val note: String = "",
    val signals: List<String> = emptyList(),
    val sources: List<SpecTourSource> = emptyList(),
    val doubts: List<Int> = emptyList(),
)

@Serializable
enum class SpecTourDoubtKind {
    @SerialName("no-origin") NO_ORIGIN,
    @SerialName("contradiction") CONTRADICTION,
    @SerialName("unsaid") UNSAID,
}

/** A doubt about the spec, for the modes in [modes]. */
@Serializable
data class SpecTourDoubt(
    val title: String,
    val kind: SpecTourDoubtKind,
    val modes: List<SpecTourMode>,
    val at: String? = null,
    val text: String = "",
    val looked: String? = null,
    val foundBy: String? = null,
    val sources: List<SpecTourSource> = emptyList(),
)

/** The story for one mode. [isOutdated] when a source changed since it was written; null when the file does not say from what. */
@Serializable
data class SpecTourStory(val mode: SpecTourMode, val path: String, val title: String, val author: String?, val isOutdated: Boolean?, val slides: List<SpecTourSlide>)

/** Something wrong in a file of the tour, at a [line] from 1. */
@Serializable
data class SpecTourProblem(val path: String, val line: Int, val message: String)

/** The tour of a use case, whose file has [useCaseText]. [language] is that of the texts, for the voice. */
@Serializable
data class SpecTour(
    val useCase: String,
    val title: String,
    val useCaseText: String,
    val language: String?,
    val stories: List<SpecTourStory>,
    val doubts: List<SpecTourDoubt>,
    val problems: List<SpecTourProblem>,
) {
    /** Every field but the null ones. */
    fun toJson(): String = JSON.encodeToString(this)

    private companion object {
        val JSON = Json { encodeDefaults = true; explicitNulls = false }
    }
}

/**
 * Experimental: it may change without notice. What is done without any LLM for the tour of a use case (spec:flows/spec-walkthrough).
 * Line endings are normalized as in [DslDocs]. An [IllegalArgumentException] says that the use case is not one of the sources.
 */
class SpecTours {
    /** The context for the authors. */
    fun context(input: SpecTourInput): SpecTourContext = TourContexts(TourSpec(input)).context

    /** The tour that is in the files, checked against the spec and with each doubt on its slide. What is wrong is a problem, and the rest is there. */
    fun read(input: SpecTourInput): SpecTour = TourSpec(input).let { spec -> TourReader(spec, TourContexts(spec).context.version).tour }
}
