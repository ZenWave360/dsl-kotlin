package io.zenwave360.language.zfl.walk

import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.explore.AfterAsyncCall
import io.zenwave360.language.zfl.explore.ExplorerFixtures.parse
import io.zenwave360.language.zfl.explore.Semantics
import io.zenwave360.language.zfl.explore.ZflFlowExplorer
import io.zenwave360.language.zfl.semantic.ZflFlow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The lifecycle walk and the explorer agree on what a flow can do (spec:dsl-kotlin/command-outcomes#co-r9, spec:dsl-kotlin/command-outcomes#co-r10,
 * spec:dsl-kotlin/flow-explorer#fx-r15): the ends it reaches and, in each, the states of its members. The flows here do one thing at a time, as the walk
 * does not interleave. The steps of a variant are given (spec:dsl-kotlin/state-machines#fv-r4): a walk where one of them finds its member in the wrong
 * state says so in a finding, where the explorer does not go that way, so those walks are left out.
 */
class ZflExplorerAndWalkTest {

    private fun ordersZdl(order: String) = """
        @aggregate @lifecycle(field: status, initial: $order)
        entity Order { orderId String required unique  status OrderStatus }
        enum OrderStatus { PLACED, CHECKED, CLOSED, LATE }
        input OrderInput { orderId String }
        service OrderService for (Order) {
            @transition(from: PLACED, to: CHECKED)
            check(OrderInput) Order
            @transition(from: CHECKED, to: CLOSED)
            close(OrderInput) Order
            @transition(from: CHECKED, to: LATE)
            late(OrderInput) Order
            first(OrderInput) Order
            outer(OrderInput) Order
        }
    """

    private fun stockZdl(initial: String, method: String) = """
        @aggregate @lifecycle(field: status, initial: $initial)
        entity Item { orderId String required unique  status ItemStatus }
        enum ItemStatus { HELD, WAITING, SOLD, LOST, GONE }
        input ItemInput { orderId String }
        output Denied { reason String }
        output Closed { reason String }
        output Sale { item Item denied Denied }
        event Sold { orderId String }
        event Missed { orderId String }
        service ItemService for (Item) {
            @transition(to: HELD) hold(ItemInput) Item
            @transition(to: GONE) lose(ItemInput) Item
            $method
            sell(ItemInput) Item | Denied | Closed withEvents Sold
        }
    """

    /** Go: [first], which emits Main or, when it is empty, nothing; and check on [event]. */
    private fun flow(lines: String, sell: String, first: String = "", event: String = "Go", item: String = "Item") = """
        systems {
            Orders { service OrderService { commands: check, close, late, first, outer } }
            Stock { service ItemService { commands: sell, hold, lose } }
        }
        flow F {
            view V by Order.orderId { Order $item.orderId }
            start Go { orderId String }
            rules { small "the order is small" }
            $first
            when $event do check { service Orders.OrderService
                $lines
            }
            ${if (sell.isEmpty()) "" else "do sell { service Stock.ItemService\n$sell\n}"}
            ${if ("emits Good" in lines) "when Good do close { service Orders.OrderService emits Finished }" else ""}
            ${if ("emits Bad" in lines) "when Bad do late { service Orders.OrderService emits Failed }" else ""}
            ${if ("call lose" in first) "${if ("call hold" in first) "do hold { service Stock.ItemService\nresponse Item }" else ""}\ndo lose { service Stock.ItemService\nresponse Item }" else ""}
            end { ${if ("emits Main" in first && event == "Go") "main: Main" else ""}
                ${if ("emits Done" in lines) "done: Done" else ""}
                ${if ("emits Good" in lines) "finished: Finished" else ""}
                ${if ("emits Bad" in lines) "failed: Failed" else ""}
            }
        }
    """

    private val rows = mapOf(
        "one row" to "@transition(from: HELD, to: SOLD)",
        "two targets" to "@transition(from: HELD, to: [SOLD, LOST])",
        "outcomes" to "@transition(from: HELD, to: [SOLD, LOST])\n@success(to: SOLD, events: Sold)\n@failure(to: LOST, error: Denied)",
        "chained rows" to "@transition(from: HELD, to: WAITING)\n@transition(from: WAITING, to: [SOLD, LOST])\n@success(to: SOLD, events: Sold)\n@failure(from: WAITING, to: LOST, error: Denied)",
    )

    private val rejections = listOf(
        "", "@failure(from: GONE)", "@failure(from: GONE, error: Denied)", "@failure(from: GONE, returns: Item)", "@failure(from: GONE, error: Denied)\n@failure(from: GONE, error: Closed)", "@failure(from: HELD, error: Closed)",
    )

    /** What sell does in the flow; none when the flow calls it by its qualified name. */
    private val sells = listOf("", "emits response Sold\nresponse Denied", "emits response Sold\nresponse Other", "response Item\nresponse Denied\nresponse Closed", "response Sold\nresponse Other", "on { Item: LOST } response Denied\nresponse Other", "on { Item: GONE } noop\nemits response Sold")

    private val calls = listOf(
        "CALL\nemits Done", "CALL\non Denied emits Bad\nemits Done", "CALL\non Sold emits Good\non Denied emits Bad\nemits Done", "CALL\non Denied noop\nemits Done",
        "CALL\non Item emits Good\non Denied emits Bad\nemits Done", "CALL\non Item emits Good\non Other emits Bad\nemits Done", "CALL returns Item\non Item emits Good\non { Item: none } emits Bad\nemits Done",
        "CALL returns Item\non { Item: SOLD } emits Good\non { Item: none } emits Bad\nemits Done", "CALL returns Item\non Denied emits Bad\non { Item: not SOLD } noop\nemits Done",
    )

    /** By end, the states of each member at rest; a `[]` member with no instance, empty in the explorer, is `none` as in the walk. */
    private fun ends(rests: List<Pair<String, Map<String, Collection<String>>>>): Map<String, Map<String, Set<String>>> =
        rests.groupBy({ it.first }, { it.second }).mapValues { (_, all) -> all.flatMap { it.entries }.groupBy({ it.key }, { it.value.ifEmpty { listOf("none") } }).mapValues { it.value.flatten().toSet() } }

    private fun Map<String, Map<String, Set<String>>>.text() = entries.sortedBy { it.key }.joinToString("; ") { (end, members) -> "$end ${members.mapValues { it.value.sorted() }}" }

    /** Whether every end and state of this is in [other]. */
    private fun Map<String, Map<String, Set<String>>>.within(other: Map<String, Map<String, Set<String>>>) =
        all { (end, members) -> members.all { (member, states) -> other[end]?.get(member).orEmpty().containsAll(states) } }

    private fun ZflWalk.given() = findings.any { it.check == ZflWalkCheck.COMMAND_IN_WRONG_STATE }

    private val flows = mutableMapOf<String, ZflFlow>()
    private val models = mutableMapOf<String, ZdlModel>()

    private var compared = 0
    /** Of them, the ones with some walk: a call whose command answers nothing has no path in the diagrams. */
    private var walked = 0

    /** What is not the same in the two, with [case]; null when they agree. */
    private fun difference(case: String, zfl: String, zdls: Map<String, String>, listener: String? = null): String? {
        val flow = flows.getOrPut(zfl) { parse(zfl) }
        val parsed = zdls.mapValues { (_, zdl) -> models.getOrPut(zdl) { ZdlParser().parseModel(zdl) } }
        val start = ZflFlowExplorer(enabled = emptySet()).explore(flow, parsed).starts.single()
        assertEquals(emptyList(), start.incomplete)
        val explorer = ends(start.atRest.flatMap { rest -> rest.ends.map { it to rest.memberStates } })
        val variants = ZflLifecycleWalker().walk(flow, parsed)!!.variants
        val walks = variants.flatMap { variant -> variant.walks.map { variant.endEvent!! to it } }
        val walker = ends(walks.map { it.first to it.second.atRest })
        val clean = ends(walks.filter { !it.second.given() }.map { it.first to it.second.atRest })
        compared++
        if (walks.isNotEmpty()) walked++
        if (listener != null) {
            val heard = start.atRest.flatMap { rest -> rest.ends.map { it to start.traceTo(rest.id).count { trace -> trace.step.command == listener } } }.toSet()
            // a second run of the listener finds its member already changed: that finding is no reason to leave the walk out
            val run = walks.filter { (_, walk) -> walk.findings.none { it.check == ZflWalkCheck.COMMAND_IN_WRONG_STATE && it.command != listener } }.map { (end, walk) -> end to walk.steps.count { it.command == listener } }.toSet()
            if (!heard.containsAll(run)) return "$case\n  explorer runs $listener: $heard\n  walk:     $run"
        }
        // the walk has only the ends a path of the diagrams leads to: a callee that does nothing may lead to one more
        val drawn = explorer.filterKeys { end -> variants.any { it.endEvent == end } }
        return if (clean.within(explorer) && drawn.within(walker)) null else "$case\n  explorer: ${explorer.text()}\n  walk:     ${walker.text()}, with no finding ${clean.text()}"
    }

    /** Every way to call sell, with each thing the ZDL may declare for it, where its row applies and where it does not. */
    private fun agree(kind: String, signature: String = "Item | Denied | Closed withEvents Sold") {
        val differ = mutableListOf<String>()
        rejections.forEach { rejection ->
            listOf("HELD", "GONE").forEach { initial ->
                sells.forEach { sell ->
                    // a call handles only what the command declares
                    calls.filter { call -> sell.isEmpty() || listOf("Sold", "Denied", "Item", "Other").all { "on $it" !in call || "response $it" in sell } }.forEach { call ->
                        val lines = call.replace("CALL", if (sell.isEmpty()) "call Stock.ItemService.sell" else "call sell")
                        difference(
                            "$kind, ${rejection.ifEmpty { "nothing declared" }}, from $initial\n  sell: $sell\n  check: $lines", flow(lines, sell),
                            mapOf("Orders" to ordersZdl("PLACED"), "Stock" to stockZdl(initial, "${rows.getValue(kind)}\n$rejection").replace("Item | Denied | Closed withEvents Sold", signature)),
                        )?.let { differ += it }
                    }
                }
            }
        }
        assertTrue(compared > 200)
        assertEquals("", differ.joinToString("\n", limit = 10), "${differ.size} of $compared")
    }

    @Test
    fun aCommandWithOneRowDoesTheSame() = agree("one row")

    @Test
    fun aCommandWithSeveralTargetsDoesTheSame() = agree("two targets")

    @Test
    fun aCommandWithOutcomesDoesTheSame() = agree("outcomes")

    @Test
    fun aCommandWhoseRowsChainDoesTheSame() = agree("chained rows")

    @Test
    fun aCommandThatReturnsAWrapperDoesTheSame() = agree("outcomes", "Sale | Closed withEvents Sold")

    /** A flow in the two forms of its call: sell declared, with every answer of its ZDL method, and called by its qualified name; the ends of each at rest. */
    private fun forms(case: String, stock: String, answers: List<String>, orders: String = ordersZdl("PLACED"), flowOf: (name: String, sell: String) -> String): String? {
        val zdls = mapOf("Orders" to orders, "Stock" to stock).mapValues { (_, zdl) -> models.getOrPut(zdl) { ZdlParser().parseModel(zdl) } }
        fun ends(zfl: String) = ends(ZflFlowExplorer(Semantics(afterAsyncCall = AfterAsyncCall.SAME_STEP), enabled = emptySet()).explore(flows.getOrPut(zfl) { parse(zfl) }, zdls).starts.single()
            .also { assertEquals(emptyList(), it.incomplete) }.atRest.flatMap { rest -> rest.ends.ifEmpty { listOf("none") }.map { it to rest.memberStates } }).text()
        compared++
        val declared = ends(flowOf("sell", answers.joinToString("\n") { "response $it" }))
        val qualified = ends(flowOf("Stock.ItemService.sell", ""))
        return if (declared == qualified) null else "$case\n  declared:  $declared\n  qualified: $qualified"
    }

    // spec:dsl-kotlin/zfl-language#zfl-x8: the declared command answers all that its ZDL method can. A rejection that `returns` a type is left out: it is answered
    // by the name of the type where the flow names it, and only the declared one does when no `on` handles it (spec:dsl-kotlin/command-outcomes#co-r10)
    private val named = rejections.filter { "returns" !in it }

    /** Every way to call sell, declared and qualified; [flowOf] makes the flow of its lines. */
    private fun bothForms(rows: Map<String, String>, signature: String, answers: List<String>, calls: List<String>, initials: List<String> = listOf("HELD", "GONE"), flowOf: (lines: String, sell: String) -> String) {
        val differ = rows.flatMap { (kind, row) ->
            named.flatMap { rejection ->
                val all = answers + listOf("Denied", "Closed").filter { it in rejection && it !in answers }
                initials.flatMap { initial ->
                    calls.mapNotNull { call ->
                        val stock = stockZdl(initial, "$row\n$rejection").replace("Item | Denied | Closed withEvents Sold", signature)
                        forms("$kind, $rejection, from $initial\n  $call", stock, all) { name, sell -> flowOf(call.replace("CALL", "call $name"), sell) }
                    }
                }
            }
        }
        assertTrue(compared >= 20)
        assertEquals("", differ.joinToString("\n", limit = 10), "${differ.size} of $compared")
    }

    private val union = "Item | Denied | Closed"
    private val typed = listOf("Item", "Denied", "Closed")
    private val typedCalls = calls.filter { "on Sold" !in it && "on Other" !in it }

    private val missing = "Item withEvents [Sold | Missed]"
    private val missed = mapOf(
        "failure events" to "@transition(from: HELD, to: [SOLD, LOST])\n@success(to: SOLD, events: Sold)\n@failure(to: LOST, events: Missed)",
        "failure events with no success" to "@transition(from: HELD, to: [SOLD, LOST])\n@failure(to: LOST, events: Missed)",
        "failure events of a chain" to "@transition(from: HELD, to: WAITING)\n@transition(from: WAITING, to: [SOLD, LOST])\n@success(to: SOLD, events: Sold)\n@failure(from: WAITING, to: LOST, events: Missed)",
        "an event of each state" to "@transition(from: [HELD, GONE], to: [SOLD, LOST])\n@success(from: HELD, to: SOLD, events: Sold)\n@success(from: GONE, to: LOST, events: Missed)",
        "a success and a failure of other states" to "@transition(from: [HELD, GONE], to: [SOLD, LOST])\n@success(from: GONE, to: SOLD, events: Sold)\n@failure(from: HELD, to: LOST, events: Missed)",
        "a failure event that changes nothing" to "@transition(from: HELD, to: SOLD)\n@success(to: SOLD, events: Sold)\n@failure(events: Missed)",
    )
    private val missedCalls = listOf(
        "CALL\nemits Done", "CALL\non Sold emits Good\nemits Done", "CALL\non Missed emits Bad\nemits Done", "CALL\non Sold emits Good\non Missed emits Bad\nemits Done",
        "CALL returns Item\non { Item: SOLD } emits Good\non { Item: LOST } emits Bad\nemits Done", "CALL returns Item\non Missed emits Bad\non { Item: SOLD } emits Good\nemits Done",
    )

    @Test
    fun aCommandTheFlowDeclaresDoesWhatItDoesCalledByItsQualifiedName() = bothForms(rows, union, typed, typedCalls) { lines, sell -> flow(lines, sell) }

    @Test
    fun aFailureEventIsTheSameInBothForms() = bothForms(missed, missing, listOf("Sold", "Missed"), missedCalls) { lines, sell -> flow(lines, sell) }

    @Test
    fun anAsyncCallIsTheSameInBothForms() {
        val async = listOf("async CALL\nemits Done")
        bothForms(rows + mapOf("only a failure" to "@transition(from: HELD, to: [SOLD, LOST])\n@failure(to: LOST, error: Denied)"), union, typed, async) { lines, sell -> flow(lines, sell) }
        bothForms(missed, missing, listOf("Sold", "Missed"), async) { lines, sell -> flow(lines, sell) }
    }

    /** The calls on a `[]` member: a condition asks for any instance. */
    private fun List<String>.many() = map { it.replace("Item: SOLD", "Item: any SOLD").replace("Item: LOST", "Item: any LOST").replace("Item: not SOLD", "Item: not any SOLD") }

    /** [bothForms] on an `Item[]` with one instance HELD and one GONE, and with two HELD. */
    private fun instances(rows: Map<String, String>, signature: String, answers: List<String>, calls: List<String>) {
        listOf("call hold\ncall lose", "call hold\ncall hold").forEach { created ->
            val first = "when Go do first { service Orders.OrderService\n$created\nemits Main }\ndo lose { service Stock.ItemService }\ndo hold { service Stock.ItemService }"
            fun flowOf(lines: String, sell: String) = flow(lines, sell, first = first.takeIf { "call lose" !in it } ?: first.substringBefore("\ndo lose"), event = "Main", item = "Item[]")
            bothForms(rows, signature, answers, calls.many() + "async CALL\nemits Done", listOf("HELD"), ::flowOf)
        }
    }

    // three tests, as one with all of them takes longer than the time a test has in node
    @Test
    fun theInstancesOfAMemberAreTheSameInBothForms() = instances(rows, union, typed, typedCalls)

    @Test
    fun theInstancesAFailureEventMovesAreTheSameInBothForms() = instances(missed, missing, listOf("Sold", "Missed"), missedCalls)

    @Test
    fun theInstancesOfFailuresThatShareANameAreTheSameInBothForms() = instances(shapes("error: Denied"), union, typed, typedCalls)

    /** Failures whose `from` no row leaves, that share an error, and with and without a `to`; [name] is what each answers with. */
    private fun shapes(name: String): Map<String, String> {
        val row = "@transition(from: HELD, to: [SOLD, LOST, WAITING])\n@success(to: SOLD, events: Sold)\n"
        return mapOf(
            "a failure from a state outside the row" to "@transition(from: HELD, to: SOLD)\n@success(to: SOLD, events: Sold)\n@failure(from: LOST, $name)",
            "a failure from the state the row leads to" to "@transition(from: HELD, to: SOLD)\n@success(to: SOLD, events: Sold)\n@failure(from: SOLD, $name)",
            "two failures of a name" to "$row@failure(to: LOST, $name)\n@failure(to: WAITING, $name)",
            "a failure with a to and one without" to "$row@failure(to: LOST, $name)\n@failure($name)",
            "two failures from two states" to "@transition(from: [HELD, GONE], to: [SOLD, LOST, WAITING])\n@success(to: SOLD, events: Sold)\n@failure(from: HELD, to: LOST, $name)\n@failure(from: GONE, to: WAITING, $name)",
        )
    }

    @Test
    fun theFailuresThatShareANameOrDoNotApplyAreTheSameInBothForms() {
        val async = "async CALL\nemits Done"
        bothForms(shapes("error: Denied"), union, typed, typedCalls + async) { lines, sell -> flow(lines, sell) }
        bothForms(shapes("events: Missed"), missing, listOf("Sold", "Missed"), missedCalls + async) { lines, sell -> flow(lines, sell) }
        // a bare `@failure(to: LOST)` is no shape here: see aFailureWithNoNameIsExploredOnlyInTheQualifiedForm
    }

    @Test
    fun theFailuresThatShareANameOrDoNotApplyDoTheSame() {
        listOf("" to "Stock.ItemService.sell", typed.joinToString("\n") { "response $it" } to "sell").forEach { (sell, name) ->
            agree(shapes("error: Denied").values.flatMap { row -> listOf("HELD", "GONE").flatMap { initial -> typedCalls.map { Triple("PLACED", stockZdl(initial, row), it.replace("CALL", "call $name")) } } }) { flow(it, sell) }
        }
    }

    /** outer relays what sell answers, and its own `@failure` has a `from` that leaves out the state its order is in. */
    private val relaying = ordersZdl("PLACED").replace("            outer(OrderInput) Order", "            @transition(from: CHECKED, to: CHECKED)\n@success(to: CHECKED)\n@failure(from: CLOSED, error: Failure)\nouter(OrderInput) Order | Failure").replace("service OrderService", "output Failure { reason String }\nservice OrderService")

    private fun relayed(name: String, sell: String, relay: String) =
        flow("call outer\non Order emits Good\non Failure emits Bad\nemits Done", sell, first = "do outer { service Orders.OrderService\ncall $name\n$relay }")

    @Test
    fun aRelayedFailureIsTheSameInBothFormsAndInTheWalk() {
        val relays = listOf("on Item response Order\non Denied response Failure", "on Item response Order\non Denied response Failure\non Closed response Failure", "on Denied response Failure\nresponse Order")
        val stocks = (shapes("error: Denied") + rows).mapValues { stockZdl("HELD", it.value).replace("Item | Denied | Closed withEvents Sold", union) }
        val declares = typed.joinToString("\n") { "response $it" }
        val differ = stocks.flatMap { (kind, stock) ->
            relays.flatMap { relay ->
                listOfNotNull(forms("$kind\n  $relay", stock, typed, relaying) { name, sell -> relayed(name, sell, relay) }) + listOf("Stock.ItemService.sell" to "", "sell" to declares).mapNotNull { (name, sell) ->
                    val zfl = relayed(name, sell, relay)
                    val explored = ZflFlowExplorer(enabled = emptySet()).explore(parse(zfl), listOf("Orders" to relaying, "Stock" to stock).associate { (system, zdl) -> system to ZdlParser().parseModel(zdl) }).starts.single()
                    // Closed has no `@failure`, so sell may always answer it; Denied too, unless its `from` leaves HELD out, also when another row leads to it: a call takes one
                    val fails = "Closed" in relay || "from: LOST" !in stock && "from: SOLD, error" !in stock && "from: WAITING, to: LOST" !in stock
                    assertEquals(fails, explored.atRest.any { "Failed" in it.ends }, "$kind $name\n  $relay")
                    difference("$kind $name\n  $relay", zfl, mapOf("Orders" to relaying, "Stock" to stock))
                }
            }
        }
        assertTrue(walked >= 40, "$walked of $compared have a walk")
        assertEquals("", differ.joinToString("\n", limit = 6), "${differ.size} of $compared")
    }

    @Test
    fun anInstanceOfAStateThatNoRowTakesToTheOneOfAFailureStays() {
        val row = "@transition(to: [SOLD, LOST])\n@transition(from: HELD, to: SOLD)\n@success(to: SOLD, events: Sold)\n@failure(to: LOST, error: Denied)"
        val zdls = mapOf("Orders" to ordersZdl("PLACED"), "Stock" to stockZdl("HELD", row)).mapValues { ZdlParser().parseModel(it.value) }
        listOf("" to "Stock.ItemService.sell", typed.joinToString("\n") { "response $it" } to "sell").forEach { (sell, name) ->
            val zfl = flow("call $name\non Denied emits Bad\nemits Done", sell, first = "when Go do first { service Orders.OrderService\ncall hold\nemits Main }\ndo hold { service Stock.ItemService\nresponse Item }", event = "Main", item = "Item[]")
            val explorer = ZflFlowExplorer(enabled = emptySet()).explore(parse(zfl), zdls).starts.single().atRest.filter { it.ends == listOf("Failed") }.map { it.memberStates.getValue("Item").sorted() }.toSet()
            assertEquals(setOf(listOf("HELD", "LOST")), explorer, name)
            val walk = ZflLifecycleWalker().walk(parse(zfl), zdls)!!.variants.filter { it.endEvent == "Failed" }.flatMap { variant -> variant.walks.map { it.atRest.getValue("Item").sorted() } }.toSet()
            assertEquals(setOf(listOf("HELD", "LOST")), walk, "walk of $name")
        }
    }

    private val creating = mapOf(
        "creates" to "@transition(to: [SOLD, LOST])\n@success(to: SOLD, events: Sold)\n@failure(to: LOST, error: Denied)",
        "creates or not" to "@transition(to: [SOLD, LOST])\n@success(to: SOLD, events: Sold)\n@failure(error: Denied)",
        "creates and leaves" to "@transition(to: SOLD)\n@transition(from: HELD, to: LOST)\n@success(to: SOLD, events: Sold)\n@failure(from: HELD, to: LOST, error: Denied)",
        "creates in a chain" to "@transition(to: WAITING)\n@transition(from: WAITING, to: [SOLD, LOST])\n@success(to: SOLD, events: Sold)\n@failure(from: WAITING, to: LOST, error: Denied)",
    )

    @Test
    fun aCommandThatCreatesAnInstanceIsTheSameInBothForms() {
        listOf("Item", "Item[]").forEach { item ->
            val lines = (if (item == "Item") typedCalls else typedCalls.many()) + "async CALL\nemits Done"
            bothForms(creating, union, typed, lines, listOf("HELD")) { call, sell -> flow(call, sell, item = item) }
            bothForms(creating.mapValues { it.value.replace("error: Denied", "events: Missed") }, missing, listOf("Sold", "Missed"), if (item == "Item") missedCalls else missedCalls.many(), listOf("HELD")) { call, sell -> flow(call, sell, item = item) }
        }
    }

    @Test
    fun aFailureEventAndACommandThatCreatesDoTheSame() {
        fun cases(rows: Collection<String>, signature: String, lines: List<String>) = rows.flatMap { row -> lines.map { Triple("PLACED", stockZdl("HELD", row).replace("Item | Denied | Closed withEvents Sold", signature), it) } }
        listOf("" to "Stock.ItemService.sell", "response Sold\nresponse Missed" to "sell").forEach { (sell, name) ->
            agree(cases(missed.values, missing, missedCalls.map { it.replace("CALL", "call $name") })) { flow(it, sell) }
            agree(cases(missed.values, missing, missedCalls.map { it.replace("CALL", "call $name") }).map { (order, stock, lines) -> Triple(order, stock.replace("initial: HELD", "initial: GONE"), lines) }) { flow(it, sell) }
            // one item HELD and one GONE
            agree(cases(missed.values, missing, missedCalls.many().map { it.replace("CALL", "call $name") })) {
                flow(it, sell, first = "when Go do first { service Orders.OrderService\ncall hold\ncall lose\nemits Main }", event = "Main", item = "Item[]")
            }
        }
        listOf("" to "Stock.ItemService.sell", typed.joinToString("\n") { "response $it" } to "sell").forEach { (sell, name) ->
            listOf("Item" to typedCalls, "Item[]" to typedCalls.many()).forEach { (item, lines) -> agree(cases(creating.values, union, lines.map { it.replace("CALL", "call $name") })) { flow(it, sell, item = item) } }
        }
    }

    private val someRows = rows.filterKeys { it == "one row" || it == "chained rows" }.values
    private val someRejections = listOf("", "@failure(from: GONE)", "@failure(from: GONE, error: Denied)")

    private fun agree(cases: List<Triple<String, String, String>>, flowOf: (String) -> String) {
        val differ = cases.mapNotNull { (order, stock, lines) -> difference("Order $order\n$stock\n${flowOf(lines)}", flowOf(lines), mapOf("Orders" to ordersZdl(order), "Stock" to stock)) }
        assertTrue(compared >= 12)
        assertTrue(walked >= compared / 2, "$walked of $compared have a walk")
        assertEquals("", differ.joinToString("\n", limit = 6), "${differ.size} of $compared")
    }

    private fun cases(lines: List<String>, orders: List<String> = listOf("PLACED"), initials: List<String> = listOf("HELD", "GONE")) =
        orders.flatMap { order -> initials.flatMap { initial -> someRows.flatMap { row -> someRejections.flatMap { rejection -> lines.map { Triple(order, stockZdl(initial, "$row\n$rejection"), it) } } } } }

    private val answers = "CALL\non Sold emits Good\non Denied emits Bad\nemits Done"
    private val reads = "CALL returns Item\non { Item: SOLD } emits Good\non { Item: none } emits Bad\nemits Done"

    private fun pending(sell: String, name: String) =
        agree(cases(listOf(answers, reads, calls[3]).map { it.replace("CALL", "call $name") }, orders = listOf("PLACED", "CLOSED"))) { lines -> flow(lines, sell, first = "when Go do first { service Orders.OrderService emits Main }") }

    @Test
    fun aPolicyTheVariantDoesNotFollowDoesTheSame() {
        // first and check both follow Go; an order that is CLOSED is one that check does not leave: it does nothing and neither does what it calls
        pending(sells[1], "sell")
    }

    @Test
    fun aPolicyThatCallsAnotherSystemDoesTheSame() = pending("", "Stock.ItemService.sell")

    @Test
    fun aCallOfACallAndARuleDoTheSame() {
        val outer = "do outer { service Orders.OrderService\ncall sell\non Denied noop\nemits response Sold }"
        agree(cases(listOf("call outer\non Sold emits Good\nemits Done", "on rules(small) call outer\nemits Done", "call outer\non { Item: SOLD } emits Good\non rules(small) noop\nemits Done"))) { lines -> flow(lines, sells[1], first = outer) }
    }

    /** Go: check, with [lines]; it may call outer, of the bounded context of [outer]; late listens to the event of sell. */
    private fun listening(lines: String, outer: Pair<String, String>) = """
        systems {
            Orders { service OrderService { commands: check, late, outer } }
            Stock { service ItemService { commands: sell, outer } }
        }
        flow F {
            view V by Order.orderId { Order Item.orderId }
            start Go { orderId String }
            rules { small "the order is small" }
            when Go do check { service Orders.OrderService
                $lines
            }
            ${if ("call outer" in lines) "do outer { service ${outer.first}\n${outer.second}\n}" else ""}
            do sell { service Stock.ItemService emits Sold }
            when Sold do late { service Orders.OrderService emits Failed }
            end { ${if ("emits Done" in lines) "done: Done" else ""}
                ${if ("emits Good" in lines) "good: Good" else ""}
                failed: Failed
            }
        }
    """

    @Test
    fun aCommandThatEndsInACallDoesTheSame() {
        // with nothing after the call, a noop on a condition, or one on a rule: the command emits nothing itself
        val endings = listOf("", "on { Item: SOLD } noop", "on { Item: not SOLD } noop", "on { Order: PLACED } noop", "on { Order: not PLACED } noop", "on rules(small) noop").map { "call sell\n$it" }
        val differ = mutableListOf<String>()
        // from HELD, which sell leaves: the steps of a variant are given, so what listens to a sell that does nothing runs in the walk
        fun compare(lines: String, outer: Pair<String, String>) {
            // where the first of two rows is not the one of Sold, sell does nothing in HELD: here it is
            someRows.map { it.replace("@success(to: SOLD, events: Sold)\n@failure(from: WAITING", "@success(to: WAITING, events: Sold)\n@failure(from: WAITING") }.forEach { row ->
                someRejections.forEach { rejection ->
                    val stock = stockZdl("HELD", "$row\n$rejection").replace("sell(ItemInput) Item | Denied | Closed withEvents Sold", "sell(ItemInput) Item withEvents Sold")
                    val zfl = listening(lines, outer)
                    difference("$row $rejection$zfl", zfl, mapOf("Orders" to ordersZdl("PLACED"), "Stock" to stock), listener = "late")?.let { differ += it }
                }
            }
        }
        endings.forEach { ending ->
            compare(ending, "" to "")
            listOf("Orders.OrderService", "Stock.ItemService").forEach { service ->
                listOf("call outer\nemits Done", "call outer").forEach { compare(it, service to ending) }
                // outer declares Sold, and answers it with what sell emits
                compare("call outer\non Sold emits Good\nemits Done", service to "on { Item: LOST } response Sold\n$ending")
            }
        }
        assertTrue(compared >= 250)
        assertEquals("", differ.joinToString("\n", limit = 4), "${differ.size} of $compared")
    }

    @Test
    fun theInstancesOfAMemberDoTheSame() {
        // one item HELD and one GONE, two of a state, or one
        listOf("call hold\ncall lose", "call lose\ncall lose", "call lose\ncall hold\ncall hold", "call lose").forEach { created ->
            agree(cases(listOf(answers, reads.replace("Item: SOLD", "Item: any SOLD"), "CALL\non { Item: any GONE } noop\nemits Done").map { it.replace("CALL", "call sell") }, initials = listOf("HELD"))) { lines ->
                flow(lines, sells[1], first = "when Go do first { service Orders.OrderService\n$created\nemits Main }", event = "Main", item = "Item[]")
            }
        }
    }
}
