package io.zenwave360.language.eventmodeling.navigation

import io.zenwave360.language.eventmodeling.lint.Paths
import io.zenwave360.language.eventmodeling.lint.SeenBefore
import io.zenwave360.language.eventmodeling.model.EventModelBlock
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Command
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Event
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Trigger
import io.zenwave360.language.eventmodeling.model.EventModelBlock.View
import io.zenwave360.language.eventmodeling.model.EventModelPlace
import io.zenwave360.language.zfl.semantic.Severity

/** Joins the event models of a folder in one map. It is used once. */
internal class NavigationBuilder(private val models: List<NavigationModel>, private val zdls: NavigationZdls) {

    /** Where a block is: its stretch, and its position in it. */
    private class At(val stretch: Stretch, val position: Int)

    private class Screen(val id: String, val actor: String?, val actorTitle: String?, val title: String, val origin: NavigationScreenOrigin, val order: Int) {
        val views = linkedSetOf<Operation>()
        val journeys = linkedSetOf<Journey>()
        val sources = linkedSetOf<NavigationPlace>()
        var isEntry = false
    }

    private class Action(val id: String, val screen: Screen, val command: Operation) {
        /** Each time that the event models have it. */
        val times = mutableListOf<Pair<Stretch, Command>>()
        val journeys = linkedSetOf<Journey>()
        val sources = linkedSetOf<NavigationPlace>()
    }

    /** What a person sees after an event: views, or a screen that the event goes to. */
    private class After(val views: List<View>, val screens: List<Screen>) {
        val isNothing: Boolean get() = views.isEmpty() && screens.isEmpty()
    }

    private class Outcome(val name: String, val to: Screen?, val isSeen: Boolean, val places: List<NavigationPlace>)

    private val stretches = models.flatMap { it.stretches }
    private val screens = linkedMapOf<String, Screen>()
    private val actions = linkedMapOf<String, Action>()

    /** The views that the event models or a detail have, with their places. */
    private val views = linkedMapOf<Operation, LinkedHashSet<NavigationPlace>>()

    /** The screens of each view of an event model, by the block. */
    private val screensOf = mutableMapOf<EventModelBlock, LinkedHashSet<Screen>>()

    /** The views that each actor sees in each file. */
    private val seenIn = mutableMapOf<String?, MutableMap<String, LinkedHashSet<Operation>>>()
    private val edges = linkedMapOf<Triple<String, String, NavigationEdgeKind>, LinkedHashSet<String>>()
    private val findings = mutableListOf<NavigationFinding>()

    fun build(files: List<NavigationFile>): NavigationGraph {
        addScreens()
        addScreensWithoutName()
        addActions()
        addDetails()
        val outcomes = actions.values.associateWith(::outcomes)
        val built = actions.values.map { action -> built(action, outcomes.getValue(action)) }
        joinJourneys()
        // the views have the details too, which are on the map
        val used = views.keys + models.flatMap { model -> model.stretches.flatMap { stretch -> stretch.blocks.mapNotNull { operation(model, it) } } }
        val unused = zdls.unused(used)
        unused.forEach(::findUnused)
        return NavigationGraph(
            screens = inOrder().map(::built),
            actions = built,
            views = views.map { (view, sources) -> built(view, sources) },
            edges = edges.map { (key, names) -> NavigationEdge(key.first, key.second, key.third, names.toList()) },
            unused = unused,
            findings = findings.sortedWith(compareBy({ Paths.key(it.place.file) }, { it.place.line }, { it.place.column }, { it.ruleId })),
            files = files,
        )
    }

    private fun operation(model: NavigationModel, block: EventModelBlock): Operation? = when (block) {
        is Command -> zdls.operation(model, block, block.context)
        is View -> zdls.operation(model, block, block.context)
        else -> null
    }

    private fun Stretch.view(view: View): Operation = zdls.operation(model, view, view.context)

    /** The screens by their first place, and then those of the ZDL. */
    private fun inOrder(): List<Screen> = screens.values.sortedBy { it.order }

    private fun forEachBlock(visit: (At, EventModelBlock, Int) -> Unit) {
        var order = 0
        stretches.forEach { stretch -> stretch.blocks.forEachIndexed { position, block -> visit(At(stretch, position), block, order++) } }
    }

