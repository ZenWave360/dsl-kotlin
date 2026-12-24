package io.zenwave360.language.zfl.explore

import io.zenwave360.language.readTestFile
import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.lint.ZflLinter
import io.zenwave360.language.zfl.lint.ZflZdlLinter
import io.zenwave360.language.zfl.semantic.Severity
import io.zenwave360.language.zfl.walk.ZflLifecycleWalker
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * spec:dsl-kotlin/zfl-language#zfl-x8: what an answer of a call means is read from the ZDL method, the same for a command the flow
 * declares and for a qualified one, in the explorer, the walk and the linter. Fixtures: `src/commonTest/resources/explore/answers`.
 */
class ZflCallAnswersTest {

    private fun text(file: String) = readTestFile("explore/answers/$file").replace("\r\n", "\n")
    private val ordersZdl = text("orders.zdl")
    private val stockZdl = text("stock.zdl")
    private val method = "reserve(ReserveInput) Reserved | Unavailable"
    private val row = "@transition(to: RESERVED)\n    $method"

    private fun zdls(stock: String? = stockZdl): Map<String, ZdlModel> =
        mapOf("Orders" to ordersZdl, "Inventory" to stock).mapNotNull { (name, zdl) -> zdl?.let { name to ZdlParser().parseModel(it) } }.toMap()

    /** The two forms of one flow: [answers] are the responses of the declared command, [lines] what follows the call. */
    private fun forms(lines: String, answers: List<String>, returns: String = "") = mapOf(
        "qualified" to text("qualified.zfl"), "declared" to text("declared.zfl"),
    ).mapValues { (_, zfl) ->
        zfl.replace(Regex("""\n\s*on Unavailable emits OrderRefused"""), "").replace("on Reserved emits OrderPlaced", lines)
            .replace(Regex("""(call [\w.]+)"""), "$1 $returns").let { if ("OrderRefused" in lines) it else it.replace(Regex("""refused: .*"""), "") }
            .replace(Regex("""response Reserved\s+response Unavailable"""), answers.joinToString("\n") { "response $it" })
    }

    private class Found(val states: Int, val steps: Int, val rests: Set<String>, val findings: List<String>)

    private fun explore(zfl: String, zdls: Map<String, ZdlModel> = zdls(), semantics: Semantics = Semantics()): Found {
        val start = ZflFlowExplorer(semantics, enabled = setOf("E1", "E3", "E5", "E8")).explore(ExplorerFixtures.parse(zfl), zdls).starts.single()
        assertEquals(emptyList(), start.incomplete)
        // a declared command draws a node for each response, so two answers that do the same are two steps there and one in the qualified form
        val steps = start.steps.map { it.copy(flowNodes = emptyList(), flowEdges = emptyList(), chosen = null) }.distinct().size
        return Found(start.states.size, steps, start.atRest.map { "${it.ends} ${it.members}" }.toSet(), start.findings.map { it.check })
    }

    /** What each variant leaves at rest in the walk, by the event it ends with. */
    private fun walk(zfl: String, zdls: Map<String, ZdlModel> = zdls()): Set<String> =
        ZflLifecycleWalker().walk(ExplorerFixtures.parse(zfl), zdls)!!.variants.flatMap { variant ->
            variant.walks.flatMap { walk -> walk.atRest.getValue("Stock").map { "[${variant.endEvent}] {Order=${walk.atRest.getValue("Order").single()}, Stock=$it}" } }
        }.toSet()

    private fun walkFindings(zfl: String, zdls: Map<String, ZdlModel> = zdls()) =
        ZflLifecycleWalker().walk(ExplorerFixtures.parse(zfl), zdls)!!.variants.flatMap { it.findings }.map { it.message }

    private fun warnings(zfl: String, zdls: Map<String, ZdlModel> = zdls()): List<String> =
        ZflZdlLinter().lint(ZflLinter().lint(zfl, "flow.zfl").model, zdls).filter { it.severity == Severity.WARNING && "cannot answer" in it.message }.map { "${it.sourceRef?.line}: ${it.message}" }

