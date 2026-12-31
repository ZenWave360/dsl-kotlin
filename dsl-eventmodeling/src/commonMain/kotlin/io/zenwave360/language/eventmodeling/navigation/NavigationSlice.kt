package io.zenwave360.language.eventmodeling.navigation

import io.zenwave360.language.eventmodeling.lint.Paths

/**
 * What the event model with the path [key], a [Paths.key], says of the map of its folder (spec:flows/navigation-map#nav-r22): its
 * sequences, with the screens where their results lead and the details that their lists open.
 */
internal fun NavigationGraph.only(key: String): NavigationGraph {
    fun isOwn(file: String) = Paths.key(file) == key
    fun isOwn(places: List<NavigationPlace>) = places.any { isOwn(it.file) }
    val own = sequences.filter { isOwn(it.file) }
    val steps = own.flatMap { it.steps }.toSet()
    val actions = actions.filter { it.id in steps }
    val opened = edges.filter { it.kind == NavigationEdgeKind.OPEN && it.from in steps }.map { it.to }
    val shown = steps + actions.map { it.screen } + actions.flatMap { action -> action.results.mapNotNull { it.to } } + opened
    val actionIds = actions.map { it.id }.toSet()
    val names = own.map { it.name }.toSet()
    val screens = screens.filter { it.id in shown }.map { screen -> screen.copy(actions = screen.actions.filter { it in actionIds }, journeys = screen.journeys.filter { it in names }) }
    val cards = screens.map { it.id }.toSet() + actionIds
    val onScreen = screens.flatMap { it.views }.toSet()
    val asked = actions.map { it.command }.toSet()
    val commands = commands.filter { it.id in asked || isOwn(it.sources) }.map { command -> command.copy(actions = command.actions.filter { it in actionIds }) }
    val events = events.filter { isOwn(it.sources) }
    val views = views.filter { it.id in onScreen || isOwn(it.sources) }
    val behind = (commands.map { it.id } + events.map { it.id } + views.map { it.id }).toSet()
    return NavigationGraph(
        screens = screens,
        sequences = own,
        actions = actions.map { action -> action.copy(journeys = action.journeys.filter { it in names }) },
        views = views,
        commands = commands,
        events = events,
        flows = flows.filter { it.from in behind && it.to in behind },
        edges = edges.filter { it.from in cards && it.to in cards },
        unused = emptyList(),
        findings = findings.filter { isOwn(it.place.file) },
        files = files.filter { isOwn(it.file) },
    )
}
