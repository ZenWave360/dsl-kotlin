package io.zenwave360.language.eventmodeling.navigation

import io.zenwave360.language.eventmodeling.EventModeling
import io.zenwave360.language.eventmodeling.lint.ModuleMatch
import io.zenwave360.language.eventmodeling.lint.Modules
import io.zenwave360.language.eventmodeling.lint.Paths
import io.zenwave360.language.eventmodeling.lint.Reactions
import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.lint.ZflFile
import kotlin.jvm.JvmOverloads

/** An event model that the host has. */
data class EventModelFile(val path: String, val text: String)

/** A file that could not be read, or not whole: an event model, or a ZDL or a ZFL that the map uses. */
data class NavigationProblem(val file: String, val message: String)

data class NavigationReading(val graph: NavigationGraph, val problems: List<NavigationProblem>)

/** Makes the navigation map of a folder (spec:flows/navigation-map): the host finds and reads the files and shows the result. */
class NavigationMaps(private val modeling: EventModeling = EventModeling()) {

    /**
     * Whether the file at [path] is asked for in the map of [eventModelFile]: it is directly in the same folder and may be an event model
     * by its name (spec:flows/navigation-map#nav-r1). The host gives the text of all of them to [read], which leaves out
     * the files that turn out to be something else.
     */
    fun isInMap(path: String, eventModelFile: String): Boolean = folder(path) == folder(eventModelFile) && modeling.isEventModel(Paths.name(path))

    /**
     * The map of some event models, those of one folder or of a project. The paths of all the files are of the same kind, as in
     * [EventModeling.check]. With [only], the path of one of them, it has what that one says, and the others only tell where it leads
     * (spec:flows/navigation-map#nav-r22).
     */
    @JvmOverloads
    fun read(eventModels: List<EventModelFile>, zdls: List<ZdlFile>, zfls: List<ZflFile> = emptyList(), only: String? = null): NavigationReading =
        map(eventModels, zdls, zfls).first.let { reading -> if (only == null) reading else NavigationReading(reading.graph.only(Paths.key(only)), reading.problems) }

    /** The map, and its conflicts with the ZDLs. */
    private fun map(eventModels: List<EventModelFile>, zdls: List<ZdlFile>, zfls: List<ZflFile>): Pair<NavigationReading, List<DestinationConflict>> {
        val problems = mutableListOf<NavigationProblem>()
        val files = mutableListOf<NavigationFile>()
        val sorted = eventModels.sortedWith(compareBy({ Paths.key(it.path) }, { it.path })).distinctBy { Paths.key(it.path) }
        // in a fixed order too, so the map is the same whatever the order they are given in
        val modules = Modules(sorted.firstOrNull()?.path.orEmpty(), zdls.sortedBy { Paths.key(it.path) })
        val readings = sorted.mapNotNull { file ->
            val reading = modeling.read(file.path, file.text)
            reading.findings.firstOrNull { it.ruleId == "em.syntax" || it.ruleId == "em.format-unknown" }
                ?.let { problems += NavigationProblem(file.path, "Line ${it.sourceRef.line}: ${it.message}") }
            val model = reading.model
            if (model == null) {
                if (reading.findings.isNotEmpty()) files += NavigationFile(file.path, NavigationFileState.FAILED)
                return@mapNotNull null
            }
            files += NavigationFile(file.path, if (model.slices.isNotEmpty() && model.slices.all { it.isSketch }) NavigationFileState.SKETCH else NavigationFileState.READ)
            model to reading.references
        }
        // a first model without modules has its map, and an example beside real ones takes no part in theirs
        val areSketches = readings.all { (model, _) -> model.slices.all { it.isSketch } }
        val models = readings.map { (model, references) -> NavigationModel(model, references, modules, withSketches = areSketches) }
        val builder = NavigationBuilder(models, NavigationZdls(modules, models, Reactions(modules, zfls.sortedBy { Paths.key(it.path) })))
        val graph = builder.build(files)
        problems += brokenZdls(models, modules) + brokenZfls(graph, zfls)
        return NavigationReading(graph, problems) to builder.conflicts
    }

    /**
     * The commands that go to another screen in their ZDL than in some event models of one folder, by their place in the ZDLs. They are
     * the `nav.destination-conflict` of the map, which [read] gives too; those with the same fix are one. It takes the same as [read].
     */
    @JvmOverloads
    fun destinationConflicts(eventModels: List<EventModelFile>, zdls: List<ZdlFile>, zfls: List<ZflFile> = emptyList()): List<DestinationConflict> =
        map(eventModels, zdls, zfls).second.sortedWith(compareBy(BY_PLACE) { it.eventModel }).groupBy { it.place to (it.fix ?: it.message) }.values
            .map { same -> same.first().copy(eventModels = same.flatMap { it.eventModels }.distinct().sortedWith(BY_PLACE)) }
            .sortedWith(compareBy(BY_PLACE) { it.place })

    /** Those of the modules that the event models name, and the ones in a folder with them: the host may offer those of other systems. */
    private fun brokenZdls(models: List<NavigationModel>, modules: Modules): List<NavigationProblem> {
        val named = models.flatMap { model -> model.references.values.map { it.module } }.distinct().mapNotNull { name ->
            when (val match = modules.findLane(name)) {
                is ModuleMatch.Found -> match.module
                is ModuleMatch.Failed -> match.module
            }
        }
        val folders = named.mapNotNull { it.file?.path }.map(::folder).toSet()
        return modules.all.mapNotNull { it.file }.filter { folder(it.path) in folders }.sortedBy { Paths.key(it.path) }
            .mapNotNull { zdl -> zdl.syntaxError?.let { NavigationProblem(zdl.path, it) } }
    }

    /** Those that name a command or an event of the map: any other would add nothing to it if it were right. */
    private fun brokenZfls(graph: NavigationGraph, zfls: List<ZflFile>): List<NavigationProblem> {
        val names = (graph.commands.map { it.id } + graph.events.map { it.id }).map { it.substringAfterLast('.') }.toSet()
        return zfls.sortedBy { Paths.key(it.path) }.distinctBy { Paths.key(it.path) }.filter { it.mayNameAnyOf(names) }
            .mapNotNull { zfl -> zfl.syntaxError?.let { NavigationProblem(zfl.path, it) } }
    }

    private fun folder(path: String): String = Paths.key(path).substringBeforeLast('/', "")

    private companion object {
        val BY_PLACE = compareBy<NavigationPlace>({ Paths.key(it.file) }, { it.line }, { it.column })
    }
}
