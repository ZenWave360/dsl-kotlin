package io.zenwave360.language.zdl.view

import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.zdl.view.ZdlToMermaidClassDiagramTransformer.Companion.memberText

/**
 * One Mermaid class diagram per service method, commands and queries alike, left to right with the service in the
 * centre: its input, the commands it calls, what it returns, how it fails and the events it publishes
 * (spec:dsl-kotlin/zdl-diagrams#zd-r1). The arrows are written in that order, which is the one of execution.
 *
 * The enums, entities and nested types used by the fields of the input are drawn on its side, and those of the output
 * and the events on the other, so a type used on both sides is drawn twice and no line crosses the service.
 *
 * The annotations of the command are above its signature, except `@calls`, which is the arrows.
 *
 * [clients] gives the ZDL behind a `zdl client X`, for the signatures and the module of the commands called there; without
 * it only their names are drawn.
 */
class ZdlCommandToMermaidClassDiagramTransformer(private val clients: (String) -> ZdlDomain? = { null }) {

    fun transform(model: ZdlModel): List<CommandClassDiagram> = transform(ZdlDomain(model))

    fun transform(domain: ZdlDomain): List<CommandClassDiagram> =
        domain.services.flatMap { service -> service.methods.map { render(domain, service, it) } }

    /** The diagram without a ZDL to look the types up in: no fields. */
    fun transform(service: ZdlService, command: ZdlCommand): CommandClassDiagram = render(null, service, command)

    /** Null when the ZDL does not declare the service or the command. */
    fun transform(domain: ZdlDomain, serviceName: String, commandName: String): CommandClassDiagram? {
        val service = domain.services.firstOrNull { it.name == serviceName } ?: return null
        val command = service.methods.firstOrNull { it.name == commandName } ?: return null
        return render(domain, service, command)
    }

    fun transform(domain: ZdlDomain, service: ZdlService, command: ZdlCommand): CommandClassDiagram = render(domain, service, command)

    private fun render(domain: ZdlDomain?, service: ZdlService, command: ZdlCommand): CommandClassDiagram {
        val diagram = Diagram(domain)
        command.parameter?.let { diagram.type("input", it, "input", INPUT, input = true) }
        diagram.block("service", service.name, "service", annotations(command) + signature(command), SERVICE)
        if (command.parameter != null) diagram.link("input --> service")

        val calls = command.calls.withIndex().groupBy { it.value.zdl to it.value.service }.entries
        calls.forEachIndexed { index, (target, entries) ->
            val (client, name) = target
            val called = if (client == null) domain else clients(client)
            val methods = called?.services?.firstOrNull { it.name == name }?.methods.orEmpty()
            val members = entries.map { it.value.command }.distinct().map { c -> methods.firstOrNull { it.name == c }?.let(::signature) ?: safe(c) }
            val module = called?.module ?: client?.let(::moduleOf) ?: "service"
            diagram.block("called_$index", name, module, members, CALLED)
            diagram.link("service ..> called_$index : ${entries.joinToString(", ") { "${it.index + 1}" }}. calls")
        }
        command.returnType?.let {
            diagram.type("output", it, "output", OUTPUT)
            diagram.link("service --> output : returns")
        }
        if (command.errors.isNotEmpty()) {
            diagram.block("errors", "Errors", "errors", command.errors.map(::safe), ERRORS)
            diagram.link("service --> errors : or fails with")
        }
        command.eventNames.forEachIndexed { index, event ->
            diagram.type("event_$index", event, "event", EVENT)
            diagram.link("service --> event_$index : publishes")
        }
        diagram.usedTypes()
        return CommandClassDiagram(service.name, command.name, diagram.text())
    }

    private class Diagram(private val domain: ZdlDomain?) {
        private val blocks = StringBuilder()
        private val links = LinkedHashSet<String>()
        private val styles = StringBuilder()

        /** A type drawn on the side of the input or on the other one. */
        private data class Drawn(val name: String, val input: Boolean)

        private val drawn = LinkedHashMap<Drawn, String>()
        private val pending = ArrayDeque<Drawn>()

        fun link(text: String) {
            links += text
        }

        fun block(id: String, name: String, stereotype: String, members: List<String>, style: String) {
            // The label apart from the name: two classes may have the same one, such as an entity that is input and output.
            blocks.append("    class $id[\"").append(safe(name)).append("\"]\n")
            blocks.append("    class $id {\n        <<").append(safe(stereotype)).append(">>\n")
            members.filter { it.isNotBlank() }.forEach { blocks.append("        ").append(it).append('\n') }
            blocks.append("    }\n")
            styles.append("    style $id $style\n")
        }

        fun type(id: String, name: String, stereotype: String, style: String, input: Boolean = false, followed: Boolean = true) {
            val members = if (domain?.kindOf(name) == ZdlTypeKind.ENUM) domain.enumValues(name).map { safe(it.name) }
            else domain?.fieldsOf(name).orEmpty().map { safe(it.name) + " " + marked(it.type, it.isArray, false) }
            block(id, name, stereotype, members, style)
            val type = Drawn(name, input)
            drawn[type] = id
            if (followed) pending += type
        }

