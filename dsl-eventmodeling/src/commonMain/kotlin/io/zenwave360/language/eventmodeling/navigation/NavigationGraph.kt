package io.zenwave360.language.eventmodeling.navigation

import io.zenwave360.language.zfl.semantic.Severity

/**
 * The screens of a system, what each one shows, what a person can do there and where each result leads (spec:flows/navigation-map).
 * [toJson] writes it with these same names (spec:flows/navigation-map#nav-r9): a list is always there, what is not known is `null`,
 * and an enum is its name in lower case.
 *
 * The ids: `Citizen.MyBookings` a screen, `Citizen.?Module.Service.query` one without name, `Citizen.#Module.Service.query` the detail
 * of a list; `<screen>/<Module.Service.command>` an action; `Module.Service.query` a view; `Module.Service` one of [unused]. Without its service, what is in no ZDL. An
 * event model that names no actor gives a screen without it, `MyBookings`. `Module.Service.command` a command and `Module.Event` an event.
 */
data class NavigationGraph(
    val screens: List<NavigationScreen>,
    val sequences: List<NavigationSequence>,
    val actions: List<NavigationAction>,
    val views: List<NavigationView>,
    val commands: List<NavigationCommand>,
    val events: List<NavigationEvent>,
    val flows: List<NavigationFlow>,
    val edges: List<NavigationEdge>,
    val unused: List<NavigationUnused>,
    val findings: List<NavigationFinding>,
    val files: List<NavigationFile>,
)

/** Where something is in a file. Lines and columns are 1-based and [endColumn] is the one after the last. */
data class NavigationPlace(val file: String, val line: Int, val column: Int, val endColumn: Int)

/** Why there is a screen (spec:flows/navigation-map#nav-r2). */
enum class NavigationScreenOrigin {
    /** The event model names it. */
    MODEL,

    /** A view that a person sees and that no screen of that actor shows. */
    UNNAMED,

    /** The detail of a list, from the ZDL (spec:flows/navigation-map#nav-r5). */
    ZDL,
}

/**
 * [actor] is the part of the id before the dot, and [actorTitle] and [title] are for a person: `FacilityStaff`, `Facility staff`,
 * `My bookings`. [isEntry] when it opens a journey. [views] and [actions] are ids. [sources] are where the event models name it, or
 * where they have the view of one without name. One of the ZDL has none: its place is that of its view.
 */
data class NavigationScreen(
    val id: String,
    val actor: String?,
    val actorTitle: String?,
    val title: String,
    val origin: NavigationScreenOrigin,
    val isEntry: Boolean,
    val views: List<String>,
    val actions: List<String>,
    val journeys: List<String>,
    val sources: List<NavigationPlace>,
)

/**
 * What one person does in a journey, step by step as the author wrote it (spec:flows/navigation-map#nav-r21). [steps] are the ids of its
 * screens and actions, and the same one may be there again later. [name] is the heading of the journey, or the name of its [file].
 */
data class NavigationSequence(val name: String, val file: String, val actor: String?, val steps: List<String>)

/**
 * A command on a screen (spec:flows/navigation-map#nav-r3), the one of [NavigationGraph.commands] with the id [command]. [isInZdl] is false when it is in no ZDL, and then nobody knows its errors,
 * and its input is what the event model writes, as [fieldsFrom] says: null when nothing does. [label] is the command as the event model writes it, `Booking.bookSlot`. [aggregate] is the one it changes, null when no ZDL says it. [states] are the ones where it can be used, none when it is in any. [zdl] is where the ZDL has it.
 */
data class NavigationAction(
    val id: String,
    val screen: String,
    val command: String,
    val module: String?,
    val service: String?,
    val aggregate: String?,
    val name: String,
    val label: String,
    val title: String,
    val description: String?,
    val isInZdl: Boolean,
    val fieldsFrom: NavigationFieldsFrom?,
    val states: List<String>,
    val input: List<NavigationDatum>,
    val results: List<NavigationResult>,
    val journeys: List<String>,
    val sources: List<NavigationPlace>,
    val zdl: NavigationPlace?,
)

/** Where the fields of an action or a view are taken from: the ZDL when it is in one (spec:flows/navigation-map#nav-r15). */
enum class NavigationFieldsFrom { ZDL, MODEL }

