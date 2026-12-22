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

/**
 * spec:dsl-kotlin/zfl-language#zfl-x8: what an answer of a call means is read from the ZDL method, the same for a command the flow
 * declares and for a qualified one, in the explorer, the walk and the linter. Fixtures: `src/commonTest/resources/explore/answers`.
 */
class ZflCallAnswersTest {

    private fun text(file: String) = readTestFile("explore/answers/$file")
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
        return Found(start.states.size, start.steps.size, start.atRest.map { "${it.ends} ${it.members}" }.toSet(), start.findings.map { it.check })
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
    private fun same(rests: Set<String>, forms: Map<String, String>, stock: String = stockZdl, findings: List<String> = emptyList()) {
        val found = forms.mapValues { (_, zfl) -> explore(zfl, zdls(stock)) }
        found.forEach { (form, explored) ->
            assertEquals(rests, explored.rests, form)
            assertEquals(findings, explored.findings, form)
        }
        assertEquals(1, found.values.map { it.states to it.steps }.toSet().size, "${found.mapValues { it.value.states to it.value.steps }}")
        forms.forEach { (form, zfl) -> assertEquals(rests.filter { !it.startsWith("[]") }.toSet(), walk(zfl, zdls(stock)), "walk of $form") }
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
        same(setOf(stuck, refused), mapOf("qualified" to text("typo.zfl"), "declared" to declared), findings = listOf("E1"))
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
        // of an output of the union too
        val inUnion = stockZdl.replace("service StockService", wrapper).replace("Reserved | Unavailable", "Nothing | ReserveResult").replace("output Reserved {", "output Nothing { orderId String }\noutput Reserved {")
        forms("on Nothing emits OrderRefused\non Reserved emits OrderPlaced", listOf("Nothing", "Reserved")).values.forEach { zfl ->
            assertEquals(setOf(placed, "[OrderRefused] {Order=none, Stock=RESERVED}"), explore(zfl, zdls(inUnion)).rests.filter { !it.startsWith("[]") }.toSet())
            assertEquals(emptyList(), warnings(zfl, zdls(inUnion)))
        }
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

    @Test
    fun everyRowChainingKeepsTheTwoFormsTheSame() {
        val chained = lost("@success(from: RESERVED, to: RESERVED)\n@failure(from: RESERVED, to: LOST, error: Unavailable)", "RESERVED")
            .replace("@transition(to: RESERVED)", "@transition(to: HELD)\n    @transition(from: HELD, to: [RESERVED, LOST])").replace("from: RESERVED, ", "from: HELD, ").replace("LOST(2)", "LOST(2) HELD(3)")
        RowChaining.entries.filter { it != RowChaining.ALTERNATIVES }.forEach { chaining ->
            both.forEach { (form, zfl) -> assertEquals(setOf(placed, gone), explore(zfl, zdls(chained), Semantics(rowChaining = chaining)).rests, "$chaining $form") }
        }
    }
}
