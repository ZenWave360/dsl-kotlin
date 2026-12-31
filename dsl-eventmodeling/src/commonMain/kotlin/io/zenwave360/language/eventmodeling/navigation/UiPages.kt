package io.zenwave360.language.eventmodeling.navigation

/**
 * The pages that the generator makes for a service, of its first aggregate only (spec:roadmap/ui-navigation#un-r2). They are looked for as it
 * does: `@ui` fails the generation with any other.
 */
private class GeneratedPages(private val service: Service) {
    private val aggregate: String? = service.aggregates.firstOrNull()
    private val entity: Map<*, *>? = aggregate?.let { service.zdl.model.getEntities()[it] as? Map<*, *> }
    private val instance: String? = entity?.get("instanceName")?.toString()
    private val operations = service.methods.map { Operation(null, it.name, it, service) }

    /** The first one, whatever it returns. */
    private val list: Operation? = operations.firstOrNull { it.isList || it.isPaginated }
    private val details: Operation? = operations.firstOrNull {
        it.takesId && !it.isList && !it.isPaginated && it.method?.definition?.get("parameter") == null && !it.method!!.hasTransition && it.method.returnType == aggregate &&
            (it.isGet || (!it.isWrite && (it.method.definition["returnTypeIsOptional"] == true || FORM_PAGE.containsMatchIn(it.name))))
    }

    /** What the pages of an id have in their path. */
    private val keys: List<String> = if (details?.method?.definition?.get("naturalId") == true) naturalKeys() else listOf("id")

    private fun naturalKeys() = (entity?.get("fields") as? Map<*, *>).orEmpty().filterValues { ((it as? Map<*, *>)?.get("options") as? Map<*, *>)?.containsKey("naturalId") == true }.keys.map { it.toString() }

    private fun isAt(page: Operation?, view: Operation) = page != null && view.ownedBy == service && view.name == page.name

    private fun shows(views: Collection<Operation>, page: Operation?) = views.any { isAt(page, it) }

    fun isList(view: Operation): Boolean = isAt(list, view)

    private fun returnsAggregate(command: Operation) = command.method?.returnType == aggregate && !command.isList

    /** The page of its own service where [command] can go to see one of [views]. */
    fun pageFor(command: Operation, views: Collection<Operation>): String? = when {
        entity == null -> null
        shows(views, list) -> "redirect:${entity["instanceNamePlural"]}List"
        shows(views, details) && (command.takesId || returnsAggregate(command)) -> "redirect:${instance}Details"
        else -> null
    }

    /** The path in this service, which is not the one of [command] (spec:roadmap/ui-navigation#un-r6). */
    fun pathFor(command: Operation, views: Collection<Operation>): String? {
        val base = service.uiPath ?: return null
        val own = GeneratedPages(command.ownedBy!!)
        val isSameAggregate = service.zdl === command.ownedBy.zdl && aggregate == own.aggregate
        val path = when {
            shows(views, list) -> base
            !shows(views, details) -> return null
            isSameAggregate -> base + keys.map { "{$it}" }
            keys == listOf("id") -> base + "{${instance}Id}"
            else -> return null
        }
        return path.takeIf { parts -> parts.filter { it.startsWith("{") }.all { own.resolves(it.trim('{', '}'), command) } }?.joinToString("/", "redirect:/")
    }

    /** Whether a parameter is of the key of [command], or a field of the aggregate that it returns. */
    private fun resolves(name: String, command: Operation): Boolean {
        val key = if (!command.takesId) emptyList() else if (command.method?.definition?.get("naturalId") == true) naturalKeys() else listOf("id")
        return name in key || (returnsAggregate(command) && (name == "id" || name in (entity?.get("fields") as? Map<*, *>).orEmpty()))
    }

    private companion object {
        val FORM_PAGE = Regex("^(get|find|read|load|show)")
    }
}

/** The page where the `@ui` of a command goes, by itself or by default (spec:roadmap/ui-navigation#un-r1). */
internal class UiPage(val written: String?, private val service: Service, private val page: String) {

    /** The views that make a screen that page, among [views], those of the screens of an actor (spec:flows/navigation-map#nav-r6). */
    fun among(views: List<Operation>): List<Operation> {
        if (page.startsWith("/")) return onPath(views)
        val own = views.filter { it.ownedBy == service }
        return when {
            page.endsWith("List") -> own.filter { page.equals(nameOfList(service), ignoreCase = true) && GeneratedPages(service).isList(it) }
            page.endsWith("Details") -> ofAggregate(own.filter { !it.isList && it.takesId }, service.aggregates.firstOrNull { page.equals("${it}Details", ignoreCase = true) })
            else -> emptyList()
        }
    }

    /** Those that return [aggregate], or else something that is no other aggregate of the service: a summary of it. */
    private fun ofAggregate(views: List<Operation>, aggregate: String?): List<Operation> {
        if (aggregate == null) return emptyList()
        return views.filter { it.method?.returnType == aggregate }.ifEmpty { views.filter { it.method?.returnType !in service.aggregates } }
    }

    /** `/customers/{customerId}` is the detail of the service with `@ui("/customers")`. */
    private fun onPath(views: List<Operation>): List<Operation> {
        val path = pathParts(page)
        fun isParameter(part: String) = part.startsWith("{")
        fun isAt(base: List<String>) = base.size <= path.size && base.zip(path).all { (a, b) -> a == b || isParameter(a) || isParameter(b) }
        val base = views.mapNotNull { it.ownedBy?.uiPath }.filter(::isAt).maxByOrNull { it.size } ?: return emptyList()
        val own = views.filter { it.ownedBy?.uiPath == base }
        val (lists, others) = own.partition { GeneratedPages(it.ownedBy!!).isList(it) }
        return if (base.size == path.size) lists else others.filter { !it.isList }
    }

    companion object {
        fun afterSuccess(command: Operation): UiPage? {
            val service = command.ownedBy?.takeIf { it.hasUi } ?: return null
            command.onSuccess?.let { return of(it, service) }
            val aggregate = service.aggregates.firstOrNull()?.takeIf { it == command.method?.returnType && !command.isList }
            return UiPage(null, service, if (aggregate != null) "${aggregate}Details" else nameOfList(service))
        }

        /** The page to write in the `@ui` of [command] so that it goes where a person sees one of [views]; null when no page is that. */
        fun towards(command: Operation, views: Collection<Operation>): UiPage? {
            val service = command.ownedBy ?: return null
            val page = GeneratedPages(service).pageFor(command, views)
                ?: views.mapNotNull { it.ownedBy }.distinct().filter { it != service }.firstNotNullOfOrNull { GeneratedPages(it).pathFor(command, views) }
            // one that only names a page, to forward to it, still does
            val isForward = command.onSuccess?.trim()?.let { it.isNotEmpty() && !it.startsWith("redirect:") } == true
            return page?.let { of(if (isForward && !it.startsWith("redirect:/")) it.removePrefix("redirect:") else it, service) }
        }

        private fun nameOfList(service: Service) = "${service.aggregates.firstOrNull()?.let(service::pluralOf)}List"

        fun afterFailure(command: Operation, error: String): UiPage? = command.ownedBy?.let { service -> command.onFailure(error)?.let { of(it, service) } }

        private fun of(written: String, service: Service) = UiPage(written, service, written.removePrefix("redirect:").trim())
    }
}