    private fun screen(actor: String?, name: String, title: String, origin: NavigationScreenOrigin, order: Int): Screen {
        val actorId = actor?.let(Names::id)
        val id = listOfNotNull(actorId, name).joinToString(".")
        return screens.getOrPut(id) { Screen(id, actorId, actor?.let(Names::title), title, origin, order) }
    }

    private fun screen(trigger: Trigger, order: Int = 0) = screen(trigger.actor, Names.id(trigger.name), Names.title(trigger.name), NavigationScreenOrigin.MODEL, order)

    /** spec:flows/navigation-map#nav-r2: the views that go to a screen, and the ones written in a row with them. */
    private fun addScreens() {
        val afterAnotherJourney = mutableListOf<Pair<Screen, At>>()
        forEachBlock { at, block, order ->
            if (block is View) views.getOrPut(at.stretch.view(block)) { linkedSetOf() } += place(block.place)
            if (!block.isPerson) return@forEachBlock
            val screen = screen(block as Trigger, order)
            screen.journeys += at.stretch.journey
            screen.sources += place(block.place)
            val shown = shownIn(block, at)
            shown.forEach { screensOf.getOrPut(it) { linkedSetOf() } += screen }
            screen.views += shown.map { at.stretch.view(it) }
            if (shown.isEmpty() && at.position == 0) afterAnotherJourney += screen to at
        }
        // a task usually starts where another ends: what it showed is taken when the event models say nothing else of the screen
        afterAnotherJourney.groupBy({ it.first }, { it.second }).filterKeys { it.views.isEmpty() }.forEach { (screen, starts) ->
            starts.forEach { at -> at.stretch.previous?.let { before -> screen.views += before.viewsBefore(before.blocks.size).filter { before.model.after(it).isEmpty() }.map { before.view(it) } } }
        }
    }

    private fun shownIn(trigger: Trigger, at: At): List<View> {
        val stretch = at.stretch
        val before = stretch.viewsBefore(at.position)
        val going = stretch.model.before(trigger).filterIsInstance<View>()
        if (going.isEmpty()) return before.filter { stretch.model.after(it).isEmpty() }
        return going.flatMap { view ->
            val position = stretch.positionOf(view) ?: return@flatMap listOf(view)
            // one that goes to another screen is not of this one
            (stretch.viewsBefore(position) + stretch.viewsFrom(position)).filter { it == view || stretch.model.after(it).isEmpty() }
        }.distinct()
    }

    /** The views that a person sees, in their screen or in one without name, and the screen that opens each journey. */
    private fun addScreensWithoutName() {
        val entered = mutableSetOf<Journey>()
        forEachBlock { at, block, order ->
            val journey = at.stretch.journey
            val screen = when {
                block.isPerson -> screen(block as Trigger)
                block is View && !at.stretch.model.isForNobody(block) -> screenOf(block, at, order).also {
                    it.journeys += journey
                    screensOf.getValue(block).forEach { screen ->
                        seenIn.getOrPut(screen.actor) { mutableMapOf() }.getOrPut(at.stretch.model.file) { linkedSetOf() } += at.stretch.view(block)
                    }
                }
                else -> return@forEachBlock
            }
            if (entered.add(journey)) screen.isEntry = true
        }
    }

    private fun screenOf(view: View, at: At, order: Int): Screen {
        screensOf[view]?.let { own -> return own.firstOrNull { at.stretch.journey in it.journeys } ?: own.first() }
        val operation = at.stretch.view(view)
        val actor = personAt(at)?.actor
        val showing = inOrder().filter { operation in it.views && (actor == null || it.actor == Names.id(actor)) }
        val screen = showing.firstOrNull { at.stretch.journey in it.journeys } ?: showing.firstOrNull() ?: withoutName(operation, actor, at, view, order)
        if (screen.origin == NavigationScreenOrigin.UNNAMED) screen.sources += place(view.place)
        screensOf[view] = linkedSetOf(screen)
        return screen
    }

    private fun withoutName(view: Operation, actor: String?, at: At, block: View, order: Int): Screen {
        val screen = screen(actor, "?${view.id}", Names.titleOfQuery(view.name), NavigationScreenOrigin.UNNAMED, order)
        screen.views += view
        val whose = if (actor == null) "no screen shows it" else "no screen of ${Names.title(actor)} shows it"
        find("nav.view-without-screen", Severity.WARNING, "'${view.name}' is seen in '${at.stretch.journey.name}', and $whose.", place(block.place), screen)
        return screen
    }

