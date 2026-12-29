package io.zenwave360.language.zdl.internal

import io.zenwave360.language.zdl.ZdlModel

/**
 * Puts the fields of `@copy(X)` in the type that has it: X's come first, and an own one with the same name takes the place of the copied
 * one. Each copied field is a copy of its declaration, with the type that declares it in `copiedFrom`, and has no location of its own.
 * Relationships are not copied. X may be any entity, input, output or event of the ZDL, with copies of its own; one that is not there,
 * an enum or a cycle gives nothing.
 */
internal object ZdlCopies {
    const val COPIED_FROM = "copiedFrom"

    fun resolve(model: ZdlModel) {
        val sections = listOf(model.getEntities(), model.getInputs(), model.getOutputs(), model.getEvents())
        val copying = sections.flatMap { it.values }.mapNotNull { it as? Map<*, *> }.filter { sourcesOf(it).isNotEmpty() }
        // All of them are read before any is written, so the order of the declarations does not count.
        copying.map { it to fieldsOf(sections, it, emptySet()) }.forEach { (type, fields) ->
            @Suppress("UNCHECKED_CAST")
            val own = type["fields"] as? MutableMap<String, Any?> ?: return@forEach
            own.clear()
            own.putAll(fields)
        }
    }

    private fun sourcesOf(type: Map<*, *>): List<String> = when (val copy = (type["options"] as? Map<*, *>)?.get("copy")) {
        null -> emptyList()
        is List<*> -> copy.mapNotNull { it?.toString() }
        else -> listOf(copy.toString())
    }

    private fun fieldsOf(sections: List<Map<String, Any?>>, type: Map<*, *>, visiting: Set<String>): Map<String, Any?> {
        val inside = visiting + type["name"].toString()
        val fields = linkedMapOf<String, Any?>()
        sourcesOf(type).filterNot { it in inside }.forEach { name ->
            val source = sections.firstNotNullOfOrNull { it[name] as? Map<*, *> } ?: return@forEach
            fieldsOf(sections, source, inside).forEach { (field, declaration) ->
                val copied = linkedMapOf<String, Any?>()
                (declaration as? Map<*, *>).orEmpty().forEach { (key, value) -> copied[key.toString()] = value }
                if (COPIED_FROM !in copied) copied[COPIED_FROM] = name
                fields[field] = copied
            }
        }
        (type["fields"] as? Map<*, *>).orEmpty().forEach { (field, declaration) -> fields[field.toString()] = declaration }
        return fields
    }
}
