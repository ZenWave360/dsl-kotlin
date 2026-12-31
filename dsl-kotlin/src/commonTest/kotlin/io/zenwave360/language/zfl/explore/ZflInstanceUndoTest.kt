package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.explore.ExplorerFixtures.parse
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * spec:dsl-kotlin/flow-explorer#fx-r16, spec:dsl-kotlin/flow-explorer#fx-s13: what a `noop` undoes of a `[]` member are the instances its command
 * created or changed, not others that have the same state by then; and what a command that does nothing undoes.
 */
class ZflInstanceUndoTest {

    private fun zdl(box: String = "FREE") = """
        @aggregate @lifecycle(field: status, initial: NEW)
        entity Item { orderId String required unique  status ItemStatus }
        enum ItemStatus { NEW, SENT }
        @aggregate @lifecycle(field: status, initial: FREE)
        entity Shelf { orderId String required unique  status ShelfStatus }
        enum ShelfStatus { FREE, WAITING, USED }
        @aggregate @lifecycle(field: status, initial: $box)
        entity Box { orderId String required unique  status BoxStatus }
        enum BoxStatus { FREE, WAITING, USED }
        input Input { orderId String }
        service ItemService for (Item) {
            @transition(to: NEW)
            add(Input) Item
            @transition(from: NEW, to: SENT)
            send(Input) Item
            @transition(from: SENT, to: NEW)
            back(Input) Item
        }
        service ShelfService for (Shelf) {
            @transition(from: FREE, to: WAITING)
            @transition(from: WAITING, to: USED)
            slow(Input) Shelf
            @transition(from: FREE, to: USED)
            use(Input) Shelf
        }
        service BoxService for (Box) {
            @transition(from: FREE, to: WAITING)
            @transition(from: WAITING, to: USED)
            wait(Input) Box
            @transition(from: USED, to: FREE)
            pack(Input) Box
        }
    """

    /** With `rowChaining=steps`, the way a command stops in the middle here: its rows run in steps of their own (spec:dsl-kotlin/flow-explorer#fx-g9). */
    private fun explore(blocks: String, many: Boolean = true, box: String = "FREE", semantics: Semantics = Semantics()): ZflStartExploration {
        val zfl = """
            systems { Shop { service ItemService service ShelfService service BoxService } }
            flow F {
                view V by Shelf.orderId { Shelf Box.orderId Item${if (many) "[]" else ""}.orderId }
                start Go { orderId String }
                $blocks
                do add { service Shop.ItemService emits Added }
                do send { service Shop.ItemService emits Sent }
                do back { service Shop.ItemService emits Back }
                do slow { service Shop.ShelfService emits Slowed }
                do use { service Shop.ShelfService emits Used }
                do wait { service Shop.BoxService emits Waited }
                end { done: Added, Sent, Back, Slowed, Used, Waited${if ("emits Done" in blocks) ", Done" else ""} }
            }
        """
        val start = ZflFlowExplorer(semantics.copy(rowChaining = RowChaining.STEPS), enabled = emptySet()).explore(parse(zfl), mapOf("Shop" to ZdlParser().parseModel(zdl(box)))).starts.single()
        assertEquals(emptyList(), start.incomplete)
        ZflStateGraphJsonTest.assertDistinct(start)
        return start
    }

    private fun on(command: String, vararg lines: String) = "when Go do $command {\nservice Shop.${if (command == "pack") "Box" else "Item"}Service\n${lines.joinToString("\n")}\n}\n"

    private fun ZflStartExploration.items() = atRest.map { it.memberStates.getValue("Item") }.toSet()

    @Test
    fun aNoopLeavesTheInstanceThatReplacedTheOneItsCommandCreated() {
        // go creates an item; before its noop, replace sends that one and creates another, NEW as the first was
        val start = explore(on("go", "call add", "call slow", "noop") + on("replace", "call send", "call add"))
        val replaced = listOf("NEW", "SENT")
        assertTrue(replaced in start.items(), "${start.items()}")
        // replace before go or after it: go leaves nothing
        assertEquals(setOf(replaced, listOf("NEW")), start.items())
        // while go may undo it, the state says which one it is (spec:dsl-kotlin/flow-explorer#fx-r17)
        val waiting = start.states.filter { it.memberStates["Item"] == replaced && it.chosen.isNotEmpty() }.flatMap { it.chosen.single().changes }.filter { "Item" in it }
        assertEquals(setOf("add: Item none→NEW #2"), waiting.toSet())
    }

    @Test
    fun aNoopSetsBackTheInstanceItsCommandChangedAndNoOther() {
        // seed, go: send, slow, noop; between them more brings that item back, adds one and sends both
        val blocks = "when Go do seed { service Shop.ItemService call add emits Seeded }\n" + on("go", "call send", "call slow", "noop").replace("Go", "Seeded") + on("more", "call add").replace("Go", "Seeded")
        // more adds before go sends (both go back), between, or after
        assertEquals(setOf(listOf("NEW", "NEW")), explore(blocks).items())
    }

    @Test
    fun instancesNobodyMayUndoAreToldApartByTheirStateOnly() {
        // without a noop to come no continuation follows an instance: the same lines give as many states as with one instance less to follow
        val start = explore(on("go", "call add", "call slow") + on("replace", "call send", "call add"))
        fun text(state: ZflExploredState) = listOf(state.memberStates, state.pending, state.ends, state.chosen.map { it.copy(changes = emptyList()) })
        assertEquals(start.states.size, start.states.map(::text).toSet().size)
        assertTrue(start.states.none { state -> state.chosen.any { it.changes.isNotEmpty() } })
        // and at rest there is one state per content, whatever a noop undid on the way
        val undone = explore(on("go", "call add", "call slow", "noop") + on("late", "call add", "call wait", "noop") + on("replace", "call send", "call add"))
        assertEquals(undone.atRest.size, undone.atRest.map(::text).toSet().size)
    }

