package io.zenwave360.language.eventmodeling.lint

import io.zenwave360.language.eventmodeling.model.EventModel
import io.zenwave360.language.eventmodeling.model.EventModelBlock
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Command
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Event
import io.zenwave360.language.eventmodeling.model.EventModelBlock.Trigger
import io.zenwave360.language.eventmodeling.model.EventModelBlock.View
import io.zenwave360.language.eventmodeling.model.EventModelPlace
import io.zenwave360.language.eventmodeling.model.ZdlReference
import io.zenwave360.language.zdl.ZdlMethod

/**
 * What the blocks of an event model are in the ZDLs, by the id of the block (spec:flows/event-modeling#em-r7). A block that is not
 * here is not in any, or it has an error, which goes to [error] as its rule, its message and its place.
 */
internal class ZdlBlocks(
    model: EventModel,
    references: Map<String, ZdlReference>,
    private val modules: Modules,
    private val error: (String, String, EventModelPlace) -> Unit = { _, _, _ -> },
) {
    class Method(val ref: CommandRef, val zdl: ZdlMethod)

    private val matches = mutableMapOf<String, ModuleMatch>()
    private val failedModules = mutableSetOf<Module>()
    private val missingModules = mutableListOf<List<String>>()

    /** Those of the commands and the views. */
    val methods: Map<String, Method>
    val events: Map<String, EventRef>

    init {
        val methods = mutableMapOf<String, Method>()
        val events = mutableMapOf<String, EventRef>()
        model.blocks.forEach { block ->
            val reference = references[block.id] ?: return@forEach
            when (block) {
                is Trigger -> Unit
                is Event -> event(reference, block.place)?.let { events[block.id] = it }
                is Command -> method(reference, "command", block.place)?.let { methods[block.id] = it }
                is View -> method(reference, "view", block.place)?.let { methods[block.id] = it }
            }
        }
        this.methods = methods
        this.events = events
    }

    private fun event(reference: ZdlReference, place: EventModelPlace): EventRef? {
        val found = module(reference.module, place) ?: return null
        if (found.zdl.hasEvent(reference.name)) return EventRef(found.module, reference.name)
        error("em.event-missing", "Event '${reference.name}' is not in ${reference.module}.", place)
        return null
    }

    /** The module called [name]; null when there is none to check, which is reported once per module, whatever its names. */
    private fun module(name: String, place: EventModelPlace): ModuleMatch.Found? {
        val match = matches.getOrPut(Modules.normalized(name)) {
            modules.find(name).also { if (it is ModuleMatch.Failed && isNew(it, name)) error(it.ruleId, it.message, place) }
        }
        return match as? ModuleMatch.Found
    }

    /** `Checkout` and `OrdersCheckout` are one module: the same ZDL or, when there is none, one name that ends in the other. */
    private fun isNew(failed: ModuleMatch.Failed, name: String): Boolean {
        if (failed.module != null) return failedModules.add(failed.module)
        if (failed.ruleId != "em.module-missing") return true
        val words = Modules.words(name)
        val isKnown = missingModules.any { it.takeLast(words.size) == words || words.takeLast(it.size) == it }
        missingModules += words
        return !isKnown
    }

    private fun method(reference: ZdlReference, kind: String, place: EventModelPlace): Method? {
        val found = module(reference.module, place) ?: return null
        val service = reference.service
        if (service != null && !found.zdl.hasService(service)) {
            error("em.service-missing", "Service '$service' is not in ${reference.module}.", place)
            return null
        }
        val named = found.zdl.methods(service, reference.name)
        val title = kind.replaceFirstChar { it.uppercase() }
        when {
            named.isEmpty() -> error("em.$kind-missing", "$title '${reference.name}' is not in ${if (service == null) "any service" else "service $service"} of ${reference.module}.", place)
            named.size > 1 -> error("em.name-ambiguous", "$title '${reference.name}' is in several services of ${reference.module}: ${named.joinToString(", ") { it.owner }}.", place)
        }
        return named.singleOrNull()?.let { Method(CommandRef(found.module, it.owner, it.name), it) }
    }
}
