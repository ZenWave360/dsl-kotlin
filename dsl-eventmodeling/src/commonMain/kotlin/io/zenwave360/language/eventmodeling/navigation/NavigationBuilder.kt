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

    /** An event of an action, or a view that comes back from it. [toFrom] is where it leads each time, by the place of the command, and [to] the first of those. */
    private class Outcome(val kind: NavigationResultKind, val name: String, val arrival: NavigationArrival?, val to: Screen?, val toFrom: Map<NavigationPlace, Screen>, val isSeen: Boolean, val places: List<NavigationPlace>)

    private val stretches = models.flatMap { it.stretches }

    /** What the event models write of the commands and the views that are in no ZDL (spec:flows/navigation-map#nav-r15). */
    private val written: Map<Operation, WrittenFields> = stretches.flatMap { stretch -> stretch.blocks.mapNotNull { block -> operation(stretch.model, block)?.let { it to block.fields } } }
        .filter { (operation, fields) -> !operation.isInZdl && fields != null }.groupBy({ it.first }, { it.second!! }).mapValues { WrittenFields(it.value) }
    private val seenBefore = models.associateWith { model -> model.seenBefore { view -> operation(model, view)?.let(::shownBy) } }
    /** The commands and the views as an event model writes them, the first time. */
    private val labels: Map<Operation, String> = buildMap {
        stretches.forEach { stretch ->
            stretch.blocks.forEach { block -> operation(stretch.model, block)?.let { getOrPut(it) { stretch.model.references[block.id]?.let { written -> "${written.module}.${written.name}" } ?: block.name } } }
        }
    }
    private val screens = linkedMapOf<String, Screen>()
    private val actions = linkedMapOf<String, Action>()

    /** The views that the event models or a detail have, with their places. */
    private val views = linkedMapOf<Operation, LinkedHashSet<NavigationPlace>>()

    /** The screens of each view of an event model, by the block. */
    private val screensOf = mutableMapOf<EventModelBlock, LinkedHashSet<Screen>>()

    /** The views of a screen that the event model names beside them. */
    private val named = mutableSetOf<View>()
    private val edges = linkedMapOf<Triple<String, String, NavigationEdgeKind>, LinkedHashSet<String>>()
    private val findings = mutableListOf<NavigationFinding>()

    /** The findings that the ZDL can be corrected for, with all their places. */
    val conflicts = mutableListOf<DestinationConflict>()

    fun build(files: List<NavigationFile>): NavigationGraph {
        addScreens()
        addScreensWithoutName()
        addActions()
        addDetails()
        val outcomes = actions.values.associateWith(::outcomes)
        val built = actions.values.map { action -> built(action, outcomes.getValue(action)) }
        outcomes.flatMap { (action, events) -> readings(action, events) }.groupBy { it.action.command }.values.forEach { same -> same.forEach { compareWithUi(it, same) } }
        joinJourneys()
        // the views have the details too, which are on the map
        val used = views.keys + models.flatMap { model -> model.stretches.flatMap { stretch -> stretch.blocks.mapNotNull { operation(model, it) } } }
        val unused = zdls.unused(used)
        unused.forEach(::findUnused)
        val behind = NavigationBehind(models, zdls)
        return NavigationGraph(
            screens = inOrder().map(::built),
            sequences = sequences(),
            actions = built,
            views = views.map { (view, sources) -> built(view, sources) },
            commands = behind.commands.map { (command, sources) -> command(command, sources) },
            events = behind.events,
            flows = behind.flows,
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
        val actorId = actor?.let(Names::id)?.ifEmpty { null }
        val id = listOfNotNull(actorId, name).joinToString(".")
        return screens.getOrPut(id) { Screen(id, actorId, actor?.let(Names::title), title, origin, order) }
    }

    private fun screen(trigger: Trigger, order: Int = 0) = screen(trigger.actor, Names.id(trigger.name), Names.title(trigger.name), NavigationScreenOrigin.MODEL, order)

    /** spec:flows/navigation-map#nav-r2: the views that go to a screen, and the ones written in a row with them. */
    private fun addScreens() {
        val starting = mutableListOf<Pair<Screen, Stretch>>()
        forEachBlock { at, block, order ->
            if (block is View) views.getOrPut(at.stretch.view(block)) { linkedSetOf() } += place(block.place)
            if (!block.isPerson) return@forEachBlock
            val screen = screen(block as Trigger, order)
            screen.journeys += at.stretch.journey
            screen.sources += place(block.place)
            val shown = shownIn(block, at.stretch.model)
            named += shown
            shown.forEach { screensOf.getOrPut(it) { linkedSetOf() } += screen }
            screen.views += shown.map { at.stretch.view(it) }
            if (shown.isEmpty() && at.position == 0) at.stretch.previous?.let { starting += screen to it }
        }
        // a task usually starts where another ends: what it showed is taken when the event models say nothing else of the screen
        starting.groupBy({ it.first }, { it.second }).filterKeys { it.views.isEmpty() }.forEach { (screen, tasks) ->
            tasks.filter { task -> task.lastPerson.let { it == null || screen(it).actor == screen.actor } }.forEach { task ->
                val views = task.lastViews.filter { task.model.after(it).isEmpty() }
                screen.views += views.map { task.view(it) }
                if (task.lastPerson == null) views.forEach { screensOf.getOrPut(it) { linkedSetOf() } += screen }
            }
        }
        addResponses()
    }

    /** spec:flows/navigation-map#nav-r18: a response that no screen follows stays on the one of its command, and none is drawn twice. */
    private fun addResponses() {
        forEachBlock { at, block, _ ->
            val model = at.stretch.model
            if (block !is View || model.isResponse(block) != true || model.after(block).isNotEmpty() || block in screensOf) return@forEachBlock
            model.answeredBy(block).flatMap(model::before).filter { it.isPerson }.map { screen(it as Trigger) }.forEach { screen ->
                screensOf.getOrPut(block) { linkedSetOf() } += screen
                screen.views += at.stretch.view(block)
            }
        }
        screens.values.forEach { screen ->
            val queried = screen.views.filter { it.method != null }.map { it.type to it.isList }.toSet()
            screen.views.removeAll { it.response != null && (it.type to it.isList) in queried }
        }
    }

    private fun shownIn(trigger: Trigger, model: NavigationModel): List<View> {
        val going = model.before(trigger).filterIsInstance<View>()
        // of a row, not those that go to another screen
        return going.flatMap { view -> model.rowOf(view).filter { it in going || model.after(it).isEmpty() } }.distinct()
    }

    /** The views that a person sees, in their screen or in one without name, and the screen that opens each journey. */
    private fun addScreensWithoutName() {
        val entered = mutableSetOf<Journey>()
        forEachBlock { at, block, order ->
            val journey = at.stretch.journey
            val screen = when {
                block.isPerson -> screen(block as Trigger)
                block is View && !at.stretch.model.isForNobody(block) -> screenOf(block, at, order).also { it.journeys += journey }
                else -> return@forEachBlock
            }
            if (entered.add(journey)) screen.isEntry = true
        }
    }

    private fun screenOf(view: View, at: At, order: Int): Screen {
        screensOf[view]?.let { own -> return own.firstOrNull { at.stretch.journey in it.journeys } ?: own.first() }
        val operation = at.stretch.view(view)
        val actor = personAt(at)?.actor
        val showing = inOrder().filter { operation in it.views && (actor == null || it.actor == Names.id(actor).ifEmpty { null }) }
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

    /** Who sees what is at a position: the last person before it, or else the next one, in the slice first and then in the journey. */
    private fun personAt(at: At): Trigger? {
        val own = at.stretch.blocks
        val index = stretches.indexOf(at.stretch)
        val before = stretches.take(index).asReversed().filter { it.model === at.stretch.model }
        val after = stretches.drop(index + 1).filter { it.model === at.stretch.model }
        fun next(stretch: Stretch) = stretch.blocks.firstOrNull { it.isPerson } as Trigger?
        fun Stretch.isOfJourney() = journey == at.stretch.journey
        return own.take(at.position).lastOrNull { it.isPerson } as Trigger?
            ?: own.drop(at.position).firstOrNull { it.isPerson } as Trigger?
            ?: before.filter { it.isOfJourney() }.firstNotNullOfOrNull { it.lastPerson }
            ?: after.filter { it.isOfJourney() }.firstNotNullOfOrNull(::next)
            ?: before.firstNotNullOfOrNull { it.lastPerson }
            ?: after.firstNotNullOfOrNull(::next)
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

    /** spec:flows/navigation-map#nav-r5, nav-r16 */
    private fun addDetails() {
        val pending = ArrayDeque(inOrder())
        while (pending.isNotEmpty()) {
            val screen = pending.removeFirst()
            screen.views.flatMap { view -> zdls.detailsOf(view).map { view to it } }.forEach { (list, detail) ->
                val showing = inOrder().filter { it.actor == screen.actor && detail in it.views }
                if (screen in showing) return@forEach
                val target = showing.firstOrNull() ?: detailScreen(screen, detail).also { pending += it }
                if (target.origin == NavigationScreenOrigin.ZDL) target.journeys += screen.journeys
                join(screen.id, target.id, NavigationEdgeKind.OPEN, list.id)
            }
        }
    }

    private fun detailScreen(from: Screen, detail: Operation): Screen {
        val id = listOfNotNull(from.actor, "#${detail.id}").joinToString(".")
        views.getOrPut(detail) { linkedSetOf() }
        return Screen(id, from.actor, from.actorTitle, Names.titleOfQuery(detail.name), NavigationScreenOrigin.ZDL, Int.MAX_VALUE).also {
            it.views += detail
            screens[id] = it
        }
    }

    /**
     * The events of an action, each with the screen it leads to (spec:flows/navigation-map#nav-r4), and what comes back from it. When
     * something comes back, an event with nothing after it is what the ZDL publishes, and no result for the person (spec:flows/navigation-map#nav-r18),
     * unless it says that the command did not end well: then nothing came back (spec:flows/navigation-map#nav-r25).
     */
    private fun outcomes(action: Action): List<Outcome> {
        val times = linkedMapOf<String, MutableList<Triple<Stretch, Event, After>>>()
        val screensFrom = mutableMapOf<String, LinkedHashMap<NavigationPlace, Screen>>()
        action.times.forEach { (stretch, command) ->
            val model = stretch.model
            model.publishedBy(command, zdls).forEach { event ->
                val id = zdls.event(model, event)
                val after = after(stretch, event)
                times.getOrPut(id) { mutableListOf() } += Triple(stretch, event, after)
                destination(action.screen, stretch, after)?.let { screensFrom.getOrPut(id) { linkedMapOf() }.getOrPut(place(command.place)) { it } }
            }
        }
        val answers = answers(action)
        return times.filterNot { (_, all) -> answers.isNotEmpty() && all.all { it.third.isNothing } && !action.command.isFailure(all.first().second.name) }.map { (id, all) ->
            val event = all.first().second
            val toFrom = screensFrom[id].orEmpty()
            val arrival = all.firstNotNullOfOrNull { (stretch, _, after) -> arrival(stretch.model, after.views) }
            Outcome(NavigationResultKind.EVENT, event.name, arrival, toFrom.values.firstOrNull(), toFrom, all.any { !it.third.isNothing } || id in seenEvents, all.map { place(it.second.place) })
        } + answers
    }

    /** What comes back from an action without an event, one for each time that it is another (spec:flows/navigation-map#nav-r18). */
    private fun answers(action: Action): List<Outcome> {
        class Answer(val time: Pair<Stretch, Command>, val views: List<View>)
        return action.times.mapNotNull { time ->
            val model = time.first.model
            val views = model.after(time.second).filterIsInstance<View>().filterNot(model::isForNobody)
            if (views.isEmpty()) null else Answer(time, views)
        }.groupBy { answer -> answer.views.map { answer.time.first.view(it) } }.map { (views, all) ->
            val toFrom = linkedMapOf<NavigationPlace, Screen>()
            all.forEach { answer -> destination(action.screen, answer.time.first, After(answer.views, emptyList()))?.let { toFrom.getOrPut(place(answer.time.second.place)) { it } } }
            val first = all.first()
            Outcome(NavigationResultKind.VIEW, views.first().name, arrival(first.time.first.model, first.views), toFrom.values.firstOrNull(), toFrom, true, all.flatMap { it.views }.map { place(it.place) })
        }
    }

    private fun arrival(model: NavigationModel, views: List<View>): NavigationArrival? = views.mapNotNull(model::isResponse).let {
        if (true in it) NavigationArrival.RESPONSE else if (false in it) NavigationArrival.REDIRECT else null
    }

    private val seenEvents: Set<String> by lazy {
        stretches.flatMap { stretch -> stretch.blocks.filterIsInstance<Event>().filter { !after(stretch, it).isNothing }.map { zdls.event(stretch.model, it) } }.toSet()
    }

    /**
     * What a person sees after an event by the flows, also when processes run other commands on the way. When it ends its slice, the
     * views that the next one of a written timeline begins with.
     */
    private fun after(stretch: Stretch, event: Event): After {
        val model = stretch.model
        val views = linkedSetOf<View>()
        val people = linkedSetOf<Trigger>()
        val visited = mutableSetOf<String>()
        val pending = ArrayDeque<EventModelBlock>(listOf(event))
        while (pending.isNotEmpty()) {
            val block = pending.removeFirst()
            if (!visited.add(block.id)) continue
            model.after(block).forEach { next ->
                when {
                    next is View && !model.isForNobody(next) -> // of a row, not those that come after another event
                        views += model.rowOf(next).filter { it == next || (!model.isForNobody(it) && model.before(it).none { cause -> (cause is Event || cause is Command) && cause != block }) }
                    next.isPerson -> people += next as Trigger
                    next is Command && model.isAskedByPerson(next) -> Unit
                    else -> pending += next
                }
            }
        }
        if (stretch.isWritten && model.after(event).isEmpty() && stretch.endsIn(event)) {
            views += stretch.next?.firstViews.orEmpty().filterNot(model::isForNobody)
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
        val (failures, successes) = events.partition { it.kind == NavigationResultKind.EVENT && command.isFailure(it.name) }
        successes.forEach { event -> event.to?.let { join(action.id, it.id, NavigationEdgeKind.SUCCESS, event.name) } }
        failures.forEach { event -> event.to?.let { join(action.id, it.id, NavigationEdgeKind.FAILURE, event.name) } }
        val results = successes.map { NavigationResult(it.kind, it.name, if (it.kind == NavigationResultKind.VIEW) Names.titleOfQuery(it.name) else Names.title(it.name), null, it.to?.id, staysOnForm = false, page = null, it.arrival) } +
            failures.map { NavigationResult(it.kind, it.name, Names.title(it.name), null, it.to?.id, staysOnForm = it.to == null, page = null, it.arrival, isFailure = true) } +
            command.errors.map { error ->
                val page = UiPage.afterFailure(command, error)
                val to = page?.let { screensOf(it, action.screen) }?.let { found -> found.firstOrNull { it.journeys.any(action.journeys::contains) } ?: found.firstOrNull() }
                to?.let { join(action.id, it.id, NavigationEdgeKind.FAILURE, error) }
                NavigationResult(NavigationResultKind.ERROR, error, Names.title(error), zdls.descriptionOfError(command, error), to?.id, staysOnForm = page == null, page = page?.written)
            }
        val input = data(action)
        if (events.isNotEmpty() && events.none { it.isSeen }) {
            find("nav.nothing-after", Severity.INFO, "Nobody sees anything after ${quoted(events.map { it.name })} of '${command.name}'.", events.first().places.first(), action.screen, action)
        }
        val missing = input.filter { it.origin == NavigationDatumOrigin.MISSING }.map { it.field.name }
        if (missing.isNotEmpty()) {
            find("nav.input-missing", Severity.WARNING, "'${command.name}' needs ${missing.joinToString(", ")}, which no screen shows before and nobody knows by heart.", missingAt(action, missing), action.screen, action)
        }
        return NavigationAction(
            action.id, action.screen.id, command.id, command.module, command.service, command.aggregate, command.name, labels[command] ?: command.name, Names.title(command.name), command.description, command.method != null, fieldsFrom(command), command.states,
            input, results, action.journeys.names(), action.sources.toList(), zdls.placeOf(command),
        )
    }

    /** Where some of the times of an action lead, by their [places]: the event models may not agree. */
    private class Reading(val action: Action, val destinations: List<Screen>, val places: List<NavigationPlace>)

    /** One when they agree. An event that a time does not say, or leads nowhere there, leads where it does in the others. */
    private fun readings(action: Action, outcomes: List<Outcome>): List<Reading> =
        action.times.map { (_, command) -> place(command.place) }.distinct()
            .groupBy { place -> outcomes.mapNotNull { it.toFrom[place] ?: it.to }.toSet() }
            .map { (destinations, places) -> Reading(action, destinations.toList(), places) }

    /** The screens of a page when none of them is where the event model goes; null when nothing is wrong or known. */
    private fun conflict(page: UiPage, reading: Reading): List<Screen>? =
        screensOf(page, reading.action.screen).takeIf { expected -> reading.destinations.isNotEmpty() && expected.isNotEmpty() && reading.destinations.none { it in expected } }

    /** spec:flows/navigation-map#nav-r6, nav-r17. [others] are the readings of the same command, this one too. */
    private fun compareWithUi(reading: Reading, others: List<Reading>) {
        val action = reading.action
        val page = UiPage.afterSuccess(action.command) ?: return
        val expected = conflict(page, reading) ?: return
        val areAlike = reading.destinations.any { it.title == expected.first().title }
        fun named(screen: Screen) = "'${screen.title}'" + if (areAlike) screen.views.joinToString(", ", " (", ")") { it.name } else ""
        val said = if (page.written == null) "by default, as it has no @ui(onSuccess)" else "@ui(onSuccess: \"${page.written}\")"
        val message = "After '${action.command.name}' the event model goes to ${reading.destinations.joinToString(", ", transform = ::named)}, and the ZDL to ${named(expected.first())} ($said)."
        val (fix, solution) = correction(reading, others)
        val zdl = zdls.placeOf(action.command)
        val finding = NavigationFinding(DESTINATION_CONFLICT, Severity.WARNING, "$message $solution", action.screen.id, action.id, null, reading.places.first(), zdl, fix)
        findings += finding
        if (zdl != null) conflicts += DestinationConflict(finding.ruleId, finding.severity, finding.message, zdl, finding.place, fix, reading.places)
    }

    /** What makes the ZDL go where the event model does, and what a person can do; without it, why (spec:flows/navigation-map#nav-r17). */
    private fun correction(reading: Reading, others: List<Reading>): Pair<NavigationFix?, String> {
        val command = reading.action.command
        val inModel = named(reading.places)
        val screen = reading.destinations.singleOrNull()
            ?: return null to "The ZDL cannot say it, as its events lead to different screens: see the event model at $inModel."
        val page = UiPage.towards(command, screen.views)?.takeIf { screen in screensOf(it, reading.action.screen) }
            ?: return null to "The ZDL cannot say it, as no page that is generated for ${command.service} is that screen: see the event model at $inModel."
        // the page may be on no screen of another person, who would be taken there all the same
        others.firstOrNull { other -> other.destinations.isNotEmpty() && other.destinations.none { it in screensOf(page, other.action.screen) } }?.let { other ->
            return null to "One page cannot be both: the event model goes there at $inModel, and to ${quoted(other.destinations.map { it.title })} at ${named(other.places)}."
        }
        val fix = zdls.fix(command, page.written!!)
        val how = if (fix == null) " by hand, as its @ui cannot be corrected here" else ""
        return fix to "Write onSuccess: \"${page.written}\" in the ZDL$how or, if the ZDL is right, change the event model at $inModel."
    }

    private fun named(places: List<NavigationPlace>): String = places.joinToString(", ") { "${Paths.name(it.file)}:${it.line}" }

    private fun screensOf(page: UiPage, from: Screen): List<Screen> {
        val own = inOrder().filter { it.actor == from.actor }
        val found = page.among(own.flatMap { it.views }.distinct())
        return own.filter { screen -> screen.views.any { it in found } }
    }

    /** spec:flows/navigation-map#nav-r7: what the person has seen before in the same file, and all that the screen shows in any. */
    private fun data(action: Action): List<NavigationDatum> {
        val command = action.command
        val seen = action.times.flatMap { seenAt(action, it) }
        return inputOf(command).map { field ->
            val shown = seen.map { it.has(field.name, command.method?.idOf) }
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

    /** What was seen at one of the [Action.times]: once for each timeline where it is, always with what the screen shows. */
    private fun seenAt(action: Action, time: Pair<Stretch, Command>): List<List<SeenBefore.Data>> {
        val onScreen = SeenBefore.Data(action.screen.views.map(::shownBy))
        return seenBefore.getValue(time.first.model)[time.second.id].orEmpty().map { listOf(it, onScreen) }
    }

    private fun List<SeenBefore.Data>.has(name: String, idOf: String?): Boolean? =
        map { it.has(name, idOf) }.let { if (true in it) true else if (null in it) null else false }

    private fun shownBy(view: Operation): SeenBefore.Shown? = if (view.isInZdl) view.shown else written[view]?.shown

    private fun inputOf(operation: Operation): List<NavigationField> = if (operation.method != null) zdls.inputOf(operation) else written[operation]?.toFields().orEmpty()

    private fun fieldsFrom(operation: Operation): NavigationFieldsFrom? =
        if (operation.isInZdl) NavigationFieldsFrom.ZDL else if (operation in written) NavigationFieldsFrom.MODEL else null

    /** The first place of the action where one of the data [missing] is not shown. */
    private fun missingAt(action: Action, missing: List<String>): NavigationPlace {
        val idOf = action.command.method?.idOf
        return place(action.times.first { time -> seenAt(action, time).any { seen -> missing.any { seen.has(it, idOf) == false } } }.second.place)
    }

    /** The order that the author wrote in a journey, where no action goes that way (spec:flows/navigation-map#nav-r4). */
    private fun joinJourneys() {
        val last = mutableMapOf<Pair<Journey, String?>, Screen>()
        stretches.forEach { stretch ->
            if (stretch.startsAgain) last.clear()
            stretch.blocks.filter { it.isPerson && !isAfterFailure(stretch.model, it) }.map { screen(it as Trigger) }.forEach { screen ->
                val before = last.put(stretch.journey to screen.actor, screen) ?: return@forEach
                if (before != screen && !leads(before, screen)) join(before.id, screen.id, NavigationEdgeKind.NEXT, stretch.journey.name)
            }
        }
    }

    /** An ending of its own, written after the one where all goes well: nobody goes on from that one to it (spec:flows/navigation-map#nav-r25). */
    private fun isAfterFailure(model: NavigationModel, screen: EventModelBlock): Boolean =
        model.before(screen).flatMap { if (it is View) model.before(it) else listOf(it) }.filterIsInstance<Event>()
            .any { event -> model.before(event).filterIsInstance<Command>().any { zdls.operation(model, it, it.context).isFailure(event.name) } }

    /** spec:flows/navigation-map#nav-r21 */
    private fun sequences(): List<NavigationSequence> {
        val steps = linkedMapOf<Pair<Journey, String?>, MutableList<String>>()
        fun step(journey: Journey, actor: String?, id: String) = steps.getOrPut(journey to actor) { mutableListOf() }.let { if (it.lastOrNull() != id) it += id }
        forEachBlock { at, block, _ ->
            val (model, journey) = at.stretch.model to at.stretch.journey
            when {
                block.isPerson -> screen(block as Trigger).let { step(journey, it.actor, it.id) }
                block is Command -> model.before(block).filter { it.isPerson }.map { screen(it as Trigger) }.distinct().forEach { step(journey, it.actor, "${it.id}/${zdls.operation(model, block, block.context).id}") }
                // the one of a screen that is written there is on it, and a response stays where its command is
                block is View && block !in named && !model.isForNobody(block) -> screensOf[block]?.let { own -> own.firstOrNull { journey in it.journeys } ?: own.first() }?.let { step(journey, it.actor, it.id) }
            }
        }
        return steps.map { (key, ids) -> NavigationSequence(key.first.name, key.first.file, key.second, ids) }
    }

    private fun leads(from: Screen, to: Screen): Boolean {
        val sources = setOf(from.id) + actions.values.filter { it.screen === from }.map { it.id }
        return edges.keys.any { (source, target, kind) -> source in sources && target == to.id && kind != NavigationEdgeKind.NEXT }
    }

    private fun findUnused(service: NavigationUnused) {
        val place = service.zdl ?: return
        val named = service.operations.joinToString(", ") { it.name }
        find("nav.not-in-a-journey", Severity.INFO, "No event model uses $named of ${service.service}, which has @ui.", place, unused = service.id)
    }

    private fun built(screen: Screen) = NavigationScreen(
        screen.id, screen.actor, screen.actorTitle, screen.title, screen.origin, screen.isEntry, screen.views.map { it.id },
        actions.values.filter { it.screen === screen }.map { it.id }, screen.journeys.names(), screen.sources.toList(),
    )

    private fun command(command: Operation, sources: Set<NavigationPlace>) = NavigationCommand(
        command.id, command.module, command.service, command.aggregate, command.name, Names.title(command.name), command.description, command.isInZdl, fieldsFrom(command), inputOf(command),
        actions.values.filter { it.command == command }.map { it.id }, sources.toList(), zdls.placeOf(command), zdls.diagramOf(command),
    )

    private fun built(view: Operation, sources: Set<NavigationPlace>): NavigationView {
        val output = if (view.isInZdl) zdls.outputOf(view) else inputOf(view)
        return NavigationView(
            view.id, view.module, view.service, view.name, labels[view] ?: listOfNotNull(view.aggregate ?: view.module, view.name).joinToString("."), Names.titleOfQuery(view.name), view.description, kindOf(view, output), fieldsFrom(view),
            view.type, zdls.inputOf(view), output, sources.toList(), zdls.placeOf(view), zdls.diagramOf(view),
        )
    }

    /** spec:flows/navigation-map#nav-r16: a list that is written as a field is a table inside a detail. */
    private fun kindOf(view: Operation, output: List<NavigationField>): NavigationViewKind? = when {
        view.isInZdl -> if (view.isList) NavigationViewKind.LIST else NavigationViewKind.DETAIL
        output.any { it.isList } -> NavigationViewKind.DETAIL
        Names.isList(view.name) -> NavigationViewKind.LIST
        else -> if (output.isEmpty()) null else NavigationViewKind.DETAIL
    }

    private val journeyOrder = stretches.map { it.journey }.distinct().withIndex().associate { (at, journey) -> journey to at }

    private fun Set<Journey>.names(): List<String> = sortedBy(journeyOrder::getValue).map { it.name }.distinct()

    private fun quoted(names: List<String>): String = names.joinToString(", ") { "'$it'" }

    private fun join(from: String, to: String, kind: NavigationEdgeKind, name: String? = null) {
        val names = edges.getOrPut(Triple(from, to, kind)) { linkedSetOf() }
        if (name != null) names += name
    }

    private fun find(ruleId: String, severity: Severity, message: String, place: NavigationPlace, screen: Screen? = null, action: Action? = null, unused: String? = null) {
        findings += NavigationFinding(ruleId, severity, message, screen?.id, action?.id, unused, place)
    }

    private companion object {
        const val DESTINATION_CONFLICT = "nav.destination-conflict"
    }
}

internal fun place(place: EventModelPlace) = NavigationPlace(place.sourceRef.file, place.sourceRef.line, place.sourceRef.column, place.endColumn)