    /** Who sees what is at a position: the last person before it, or else the next one, in the journey first. */
    private fun personAt(at: At): Trigger? {
        fun Stretch.people() = blocks.filter { it.isPerson }.map { it as Trigger }
        val own = at.stretch.blocks
        val index = stretches.indexOf(at.stretch)
        return own.take(at.position).lastOrNull { it.isPerson } as Trigger?
            ?: own.drop(at.position).firstOrNull { it.isPerson } as Trigger?
            ?: stretches.take(index).asReversed().filter { it.model === at.stretch.model }.firstNotNullOfOrNull { it.people().lastOrNull() }
            ?: stretches.drop(index).filter { it.model === at.stretch.model }.firstNotNullOfOrNull { it.people().firstOrNull() }
    }

    /** spec:flows/navigation-map#nav-r3 */
    private fun addActions() = forEachBlock { at, block, _ ->
        if (!block.isPerson) return@forEachBlock
        val screen = screen(block as Trigger)
        at.stretch.model.after(block).filterIsInstance<Command>().forEach { command ->
            val operation = zdls.operation(at.stretch.model, command, command.context)
            val action = actions.getOrPut("${screen.id}/${operation.id}") { Action("${screen.id}/${operation.id}", screen, operation) }
            action.times += at.stretch to command
            action.journeys += at.stretch.journey
            action.sources += place(command.place)
            join(screen.id, action.id, NavigationEdgeKind.ACTION)
        }
    }

    /** spec:flows/navigation-map#nav-r5 */
    private fun addDetails() = inOrder().forEach { screen ->
        screen.views.toList().forEach views@{ list ->
            val detail = zdls.detailOf(list) ?: return@views
            val showing = inOrder().filter { it.actor == screen.actor && detail in it.views }
            if (screen in showing) return@views
            val target = showing.firstOrNull() ?: Screen(
                listOfNotNull(screen.actor, "#${detail.id}").joinToString("."), screen.actor, screen.actorTitle, Names.titleOfQuery(detail.name), NavigationScreenOrigin.ZDL, Int.MAX_VALUE,
            ).also { screens[it.id] = it }
            target.views += detail
            views.getOrPut(detail) { linkedSetOf() }
            if (target.origin == NavigationScreenOrigin.ZDL) target.journeys += screen.journeys
            join(screen.id, target.id, NavigationEdgeKind.OPEN, list.id)
        }
    }

    /** The events of an action, each with the screen it leads to (spec:flows/navigation-map#nav-r4). */
    private fun outcomes(action: Action): List<Outcome> {
        val times = linkedMapOf<String, MutableList<Triple<Stretch, Event, After>>>()
        action.times.forEach { (stretch, command) ->
            val model = stretch.model
            val siblings = model.flowsFrom(command).filter { (flow, event) ->
                // the order may be read in another way, unless the ZDLs say that it is so
                event is Event && (!flow.hasOtherReading || zdls.mayLeadTo(model.blocks.methods[command.id]?.ref, model.blocks.events[event.id]))
            }.map { it.second as Event }
            siblings.forEach { times.getOrPut(zdls.event(model, it)) { mutableListOf() } += Triple(stretch, it, after(stretch, it, siblings)) }
        }
        return times.map { (id, all) ->
            val event = all.first().second
            val to = all.firstNotNullOfOrNull { (stretch, _, after) -> destination(action.screen, stretch, after) }
            Outcome(event.name, to, all.any { !it.third.isNothing } || id in seenEvents, all.map { place(it.second.place) })
        }
    }

    private val seenEvents: Set<String> by lazy {
        stretches.flatMap { stretch -> stretch.blocks.filterIsInstance<Event>().filter { !after(stretch, it, emptyList()).isNothing }.map { zdls.event(stretch.model, it) } }.toSet()
    }