    @Test
    fun twoRunsOfOneCommandUndoEachItsOwnInstance() {
        // at least once: go runs twice, and the two may wait at the same line, each with its item
        val start = explore(on("go", "call add", "call wait", "noop") + on("more", "call add"), semantics = Semantics(delivery = Delivery.AT_LEAST_ONCE))
        assertEquals(setOf(listOf("NEW", "NEW")), start.items())
    }

    /**
     * spec:dsl-kotlin/flow-explorer#fx-g2 by its switch, spec:dsl-kotlin/flow-explorer#fx-s6: outside its `from` a command is "`silent`: no state change, no
     * event"; and spec:dsl-kotlin/flow-explorer#fx-r16: "calls to its own bounded context included (one transaction)".
     */
    @Test
    fun aCommandOutsideItsFromDoesNothingAndNeitherDoItsCallsOfThatStep() {
        // pack leaves only USED and the box is FREE; its condition is evaluated after the call, so the call ran first
        fun packed(box: String) = explore(on("pack", "call use", "on { Shelf: FREE } emits Done", "emits Done"), many = false, box = box)
        val silent = packed("FREE")
        assertEquals(setOf("FREE" to "FREE"), silent.atRest.map { it.members["Shelf"] to it.members["Box"] }.toSet())
        assertEquals(emptyList(), silent.steps.flatMap { it.emits })
        // where a row applies, both happen
        val done = packed("USED")
        assertEquals(setOf("USED" to "FREE"), done.atRest.map { it.members["Shelf"] to it.members["Box"] }.toSet())
        assertEquals(setOf("Used", "Done"), done.steps.flatMap { it.emits }.toSet())
    }

    // ---- over random lines, against a model where each instance is an object

    /** An item: its state, and what each of the commands that end in a `noop` did to it, from null when it created it. */
    private data class Item(val state: String, val did: Map<String, List<Pair<String?, String>>> = emptyMap())

    private fun apply(line: String, by: String?, items: List<Item>): List<Item> {
        fun move(from: String, to: String) = items.map { if (it.state != from) it else Item(to, if (by == null) it.did else it.did + (by to it.did[by].orEmpty() + (from to to))) }
        return when (line) {
            "call add" -> items + Item("NEW", if (by == null) emptyMap() else mapOf(by to listOf(null to "NEW")))
            "call send" -> move("NEW", "SENT")
            "call back" -> move("SENT", "NEW")
            else -> error(line)
        }
    }

    private fun undo(by: String, items: List<Item>): List<Item> = items.mapNotNull { item ->
        val state = item.did[by].orEmpty().foldRight(item.state as String?) { (from, to), now -> if (now == to) from else now }
        state?.let { Item(it, item.did - by) }
    }

    @Test
    fun whateverReplacesAnInstanceANoopUndoesItsOwn() {
        val random = Random(20261222)
        val calls = listOf("call add", "call add", "call send", "call back")
        fun lines(from: Int, until: Int) = List(random.nextInt(from, until)) { calls.random(random) }
        var replaced = 0
        repeat(40) { round ->
            // go and late wait each on a member of its own, between the lines before and the ones after, and end in a noop
            val ends = listOf("go" to "slow", "late" to "wait").take(random.nextInt(1, 3)).associate { (command, pause) -> command to Triple(lines(1, 3), pause, lines(0, 3)) }
            val others = listOf("one", "two").take(random.nextInt(1, 3)).associateWith { lines(1, 4) }
            val blocks = ends.map { (command, it) -> on(command, *(it.first + "call ${it.second}" + it.third + "noop").toTypedArray()) } + others.map { (command, lines) -> on(command, *lines.toTypedArray()) }
            val start = explore(blocks.joinToString(""))
            val states = start.states.associateBy { it.id }
            val steps = start.steps.groupBy { it.from }
            val seen = mutableSetOf("s0" to emptyList<Item>())
            val queue = ArrayDeque(seen)
            while (queue.isNotEmpty()) {
                val (at, items) = queue.removeFirst()
                steps[at].orEmpty().forEach { step ->
                    val command = step.command!!
                    val ending = ends.entries.firstOrNull { it.value.second == command }
                    val left = when {
                        ending != null -> {
                            val before = ending.value.third.fold(items) { now, line -> apply(line, ending.key, now) }
                            undo(ending.key, before).also { after ->
                                // what an undo by value would leave
                                val byValue = before.map { it.state }.toMutableList().also { all -> before.mapNotNull { it.did[ending.key] }.forEach { did -> if (all.remove(did.last().second)) did.first().first?.let(all::add) } }
                                if (byValue.sorted() != after.map { it.state }.sorted()) replaced++
                            }
                        }
                        command in ends -> ends.getValue(command).first.fold(items) { now, line -> apply(line, command, now) }
                        else -> others.getValue(command).fold(items) { now, line -> apply(line, null, now) }
                    }.sortedBy { it.toString() }
                    assertEquals(left.map { it.state }.sorted(), states.getValue(step.to).memberStates.getValue("Item"), "round $round, $command from $at to ${step.to}\n${blocks.joinToString("")}")
                    if (seen.add(step.to to left)) queue += step.to to left
                }
            }
        }
        assertTrue(replaced > 20, "only $replaced")
    }
}
