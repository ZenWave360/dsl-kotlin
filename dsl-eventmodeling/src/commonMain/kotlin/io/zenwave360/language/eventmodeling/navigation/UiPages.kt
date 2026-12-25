package io.zenwave360.language.eventmodeling.navigation

/** The page where the `@ui` of a command goes, by itself or by default (spec:roadmap/ui-navigation#un-r1). */
internal class UiPage(val written: String?, private val service: Service, private val page: String) {

    /** The views that make a screen that page, among [views], those of the screens of an actor (spec:flows/navigation-map#nav-r6). */
    fun among(views: List<Operation>): List<Operation> {
        if (page.startsWith("/")) return onPath(views)
        val own = views.filter { it.ownedBy == service }
        return when {
            page.endsWith("List") -> ofAggregate(own.filter { it.isList }, service.aggregates.firstOrNull { page.equals("${service.pluralOf(it)}List", ignoreCase = true) })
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
        return own.filter { it.isList == (base.size == path.size) }.ifEmpty { own }
    }

    companion object {
        fun afterSuccess(command: Operation): UiPage? {
            val service = command.ownedBy?.takeIf { it.hasUi } ?: return null
            command.onSuccess?.let { return of(it, service) }
            val aggregate = command.method?.returnType?.takeIf { it in service.aggregates && !command.isList }
            val changed = command.method?.entity?.takeIf { it in service.aggregates } ?: service.aggregates.firstOrNull()
            return UiPage(null, service, if (aggregate != null) "${aggregate}Details" else "${changed?.let(service::pluralOf)}List")
        }

        fun afterFailure(command: Operation, error: String): UiPage? = command.ownedBy?.let { service -> command.onFailure(error)?.let { of(it, service) } }

        private fun of(written: String, service: Service) = UiPage(written, service, written.removePrefix("redirect:").trim())
    }
}