    private val placed = "[OrderPlaced] {Order=CREATED, Stock=RESERVED}"
    private val refused = "[OrderRefused] {Order=none, Stock=none}"
    /** Nobody answers a success: the stock is reserved and nothing follows. */
    private val stuck = "[] {Order=CREATED, Stock=RESERVED}"

    /** Both forms have the paths [rests] in the explorer, and the ones of them that end in the walk. */
    private fun same(rests: Set<String>, forms: Map<String, String>, stock: String = stockZdl, findings: List<String> = emptyList(), drawn: Set<String> = forms.keys, sameSteps: Boolean = true) {
        val found = forms.mapValues { (_, zfl) -> explore(zfl, zdls(stock)) }
        found.forEach { (form, explored) ->
            assertEquals(rests, explored.rests, form)
            assertEquals(findings, explored.findings, form)
        }
        if (sameSteps) assertEquals(1, found.values.map { it.states to it.steps }.toSet().size, "${found.mapValues { it.value.states to it.value.steps }}")
        forms.forEach { (form, zfl) -> assertEquals(rests.filter { !it.startsWith("[]") }.toSet(), walk(zfl, zdls(stock)), "walk of $form") }
        if (rests.none { it.startsWith("[]") }) return
        // the walk has no variant for a path with no end: with one more line, where the command goes on, each of them ends there
        val ended = rests.map { it.replace("[]", "[OrderWaiting]") }.toSet()
        forms.forEach { (form, zfl) ->
            val on = zfl.replace(Regex("""(when Place do place \{[^}]*)\}"""), "$1 emits OrderWaiting\n }").replace("end {", "end {\n waiting: OrderWaiting")
            assertEquals(ended, explore(on, zdls(stock)).rests, "$form that goes on")
            if (form in drawn) assertEquals(ended, walk(on, zdls(stock)), "walk of $form that goes on")
        }
    }

    @Test
    fun aSuccessOfAQualifiedCallTakesTheRow() {
        val explored = explore(text("qualified.zfl"))
        assertEquals(setOf(placed, refused), explored.rests)
        assertEquals(emptyList(), explored.findings)
    }

    @Test
    fun aFailureOfADeclaredCommandChangesNoState() {
        val explored = explore(text("declared.zfl"))
        assertEquals(setOf(placed, refused), explored.rests)
        assertEquals(emptyList(), explored.findings)
    }

    @Test
    fun theWalkOfAQualifiedCallTakesTheRowOnASuccess() {
        assertEquals(setOf(placed, refused), walk(text("qualified.zfl")))
        assertEquals(emptyList(), walkFindings(text("qualified.zfl")))
    }

    @Test
    fun theWalkOfADeclaredCommandChangesNoStateOnAFailure() {
        assertEquals(setOf(placed, refused), walk(text("declared.zfl")))
        assertEquals(emptyList(), walkFindings(text("declared.zfl")))
    }

    @Test
    fun bothFormsOfACallHaveTheSamePaths() {
        val forms = mapOf("qualified" to text("qualified.zfl"), "declared" to text("declared.zfl"))
        same(setOf(placed, refused), forms)
        forms.values.forEach { assertEquals(emptyList(), warnings(it)) }
    }

    @Test
    fun aNameTheMethodCannotAnswerIsNotExploredAndTheSuccessIsLeftUnanswered() {
        val typo = explore(text("typo.zfl"))
        assertEquals(1, typo.findings.count { it == "E1" }, "${typo.findings}")
        val declared = text("declared.zfl").replace("Reserved emits", "Typo emits").replace("response Reserved", "response Typo")
        // the diagrams draw no variant of the declared form where the call is not answered, so the walk has none for the success nobody hears
        same(setOf(stuck, refused), mapOf("qualified" to text("typo.zfl"), "declared" to declared), findings = listOf("E1"), drawn = setOf("qualified"))
        val goesOn = declared.replace(Regex("""(when Place do place \{[^}]*)\}"""), "$1 emits OrderWaiting\n }").replace("end {", "end {\n waiting: OrderWaiting")
        assertEquals(setOf<String?>("OrderPlaced", "OrderRefused"), ZflLifecycleWalker().walk(ExplorerFixtures.parse(goesOn), zdls())!!.variants.map { it.endEvent }.toSet())
    }