/**
 * A field of what a command takes or a view returns. [type] is as in the ZDL, null for an `id`, and [values] are those of an enum.
 * [fields] are the columns of a list, those of its type, which have none of their own (spec:flows/navigation-map#nav-r16).
 */
data class NavigationField(
    val name: String,
    val title: String,
    val type: String?,
    val isList: Boolean,
    val required: Boolean,
    val values: List<String>,
    val description: String?,
    val fields: List<NavigationField> = emptyList(),
)

/** Where a datum comes from (spec:flows/navigation-map#nav-r7). */
enum class NavigationDatumOrigin { SHOWN, TYPED, MISSING }

/** In the JSON, a field with one more property: [origin], null when it is not known because a view before it is not. */
data class NavigationDatum(val field: NavigationField, val origin: NavigationDatumOrigin?)

enum class NavigationResultKind {
    EVENT,
    ERROR,

    /** What comes back from the command without an event. */
    VIEW,
}

/** How the screen after a result has its data (spec:flows/navigation-map#nav-r18). */
enum class NavigationArrival {
    /** The command returns them. */
    RESPONSE,

    /** A query loads them. */
    REDIRECT,
}

/**
 * An event or an error of a command, or a view that comes back from it (spec:flows/navigation-map#nav-r4, nav-r18). [to] is the screen it leads to, null when it leads to none. An
 * error [staysOnForm] when its `@ui` does not say a page; [page] is the one it says, which may be on no screen.
 * [arrival] is null for an error, and when nothing says it. An event that [isFailure] is what the ZDL publishes when the command does not end
 * well (spec:flows/navigation-map#nav-r25); it [staysOnForm] when it leads to no screen.
 */
data class NavigationResult(
    val kind: NavigationResultKind,
    val name: String,
    val title: String,
    val description: String?,
    val to: String?,
    val staysOnForm: Boolean,
    val page: String?,
    val arrival: NavigationArrival? = null,
    val isFailure: Boolean = kind == NavigationResultKind.ERROR,
)

enum class NavigationViewKind { LIST, DETAIL }

/**
 * A query, or the response of a command: the type [name] that it returns. It is a list when it returns an array, [type] is what it returns, [output] its fields and [input] what it asks for. In no ZDL
 * it has no [type] or [input], its [output] is what the event model writes, as [fieldsFrom] says, and it is a list by its name; without
 * any of those its [kind] is null (spec:flows/navigation-map#nav-r16). [diagram] is that of the query, in Mermaid; a response has none.
 */
data class NavigationView(
    val id: String,
    val module: String?,
    val service: String?,
    val name: String,
    /** As the event model writes it, `Booking.listMyBookings`. */
    val label: String,
    val title: String,
    val description: String?,
    val kind: NavigationViewKind?,
    val fieldsFrom: NavigationFieldsFrom?,
    val type: String?,
    val input: List<NavigationField>,
    val output: List<NavigationField>,
    val sources: List<NavigationPlace>,
    val zdl: NavigationPlace?,
    val diagram: String?,
)

/**
 * A command of the event models, whoever asks for it: a person, in the [actions] with those ids, or nobody, and then there are none
 * (spec:flows/navigation-map#nav-r20). [input] are its fields, taken as [fieldsFrom] says. [diagram] is the one of spec:dsl-kotlin/zdl-diagrams#zd-r1 in Mermaid, null when it is in no ZDL.
 */
data class NavigationCommand(
    val id: String,
    val module: String?,
    val service: String?,
    val aggregate: String?,
    val name: String,
    val title: String,
    val description: String?,
    val isInZdl: Boolean,
    val fieldsFrom: NavigationFieldsFrom?,
    val input: List<NavigationField>,
    val actions: List<String>,
    val sources: List<NavigationPlace>,
    val zdl: NavigationPlace?,
    val diagram: String?,
)

/**
 * An event of the event models (spec:flows/navigation-map#nav-r20). [fields] are taken as those of a view, and [reactions] are what the
 * ZDLs and the ZFLs do with it. It [isFailure] when every command that publishes it does so without ending well. [diagram] is the one of spec:dsl-kotlin/zdl-diagrams#zd-r2 in Mermaid, null when it is in no ZDL.
 */