        /** The enums, entities and nested types of the fields. An aggregate root that a field refers to is drawn, but its own fields are not followed. */
        fun usedTypes() {
            val domain = domain ?: return
            val uses = LinkedHashSet<Pair<String, String>>()
            while (pending.isNotEmpty()) {
                val owner = pending.removeFirst()
                val id = drawn.getValue(owner)
                for (field in domain.fieldsOf(owner.name)) {
                    val type = domain.types[field.type] ?: continue
                    val key = Drawn(type.name, owner.input)
                    if (key !in drawn) {
                        val root = type.name in domain.aggregateRoots
                        val stereotype = when {
                            root -> "aggregate"
                            type.embedded -> "embedded"
                            type.kind == ZdlTypeKind.ENUM -> "enumeration"
                            else -> type.kind.name.lowercase()
                        }
                        type("type_${drawn.size}", type.name, stereotype, MermaidLight.classStyle(stereotype), owner.input, followed = !root)
                    }
                    val target = drawn.getValue(key)
                    val many = if (field.isArray) "\"*\" " else ""
                    // On the side of the input the arrow is written from the type, so that Mermaid puts the type at its left.
                    uses += target to (if (owner.input) "$target $many<-- $id : ${safe(field.name)}" else "$id --> $many$target : ${safe(field.name)}")
                }
            }
            // The arrows to a type with several owners go last: when they cross others, Mermaid moves the calls out of their order.
            val owners = uses.groupingBy { it.first }.eachCount()
            uses.sortedBy { owners.getValue(it.first) > 1 }.forEach { link(it.second) }
        }

        fun text(): String = buildString {
            append(MermaidLight.FRONT_MATTER).append("classDiagram\n    direction LR\n").append(blocks)
            links.forEach { append("    ").append(it).append('\n') }
            append(styles)
        }
    }

    private companion object {
        const val INPUT = "fill:#dcfce7,stroke:#15803d,color:#111111"
        const val SERVICE = "fill:#dbeafe,stroke:#1d4ed8,color:#111111"
        const val CALLED = "fill:#f3f4f6,stroke:#888888,color:#111111"
        const val OUTPUT = "fill:#ffffff,stroke:#333333,color:#111111"
        const val ERRORS = "fill:#fee2e2,stroke:#b91c1c,color:#111111"
        const val EVENT = "fill:#ffedd5,stroke:#c2410c,color:#111111"

        fun signature(command: ZdlCommand): String {
            val args = listOfNotNull(if (command.hasId) "id" else null, command.parameter?.let { marked(it, false, command.parameterIsOptional) })
            return safe(command.name) + "(" + args.joinToString(", ") + ")" +
                (command.returnType?.let { " " + marked(it, command.returnIsArray, command.returnIsOptional) } ?: "")
        }

        const val MAX_ANNOTATION = 80

        /** The annotations as written, one per line, cut when they are too long. */
        fun annotations(command: ZdlCommand): List<String> = command.annotations.filter { it.name != "calls" }.map { annotation ->
            val value = annotation.value
            val inside = if (value is Map<*, *>) value.entries.joinToString(", ") { "${it.key}: ${written(it.value)}" } else value?.let(::written)
            val text = "@" + annotation.name + (inside?.let { "($it)" } ?: "")
            encoded(if (text.length > MAX_ANNOTATION) text.take(MAX_ANNOTATION - 1) + "…" else text)
        }

        private val PLAIN = Regex("[\\p{L}\\p{N}_.]+")

        private fun written(value: Any?): String = when (value) {
            is Map<*, *> -> value.entries.joinToString(", ", "{ ", " }") { "${it.key}: ${written(it.value)}" }
            is List<*> -> value.joinToString(", ", "[", "]") { written(it) }
            is String -> if (PLAIN.matches(value)) value else "\"$value\""
            else -> value.toString()
        }

        /** What Mermaid would interpret, as character codes: with a plain `(` the line would also be a method. Markup is left out. */
        private fun encoded(text: String): String = text.replace(Regex("[\\r\\n]+"), " ").filter { it !in "<>`" }
            .replace(Regex("[^\\p{L}\\p{N}\\s_.,/@=…-]")) { "#${it.value[0].code};" }

        /** `CatalogInventoryZdl` -> `catalog-inventory`. */
        fun moduleOf(client: String): String = client.removeSuffix("Zdl").replace(Regex("(?<=[a-z0-9])(?=[A-Z])"), "-").lowercase()

        fun safe(text: String): String = memberText(text).replace("[", "").replace("]", "")

        fun marked(type: String, array: Boolean, optional: Boolean): String = safe(type) + (if (array) "#91;#93;" else "") + (if (optional) "?" else "")
    }
}

data class CommandClassDiagram(val service: String, val command: String, val mermaid: String)