    @Test
    fun withNoZdlOrNoMethodTheFlowIsReadAsWritten() {
        val absent = stockZdl.replace("reserve(", "keep(")
        listOf(zdls(null), zdls(absent)).forEach { read ->
            listOf(text("typo.zfl"), text("declared.zfl").replace("Reserved emits", "Typo emits").replace("response Reserved", "response Typo")).forEach { zfl ->
                assertEquals(emptyList(), warnings(zfl, read))
                val ends = ZflFlowExplorer(enabled = emptySet()).explore(ExplorerFixtures.parse(zfl), read).starts.single().atRest.flatMap { it.ends }.toSet()
                assertEquals(setOf("OrderPlaced", "OrderRefused"), ends)
            }
        }
    }

    private val wrapper = "output ReserveResult { reserved Reserved unavailable Unavailable }\nservice StockService"

    @Test
    fun theTypeOfAFieldOfTheOutputTakesTheRow() {
        val wrapped = stockZdl.replace("service StockService", wrapper).replace("Reserved | Unavailable", "ReserveResult")
        val both = mapOf("qualified" to text("qualified.zfl"), "declared" to text("declared.zfl"))
        same(setOf(placed, "[OrderRefused] {Order=none, Stock=RESERVED}"), both, wrapped, listOf("E3"))
        both.values.forEach { assertEquals(emptyList(), warnings(it, zdls(wrapped))) }
        // the one that no `on` handles goes on
        same(setOf(placed, stuck), forms("on Reserved emits OrderPlaced", listOf("Reserved", "Unavailable")), wrapped, listOf("E1"))
        // a field of an output that is a failure is part of that failure (spec:dsl-kotlin/zfl-language#zfl-x8)
        val inUnion = stockZdl.replace("service StockService", wrapper).replace("Reserved | Unavailable", "Nothing | ReserveResult").replace("output Reserved {", "output Nothing { orderId String }\noutput Reserved {")
        val parts = forms("on Nothing emits OrderPlaced\non Reserved emits OrderRefused\non Unavailable emits OrderRefused", listOf("Nothing", "Reserved", "Unavailable"))
        same(setOf(placed, refused), parts, inUnion)
        parts.values.forEach { assertEquals(emptyList(), warnings(it, zdls(inUnion))) }
        val lost = inUnion.replace("RESERVED(1)", "RESERVED(1) LOST(2)").replace("@transition(to: RESERVED)", "@success(to: RESERVED)\n@failure(to: LOST, error: ReserveResult)\n@transition(to: [RESERVED, LOST])")
        same(setOf(placed, gone), parts, lost, listOf("E3"))
    }

    private fun lost(outcomes: String, row: String = "[RESERVED, LOST]", signature: String = method) =
        stockZdl.replace("RESERVED(1)", "RESERVED(1) LOST(2)").replace(this.row, "$outcomes\n    @transition(to: $row)\n    $signature").replace("service StockService", "event StockTaken { orderId String }\nevent StockMissed { orderId String }\nservice StockService")

    private val both = mapOf("qualified" to text("qualified.zfl"), "declared" to text("declared.zfl"))
    private val gone = "[OrderRefused] {Order=none, Stock=LOST}"

    @Test
    fun aFailureWithAToTakesItAndASuccessTakesTheSuccessOutcomes() {
        listOf(
            "@success(to: RESERVED)\n@failure(to: LOST, error: Unavailable)",
            "@success(to: RESERVED, returns: Reserved, events: StockTaken)\n@failure(to: LOST, error: Unavailable)",
            // a failure that returns the type of the success is still not what the answer Reserved picks
            "@success(to: RESERVED, returns: Reserved)\n@failure(to: LOST, returns: Reserved, error: Unavailable)",
        ).forEach { same(setOf(placed, gone), both, lost(it), listOf("E3")) }
        same(setOf(placed, refused), both, lost("@success(to: RESERVED)\n@failure(error: Unavailable)"))
        // the error of a `@failure` alone, with no union
        same(setOf(placed, refused), both, lost("@success(to: RESERVED)\n@failure(error: Unavailable)", signature = "reserve(ReserveInput) Reserved"))
        // the ways of a success that emits something are all possible for its type
        val ways = lost("@success(to: RESERVED, events: StockTaken)\n@success(to: LOST)")
        same(setOf(placed, "[OrderPlaced] {Order=CREATED, Stock=LOST}", refused), both, ways, listOf("E3"))
    }