data class NavigationEvent(
    val id: String,
    val module: String?,
    val name: String,
    val title: String,
    val description: String?,
    val isInZdl: Boolean,
    val fieldsFrom: NavigationFieldsFrom?,
    val fields: List<NavigationField>,
    val reactions: List<NavigationReaction>,
    val sources: List<NavigationPlace>,
    val zdl: NavigationPlace?,
    val diagram: String?,
    val isFailure: Boolean = false,
)

enum class NavigationReactionKind {
    /** A flow that starts with the event. */
    START,

    /** A `when` of a flow, which has other ways to start. */
    WHEN,

    /** A `timer` of a flow that the event arms. */
    TIMER,

    /** A command with a `@listener` of the event. */
    LISTENER,
}

/** What happens by an event, at [place]: [flow] is null for a listener, and [command], the one that runs, for a start. [module] is that of the listener. */
data class NavigationReaction(val kind: NavigationReactionKind, val flow: String?, val module: String?, val service: String?, val command: String?, val place: NavigationPlace)

enum class NavigationFlowKind {
    /** From a command to an event. */
    PUBLISHES,

    /** From a command to a view: its response, or a query that loads what it changed. */
    SHOWS,

    /** From an event to a view. */
    UPDATES,

    /** From an event to a command that nobody asks for. */
    TRIGGERS,
}

/** An arrow of the event models between commands, events and views, by their ids (spec:flows/navigation-map#nav-r20). The [kind] says what each one is. */
data class NavigationFlow(val from: String, val to: String, val kind: NavigationFlowKind)

enum class NavigationEdgeKind {
    /** From a screen to one of its actions. */
    ACTION,

    /** From an action to a screen, by the events or the views in `names`. */
    SUCCESS,

    /** From an action to a screen, by the errors in `names`. One that stays on the form has no edge. */
    FAILURE,

    /** From a screen with a list, or with a view that has one inside, to the one with its detail. `names` are the ids of those views. */
    OPEN,

    /** From a screen to the next one of a journey, without an action that leads to it. `names` are the journeys. */
    NEXT,
}

/** [from] and [to] are ids of screens and actions. There is one edge at most of a kind between two. */
data class NavigationEdge(val from: String, val to: String, val kind: NavigationEdgeKind, val names: List<String>)

/**
 * What no event model uses of a service with `@ui`, which is at [zdl]. Neither what runs by itself, which has no screen, nor the detail
 * of a list, which has one.
 */
data class NavigationUnused(val id: String, val module: String, val service: String, val description: String?, val operations: List<NavigationUnusedOperation>, val zdl: NavigationPlace?)

data class NavigationUnusedOperation(val name: String, val title: String, val description: String?, val isQuery: Boolean)

/** Puts [newText] in the place of a text, which is empty when nothing is taken out. Lines and columns are as in [NavigationPlace], and the end is the one after the last. */
data class NavigationEdit(val line: Int, val column: Int, val endLine: Int, val endColumn: Int, val newText: String)

/** What corrects a finding: [edits] of one [file], none over another. [title] is for a person, who decides whether to apply it. */
data class NavigationFix(val title: String, val file: String, val edits: List<NavigationEdit>)

/**
 * Something to look at in the map (spec:flows/navigation-map#nav-r8), about [screen], [action] or [unused], by their ids. The ones that
 * the ZDL can be corrected for have their place there in [zdl] too, and the [fix], or in the message why there is none.
 */
data class NavigationFinding(
    val ruleId: String,
    val severity: Severity,
    val message: String,
    val screen: String?,
    val action: String?,
    val unused: String?,
    val place: NavigationPlace,
    val zdl: NavigationPlace? = null,
    val fix: NavigationFix? = null,
)

/**
 * A command whose `@ui` goes to another screen than the event model, for the linter and the editor of the ZDL
 * (spec:flows/navigation-map#nav-r17). [place] is its name in the ZDL and [eventModels] all the places where the event models have it,
 * by file and line, with [eventModel] the first. Without a [fix] the message says why.
 */
data class DestinationConflict(
    val ruleId: String, val severity: Severity, val message: String, val place: NavigationPlace, val eventModel: NavigationPlace, val fix: NavigationFix?,
    val eventModels: List<NavigationPlace> = listOf(eventModel),
)

enum class NavigationFileState {
    READ,

    /** It has no module yet, so it takes part only when all are so. */
    SKETCH,

    /** It is no event model that can be read. */
    FAILED,
}

/** An event model of the folder. */
data class NavigationFile(val file: String, val state: NavigationFileState)
