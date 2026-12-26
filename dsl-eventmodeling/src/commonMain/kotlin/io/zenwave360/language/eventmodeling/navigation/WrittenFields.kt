package io.zenwave360.language.eventmodeling.navigation

import io.zenwave360.language.eventmodeling.lint.SeenBefore
import io.zenwave360.language.eventmodeling.model.EventModelField
import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zdl.ZdlShownData

/** The fields that the event models write of a command or a view, in all the places where it is (spec:flows/navigation-map#nav-r15). */
internal class WrittenFields(all: List<List<EventModelField>>) {
    private val fields: List<EventModelField> = joined(all)

    fun toFields(): List<NavigationField> = fields.map(::field)

    /** What a view with them shows. One that says only a type that is not simple, or not even that, may have anything inside. */
    val shown: SeenBefore.Shown by lazy {
        val all = fields.flatMap { field -> listOf(field) + field.fields.orEmpty() }
        val isWhole = all.none { it.fields == null && it.type !in ZdlParser.STANDARD_FIELD_TYPES }
        SeenBefore.Shown(ZdlShownData(all.map { it.name }.toSet(), emptySet(), complete = true), isWhole, looseIds = true)
    }

    /** One that is not said to be optional is required. */
    private fun field(field: EventModelField): NavigationField =
        NavigationField(field.name, Names.title(field.name), field.type, field.isList == true, field.isOptional != true, emptyList(), null, field.fields.orEmpty().map(::field))

    /** Each name once, as the first place that says its type. */
    private fun joined(all: List<List<EventModelField>>): List<EventModelField> = all.flatten().groupBy { it.name }.values.map { same ->
        val said = same.firstOrNull { it.type != null || it.fields != null } ?: same.first()
        val inside = if (said.isList == true) same.mapNotNull { it.fields } else emptyList()
        said.copy(isOptional = same.any { it.isOptional == true }, fields = if (inside.isEmpty()) null else joined(inside))
    }
}