    @Test
    fun anEventTheMethodMayEmitIsAnAnswer() {
        val events = lost("@success(to: RESERVED, events: StockTaken)\n@failure(to: LOST, events: StockMissed)", signature = "reserve(ReserveInput) Reserved withEvents [StockTaken | StockMissed]")
        same(setOf(placed, gone), forms("on StockTaken emits OrderPlaced\non StockMissed emits OrderRefused", listOf("StockTaken", "StockMissed")), events, listOf("E3"))
        forms("on StockTaken emits OrderPlaced\non StockMissed emits OrderRefused", listOf("StockTaken", "StockMissed")).values.forEach { assertEquals(emptyList(), warnings(it, zdls(events))) }
        // with no outcome, each of withEvents is one
        val alternatives = lost("", signature = "reserve(ReserveInput) Reserved withEvents [StockTaken | StockMissed]")
        forms("on StockTaken emits OrderPlaced\non StockMissed emits OrderRefused", listOf("StockTaken", "StockMissed")).values.forEach { assertEquals(emptyList(), warnings(it, zdls(alternatives))) }
    }

    @Test
    fun aFailureThatNoOnHandlesIsABranchInBothForms() {
        same(setOf(placed, "[] {Order=CREATED, Stock=none}"), forms("on Reserved emits OrderPlaced", listOf("Reserved", "Unavailable")), findings = listOf("E1"))
    }

    @Test
    fun aFailureEventThatNoOnHandlesIsABranchInBothForms() {
        val events = lost("@success(to: RESERVED, events: StockTaken)\n@failure(to: LOST, events: StockMissed)", signature = "reserve(ReserveInput) Stock withEvents [StockTaken | StockMissed]")
        val names = listOf("StockTaken", "StockMissed")
        val missed = "[] {Order=CREATED, Stock=LOST}"
        same(setOf(placed, missed), forms("on StockTaken emits OrderPlaced", names), events, listOf("E1"))
        same(setOf(placed, "[OrderPlaced] {Order=CREATED, Stock=LOST}"), forms("emits OrderPlaced", names), events, listOf("E3"))
        // the failure does not read the member, so no condition on it holds
        val read = forms("on { Stock: [RESERVED, LOST] } noop\nemits OrderPlaced", names, returns = "returns Stock")
        read.forEach { (form, zfl) -> assertEquals(setOf("[] {Order=none, Stock=RESERVED}", "[OrderPlaced] {Order=CREATED, Stock=LOST}"), explore(zfl, zdls(events)).rests, form) }
        // a failure with an error and an event is one answer, whichever an `on` hears
        val one = lost("@success(to: RESERVED)\n@failure(to: LOST, error: Unavailable, events: StockMissed)", signature = "$method withEvents StockMissed")
        same(setOf(placed, gone), forms("on Reserved emits OrderPlaced\non StockMissed emits OrderRefused", listOf("Reserved", "StockMissed")), one, listOf("E3"))
    }

    @Test
    fun aFailureOfACommandThatCreatesAnInstanceCreatesTheOneItsToSays() {
        fun many(outcomes: String, stock: String, row: String = "[RESERVED, LOST]") = both.forEach { (form, zfl) ->
            val rests = setOf("[OrderPlaced] {Order=[CREATED], Stock=[RESERVED]}", "[OrderRefused] {Order=[none], Stock=$stock}")
            val flow = zfl.replace("Stock.orderId", "Stock[].orderId")
            val found = ZflFlowExplorer(enabled = emptySet()).explore(ExplorerFixtures.parse(flow), zdls(lost(outcomes, row))).starts.single()
            assertEquals(rests, found.atRest.map { "${it.ends} ${it.memberStates}" }.toSet(), form)
            val walked = ZflLifecycleWalker().walk(ExplorerFixtures.parse(flow), zdls(lost(outcomes, row)))!!.variants.flatMap { variant -> variant.walks.map { "[${variant.endEvent}] ${it.atRest}" } }.toSet()
            assertEquals(rests.map { it.replace("Stock=[]", "Stock=[none]") }.toSet(), walked, "walk of $form")
        }
        many("@success(to: RESERVED)\n@failure(to: LOST, error: Unavailable)", "[LOST]")
        many("@success(to: RESERVED)\n@failure(error: Unavailable)", "[]")
        many("", "[]", "RESERVED")
    }

