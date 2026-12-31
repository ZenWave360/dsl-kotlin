package io.zenwave360.language.docs.dossier

import io.zenwave360.language.docs.DocsSource
import io.zenwave360.language.docs.internal.Anchors
import io.zenwave360.language.docs.internal.Markdown
import io.zenwave360.language.eventmodeling.EventModelSection
import io.zenwave360.language.eventmodeling.EventModeling
import io.zenwave360.language.eventmodeling.lint.ZdlFile

/** The diagrams of an event model under one heading, which is what a use case links to. [title] is null without a heading. */
internal class EventModelPart(val id: String, val slug: String, val title: String?, val diagrams: List<EventModelSection>)

/** An event model of the sources (spec:flows/dossier#dos-r26). What its diagrams name is looked for in the [zdls]. */
internal class EventModelDocument(val source: DocsSource, zdls: List<ZdlFile>) {
    val parts: List<EventModelPart> = EventModeling().sections(source.path, source.content, zdls).groupBy { it.heading }.entries.toList().let { groups ->
        val slugs = Anchors.slugs(groups.map { it.key.orEmpty() })
        groups.mapIndexed { i, (heading, diagrams) -> EventModelPart(source.path + "#" + slugs[i], slugs[i], heading, diagrams) }
    }

    /** The parts that the anchor [element] of a link names, all of them without one. */
    fun named(element: String?): List<EventModelPart> = if (element == null) parts else Markdown.anchor(element).let { slug -> parts.filter { it.slug == slug } }
}