    /**
     * What a person sees after an event by the flows, also when processes run other commands on the way. When no flow leaves it, what is
     * written after it and the [siblings] of its command.
     */
    private fun after(stretch: Stretch, event: Event, siblings: List<Event>): After {
        val model = stretch.model
        val views = linkedSetOf<View>()
        val people = linkedSetOf<Trigger>()
        fun see(view: View) {
            views += stretch.positionOf(view)?.let(stretch::viewsFrom)?.filter { it == view || !model.isForNobody(it) } ?: listOf(view)
        }
        val visited = mutableSetOf<String>()
        val pending = ArrayDeque<EventModelBlock>(listOf(event))
        while (pending.isNotEmpty()) {
            val block = pending.removeFirst()
            if (!visited.add(block.id)) continue
            model.after(block).forEach { next ->
                when {
                    next is View && !model.isForNobody(next) -> see(next)
                    next.isPerson -> people += next as Trigger
                    next is Command && model.isAskedByPerson(next) -> Unit
                    else -> pending += next
                }
            }
        }
        val position = stretch.positionOf(event)
        if (position != null && model.after(event).isEmpty()) {
            when (val next = stretch.blocks.drop(position + 1).firstOrNull { it !in siblings }) {
                is View -> if (!model.isForNobody(next)) see(next)
                is Trigger -> if (next.isPerson) people += next
                else -> Unit
            }
        }
        return After(views.toList(), people.map { screen(it) })
    }

    /** The screen of the same actor where a person goes on: the one that the views go to, one of the journey, or any. */
    private fun destination(from: Screen, stretch: Stretch, after: After): Screen? {
        fun Collection<Screen>.closest() = filter { it.actor == from.actor }.let { own -> own.firstOrNull { stretch.journey in it.journeys } ?: own.firstOrNull() }
        after.screens.closest()?.let { return it }
        after.views.flatMap { screensOf[it].orEmpty() }.closest()?.let { return it }
        val seen = after.views.map { stretch.view(it) }.toSet()
        val showing = inOrder().filter { screen -> screen.actor == from.actor && screen.views.any { it in seen } }
        return showing.filter { stretch.journey in it.journeys }.ifEmpty { showing }.maxByOrNull { screen -> screen.views.count { it in seen } }
    }

    private fun built(action: Action, events: List<Outcome>): NavigationAction {
        val command = action.command
        events.forEach { event -> event.to?.let { join(action.id, it.id, NavigationEdgeKind.SUCCESS, event.name) } }
        val results = events.map { NavigationResult(NavigationResultKind.EVENT, it.name, Names.title(it.name), null, it.to?.id, staysOnForm = false, page = null) } +
            command.errors.map { error ->
                val page = UiPage.afterFailure(command, error)
                val to = page?.let { screensOf(it, action.screen) }?.let { found -> found.firstOrNull { it.journeys.any(action.journeys::contains) } ?: found.firstOrNull() }
                to?.let { join(action.id, it.id, NavigationEdgeKind.FAILURE, error) }
                NavigationResult(NavigationResultKind.ERROR, error, Names.title(error), zdls.descriptionOfError(command, error), to?.id, staysOnForm = page == null, page = page?.written)
            }
        val input = data(action)
        val at = action.sources.first()
        if (events.isNotEmpty() && events.none { it.isSeen }) {
            find("nav.nothing-after", Severity.INFO, "Nobody sees anything after ${quoted(events.map { it.name })} of '${command.name}'.", events.first().places.first(), action.screen, action)
        }
        val missing = input.filter { it.origin == NavigationDatumOrigin.MISSING }.map { it.field.name }
        if (missing.isNotEmpty()) {
            find("nav.input-missing", Severity.WARNING, "'${command.name}' needs ${missing.joinToString(", ")}, which no screen shows before and nobody knows by heart.", at, action.screen, action)
        }
        compareWithUi(action, events.mapNotNull { it.to }.distinct())
        return NavigationAction(
            action.id, action.screen.id, command.module, command.service, command.name, Names.title(command.name), command.description, command.method != null, command.states,
            input, results, action.journeys.names(), action.sources.toList(), zdls.placeOf(command),
        )
    }

    /** spec:flows/navigation-map#nav-r6 */
    private fun compareWithUi(action: Action, destinations: List<Screen>) {
        val page = UiPage.afterSuccess(action.command) ?: return
        val expected = screensOf(page, action.screen)
        if (destinations.isEmpty() || expected.isEmpty() || destinations.any { it in expected }) return
        val said = if (page.written == null) "by default, as it has no @ui(onSuccess)" else "@ui(onSuccess: \"${page.written}\")"
        val message = "After '${action.command.name}' the event model goes to ${quoted(destinations.map { it.title })}, and the ZDL to '${expected.first().title}' ($said)."
        find("nav.destination-conflict", Severity.WARNING, message, action.sources.first(), action.screen, action)
    }