    @Test
    fun anAsyncCallTakesEachAnswerOfItsMethodInBothForms() {
        val failure = "@failure(to: LOST, error: Unavailable)"
        val left = setOf("RESERVED", "LOST")
        fun reached(stock: String) = forms("emits OrderPlaced", listOf("Reserved", "Unavailable")).mapValues { (_, zfl) ->
            val start = ZflFlowExplorer(Semantics(afterAsyncCall = AfterAsyncCall.SAME_STEP), enabled = emptySet()).explore(ExplorerFixtures.parse(zfl.replace("        call ", "        async call ")), zdls(stock)).starts.single()
            Triple(start.atRest.map { it.members.getValue("Stock") }.toSet(), start.states.size, start.steps.size)
        }
        listOf("@success(to: RESERVED)\n$failure" to left, failure to left, "@success(to: RESERVED)\n@failure(error: Unavailable)" to setOf("RESERVED", "none")).forEach { (outcomes, expected) ->
            val reached = reached(lost(outcomes))
            assertEquals(mapOf("qualified" to expected, "declared" to expected), reached.mapValues { it.value.first }, outcomes)
            assertEquals(1, reached.values.toSet().size, "$reached")
        }
    }

    @Test
    fun aCommandWithNoServiceIsTheOneOfTheFirstSystemByName() {
        // the rows and the answers are of one method, whatever the order of the ZDLs: here Unavailable is a failure in Inventory, and unknown in the others
        val other = stockZdl.replace("Reserved | Unavailable", "Reserved").replace("Stock ", "Other ").replace("(Stock)", "(Other)")
        val zfl = text("declared.zfl").replace("service Inventory.StockService\n", "\n")
        fun parsed(stock: String) = ZdlParser().parseModel(stock)
        val inventory = "Inventory" to parsed(stockZdl)
        val orders = "Orders" to parsed(ordersZdl)
        listOf(
            linkedMapOf("Zeta" to parsed(other), inventory, orders), linkedMapOf(inventory, orders, "Zeta" to parsed(other)),
            // a system before it by name that has the method with no rows is not the one that runs
            linkedMapOf("Alpha" to parsed(other.replace("@transition(to: RESERVED)", "")), inventory, orders),
        ).forEach { zdls ->
            assertEquals(setOf(placed, refused), explore(zfl, zdls).rests, "${zdls.keys}")
            assertEquals(emptyList(), warnings(zfl, zdls), "${zdls.keys}")
        }
    }

    @Test
    fun aRejectionIsAnsweredByAFailureAndNotByTheEventOfASuccess() {
        // spec:dsl-kotlin/command-outcomes#co-r10: the stock is there from the start, in a state reserve does not leave
        val taken = "enum StockStatus { RESERVED(1) LOST(2) }"
        val stock = stockZdl.replace("enum StockStatus { RESERVED(1) }", taken).replace("initial: RESERVED", "initial: LOST").replace("service StockService", "event StockTaken { orderId String }\nservice StockService")
            .replace(row, "@success(to: RESERVED, events: StockTaken)\n    @failure(from: LOST, returns: Reserved)\n    @transition(from: RESERVED, to: RESERVED)\n    $method withEvents StockTaken")
        val zfl = forms("on StockTaken emits OrderPlaced\non Unavailable emits OrderRefused", emptyList()).getValue("qualified")
        assertEquals(setOf("[OrderRefused] {Order=none, Stock=LOST}"), explore(zfl, zdls(stock)).rests)
    }

    @Test
    fun aCallThatReadsAMemberReadsItOnASuccessOnly() {
        val lines = "on Unavailable emits OrderRefused\non { Stock: none } noop\nemits OrderPlaced"
        val entity = stockZdl.replace("Reserved | Unavailable", "Stock | Unavailable")
        same(setOf(placed, refused), forms(lines, listOf("Stock", "Unavailable"), returns = "returns Stock"), entity)
        val outcomes = lost("@success(to: RESERVED)\n@failure(to: LOST, error: Unavailable)", signature = "reserve(ReserveInput) Stock | Unavailable")
        same(setOf(placed, gone), forms(lines, listOf("Stock", "Unavailable"), returns = "returns Stock"), outcomes, listOf("E3"))
    }

    /** A stock that is there from the start, HELD. */
    private fun held(outcomes: String, rows: String = "@transition(from: HELD, to: [RESERVED, LOST, OTHER])", signature: String = "$method withEvents [StockTaken | StockMissed | StockLost]") =
        stockZdl.replace("RESERVED(1)", "RESERVED(1) LOST(2) OTHER(3) HELD(4)").replace("initial: RESERVED", "initial: HELD").replace(row, "$outcomes\n    $rows\n    $signature")
            .replace("service StockService", "event StockTaken { orderId String }\nevent StockMissed { orderId String }\nevent StockLost { orderId String }\nservice StockService")

    private fun ends(end: String, stock: String) = "[$end] {Order=${if (end == "OrderRefused") "none" else "CREATED"}, Stock=$stock}"

    @Test
    fun aFailureIsNotAnsweredInAStateItsFromLeavesOut() {
        // spec:dsl-kotlin/command-outcomes#co-r9: the candidates are the outcomes whose `from` holds the state
        val taken = ends("OrderPlaced", "RESERVED")
        val row = "@transition(from: HELD, to: RESERVED)"
        val events = held("@success(to: RESERVED, events: StockTaken)\n@failure(from: LOST, events: StockMissed)", row, "reserve(ReserveInput) Reserved withEvents [StockTaken | StockMissed]")
        val names = listOf("StockTaken", "StockMissed")
        same(setOf(taken), forms("on StockTaken emits OrderPlaced", names), events)
        same(setOf(taken), forms("on StockTaken emits OrderPlaced\non StockMissed emits OrderRefused", names), events)
        val error = held("@success(to: RESERVED)\n@failure(from: LOST, error: Unavailable)", row, method)
        same(setOf(taken), both, error)
        same(setOf(taken), forms("on Reserved emits OrderPlaced", listOf("Reserved", "Unavailable")), error)
        // the state the row leads to is not one the command is in when it answers
        same(setOf(taken), both, held("@success(to: RESERVED)\n@failure(from: RESERVED, error: Unavailable)", row, method))
        // another `@failure` of the error that holds the state, or none at all: it is possible
        val refusedThere = setOf(taken, ends("OrderRefused", "HELD"))
        same(refusedThere, both, held("@success(to: RESERVED)\n@failure(from: LOST, error: Unavailable)\n@failure(from: HELD, error: Unavailable)", row, method), listOf("E3"))
        same(refusedThere, both, held("@success(to: RESERVED)", row, method), listOf("E3"))
        // a call takes one row: the state another row leaves is not one it answers in, but with the rows in steps (spec:dsl-kotlin/flow-explorer#fx-g9)
        val chain = "@transition(from: HELD, to: OTHER)\n    @transition(from: OTHER, to: [RESERVED, LOST])"
        val later = held("@success(from: OTHER, to: RESERVED)\n@failure(from: OTHER, to: LOST, error: Unavailable)", chain, method)
        both.forEach { (form, zfl) ->
            // neither answer is of HELD: nothing is left
            assertEquals(setOf("[] {Order=CREATED, Stock=HELD}"), explore(zfl, zdls(later)).rests, form)
            assertEquals(listOf("E1", "E5"), explore(zfl, zdls(later)).findings.sorted(), form)
            // the steps of a variant are given: what follows the answer runs, on a stock that did not change
            assertEquals(setOf("[OrderPlaced] {Order=CREATED, Stock=HELD}", "[OrderRefused] {Order=none, Stock=HELD}"), walk(zfl, zdls(later)), "walk of $form")
            assertTrue(walkFindings(zfl, zdls(later)).any { "on Stock in HELD; it can " in it && "only from OTHER" in it }, "walk of $form ${walkFindings(zfl, zdls(later))}")
        }
        both.forEach { (form, zfl) -> assertEquals(setOf(taken, ends("OrderRefused", "LOST")), explore(zfl, zdls(later), Semantics(rowChaining = RowChaining.STEPS)).rests, form) }
    }