    private fun screensOf(page: UiPage, from: Screen): List<Screen> {
        val own = inOrder().filter { it.actor == from.actor }
        val found = page.among(own.flatMap { it.views }.distinct())
        return own.filter { screen -> screen.views.any { it in found } }
    }

    /**
     * spec:flows/navigation-map#nav-r7. In a file, what the person has seen before; nobody says which file goes first, so what the
     * person sees in the others counts too, and so does all that the screen shows.
     */
    private fun data(action: Action): List<NavigationDatum> {
        val command = action.command
        val method = command.method ?: return emptyList()
        val seen = action.times.flatMap { (stretch, block) ->
            val elsewhere = seenIn[action.screen.actor].orEmpty().filterKeys { it != stretch.model.file }.values.flatten()
            val always = (action.screen.views + elsewhere).distinct().map { it.shown }.let { SeenBefore.Data(it.filterNotNull(), isPartial = null in it) }
            stretch.model.seenBefore[block.id].orEmpty().map { listOf(it, always) }
        }
        return method.input.zip(zdls.inputOf(command)).map { (input, field) ->
            val shown = seen.map { data -> data.map { it.has(input, method) }.let { if (true in it) true else if (null in it) null else false } }
            val isShown = if (shown.all { it == true }) true else if (null in shown) null else false
            val origin = when {
                isShown == true -> NavigationDatumOrigin.SHOWN
                !field.required || !zdls.hasToBeShown(command, field) -> NavigationDatumOrigin.TYPED
                isShown == null -> null
                else -> NavigationDatumOrigin.MISSING
            }
            NavigationDatum(field, origin)
        }
    }

    /** The order that the author wrote, where no action goes that way. */
    private fun joinJourneys() = stretches.forEach { stretch ->
        val last = mutableMapOf<String?, Screen>()
        stretch.blocks.filter { it.isPerson }.map { screen(it as Trigger) }.forEach { screen ->
            val before = last.put(screen.actor, screen) ?: return@forEach
            if (before != screen && !leads(before, screen)) join(before.id, screen.id, NavigationEdgeKind.NEXT, stretch.journey.name)
        }
    }

    private fun leads(from: Screen, to: Screen): Boolean {
        val sources = setOf(from.id) + actions.values.filter { it.screen === from }.map { it.id }
        return edges.keys.any { (source, target, kind) -> source in sources && target == to.id && kind != NavigationEdgeKind.NEXT }
    }

    private fun findUnused(service: NavigationUnused) {
        val place = service.zdl ?: return
        val named = service.operations.joinToString(", ") { it.name }
        find("nav.not-in-a-journey", Severity.INFO, "No event model uses $named of ${service.service}, which has @ui.", place)
    }

    private fun built(screen: Screen) = NavigationScreen(
        screen.id, screen.actor, screen.actorTitle, screen.title, screen.origin, screen.isEntry, screen.views.map { it.id },
        actions.values.filter { it.screen === screen }.map { it.id }, screen.journeys.names(), screen.sources.toList(),
    )

    private fun built(view: Operation, sources: Set<NavigationPlace>) = NavigationView(
        view.id, view.module, view.service, view.name, Names.titleOfQuery(view.name), view.description,
        view.method?.let { if (view.isList) NavigationViewKind.LIST else NavigationViewKind.DETAIL }, view.method?.returnType,
        zdls.inputOf(view), zdls.outputOf(view), sources.toList(), zdls.placeOf(view),
    )

    private val journeyOrder = stretches.map { it.journey }.distinct().withIndex().associate { (at, journey) -> journey to at }

    private fun Set<Journey>.names(): List<String> = sortedBy(journeyOrder::getValue).map { it.name }.distinct()

    private fun quoted(names: List<String>): String = names.joinToString(", ") { "'$it'" }

    private fun join(from: String, to: String, kind: NavigationEdgeKind, name: String? = null) {
        val names = edges.getOrPut(Triple(from, to, kind)) { linkedSetOf() }
        if (name != null) names += name
    }

    private fun place(place: EventModelPlace) = NavigationPlace(place.sourceRef.file, place.sourceRef.line, place.sourceRef.column, place.endColumn)

    private fun find(ruleId: String, severity: Severity, message: String, place: NavigationPlace, screen: Screen? = null, action: Action? = null) {
        findings += NavigationFinding(ruleId, severity, message, screen?.id, action?.id, place)
    }
}