    @Test
    fun aFailureThatACommandRelaysStaysWhereItsOwnFromLeavesTheStateOut() {
        // the other answer of place comes with another answer of reserve: it says nothing of what place does when reserve fails
        val orders = ordersZdl.replace("CREATED(1)", "CREATED(1) CANCELLED(2)").replace("@failure(events: OrderRefused)", "@failure(from: CANCELLED, error: OrderFailed)")
            .replace("Order withEvents [OrderPlaced | OrderRefused]", "Order | OrderFailed withEvents OrderPlaced").replace("event OrderPlaced", "output OrderFailed { reason String }\nevent OrderPlaced")
        val stock = held("@success(to: RESERVED)\n@failure(to: LOST, error: Unavailable)")
        val zdls = mapOf("Orders" to orders, "Inventory" to stock).mapValues { ZdlParser().parseModel(it.value) }
        forms("on Reserved emits OrderPlaced\non Unavailable response OrderFailed", listOf("Reserved", "Unavailable")).forEach { (form, zfl) ->
            assertEquals(setOf(ends("OrderPlaced", "RESERVED"), "[] {Order=none, Stock=LOST}"), explore(zfl, zdls).rests, form)
            // the diagrams have no variant for a path with no end
            assertEquals(setOf(ends("OrderPlaced", "RESERVED")), walk(zfl, zdls), "walk of $form")
        }
    }

    @Test
    fun aFailureThatADeclaredCommandTakesFromItsOwnCallStays() {
        val stock = held("@success(to: RESERVED)\n@failure(from: LOST, error: Unavailable)", "@transition(from: HELD, to: RESERVED)", method)
            .replace("service StockService for (Stock) {", "output Fine { orderId String }\noutput Blocked { orderId String }\nservice StockService for (Stock) {\n    check(ReserveInput) Fine | Blocked")
        fun relay(call: String, decision: String = "") = text("declared.zfl").replace("commands: reserve", "commands: reserve, check")
            .replace(Regex("""response Reserved\s+response Unavailable"""), "${decision}call $call\non Blocked response Unavailable\non Fine response Reserved")
        val rests = setOf(ends("OrderPlaced", "RESERVED"), ends("OrderRefused", "HELD"))
        val check = "    do check {\n service Inventory.StockService\n response Fine\n response Blocked\n }\n    end {"
        same(rests, mapOf("qualified" to relay("Inventory.StockService.check"), "declared" to relay("check").replace("    end {", check)), stock, listOf("E3"))
        // nor has a failure answered with no call made another answer to compare with: it stays, as the flow says it
        val own = "call check\non Blocked response Reserved\non Fine response Reserved"
        val zfl = text("declared.zfl").replace("commands: reserve", "commands: reserve, check").replace(Regex("""response Reserved\s+response Unavailable"""), "response Unavailable\n$own").replace("    end {", check)
        assertEquals(setOf(ends("OrderPlaced", "RESERVED"), ends("OrderRefused", "HELD")), explore(zfl, zdls(stock)).rests)
        // the answer hangs from a rule, and where it holds there is no other
        val rule = text("declared.zfl").replace("    start Place", "    rules { small \"the order is small\" }\n    start Place").replace(Regex("""response Reserved\s+response Unavailable"""), "on rules(small) response Unavailable\nresponse Reserved")
        assertEquals(rests, explore(rule, zdls(stock)).rests)
        assertEquals(rests, walk(rule, zdls(stock)))
    }

    @Test
    fun aCommandWithNoOtherAnswerKeepsTheOneItCannotGive() {
        val error = held("@success(to: RESERVED)\n@failure(from: LOST, error: Unavailable)", "@transition(from: HELD, to: RESERVED)", method)
        val zfl = forms("on Unavailable emits OrderRefused", listOf("Unavailable")).getValue("declared").replace(Regex("""completed: .*"""), "")
        assertEquals(setOf(ends("OrderRefused", "HELD")), explore(zfl, zdls(error)).rests)
        assertEquals(setOf(ends("OrderRefused", "HELD")), walk(zfl, zdls(error)))
    }

    @Test
    fun eachFailureOfAnErrorIsAnAlternative() {
        val taken = ends("OrderPlaced", "RESERVED")
        val success = "@success(to: RESERVED)\n"
        val two = held("$success@failure(to: LOST, error: Unavailable)\n@failure(to: OTHER, error: Unavailable)")
        val mixed = held("$success@failure(to: LOST, error: Unavailable)\n@failure(error: Unavailable)")
        mapOf(two to "OTHER", mixed to "HELD").forEach { (stock, state) ->
            same(setOf(taken, ends("OrderRefused", "LOST"), ends("OrderRefused", state)), both, stock, listOf("E3"))
            forms("emits OrderPlaced", listOf("Reserved", "Unavailable")).forEach { (form, zfl) ->
                val start = ZflFlowExplorer(Semantics(afterAsyncCall = AfterAsyncCall.SAME_STEP), enabled = emptySet()).explore(ExplorerFixtures.parse(zfl.replace("        call ", "        async call ")), zdls(stock)).starts.single()
                assertEquals(setOf("RESERVED", "LOST", state), start.atRest.map { it.members.getValue("Stock") }.toSet(), "async $form")
            }
        }
        // the event of one is heard: the other is left
        val events = held("$success@failure(to: LOST, error: Unavailable, events: StockMissed)\n@failure(to: OTHER, error: Unavailable, events: StockLost)")
        val lines = "on Reserved emits OrderPlaced\non StockMissed emits OrderRefused"
        val rests = setOf(taken, ends("OrderRefused", "LOST"), "[] {Order=CREATED, Stock=OTHER}")
        same(rests, forms(lines, listOf("Reserved", "StockMissed", "StockLost")), events, listOf("E1", "E3"))
        same(rests, forms(lines, listOf("Reserved", "StockMissed", "Unavailable")), events, listOf("E1", "E3"))
    }

    @Test
    fun aFailureWithNoNameIsExploredOnlyInTheQualifiedForm() {
        // a known difference: no answer names a bare `@failure(to: LOST)`, so a declared command that answers `response Reserved` does not say it may fail
        val stock = held("@success(to: RESERVED)\n@failure(to: LOST)", "@transition(from: HELD, to: [RESERVED, LOST])", "reserve(ReserveInput) Reserved")
        val found = forms("emits OrderPlaced", listOf("Reserved")).mapValues { (_, zfl) -> explore(zfl, zdls(stock)).rests }
        val taken = ends("OrderPlaced", "RESERVED")
        assertEquals(mapOf("qualified" to setOf(taken, ends("OrderPlaced", "LOST")), "declared" to setOf(taken)), found)
    }

    @Test
    fun aFieldOfAFailureOutputDoesNotChangeWhatTheSuccessNames() {
        // nobody hears the answer: the type of the success says where the row goes, whatever fields the failure has
        val stock = held("", "@transition(from: HELD, to: [RESERVED, LOST])", method).replace("output Unavailable { orderId String }", "output Reason { text String }\noutput Unavailable { reason Reason }")
        same(setOf(ends("OrderPlaced", "RESERVED"), ends("OrderPlaced", "HELD")), forms("emits OrderPlaced", listOf("Reserved", "Unavailable")), stock, listOf("E3"))
    }

    @Test
    fun everyRowChainingKeepsTheTwoFormsTheSame() {
        val chained = lost("@success(from: RESERVED, to: RESERVED)\n@failure(from: RESERVED, to: LOST, error: Unavailable)", "RESERVED")
            .replace("@transition(to: RESERVED)", "@transition(to: HELD)\n    @transition(from: HELD, to: [RESERVED, LOST])").replace("from: RESERVED, ", "from: HELD, ").replace("LOST(2)", "LOST(2) HELD(3)")
        RowChaining.entries.filter { it != RowChaining.ALTERNATIVES }.forEach { chaining ->
            both.forEach { (form, zfl) -> assertEquals(setOf(placed, gone), explore(zfl, zdls(chained), Semantics(rowChaining = chaining)).rests, "$chaining $form") }
        }
    }
}
