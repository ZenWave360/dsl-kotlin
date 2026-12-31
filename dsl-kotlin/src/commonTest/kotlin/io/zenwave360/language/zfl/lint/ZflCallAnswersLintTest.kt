package io.zenwave360.language.zfl.lint

import io.zenwave360.language.readTestFile
import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.explore.ExplorerFixtures
import io.zenwave360.language.zfl.semantic.Severity
import kotlin.test.Test
import kotlin.test.assertEquals

/** spec:dsl-kotlin/zfl-language#zfl-r3, spec:dsl-kotlin/zfl-language#zfl-x8: a name that the ZDL method of a call cannot answer. */
class ZflCallAnswersLintTest {

    private fun text(file: String) = readTestFile("explore/answers/$file").replace("\r\n", "\n")
    private val stockZdl = text("stock.zdl")

    private fun warnings(zfl: String, stock: String? = stockZdl): List<String> {
        val zdls = listOfNotNull("Orders" to text("orders.zdl"), stock?.let { "Inventory" to it }).associate { (name, zdl) -> name to ZdlParser().parseModel(zdl) }
        return ZflZdlLinter().lint(ZflLinter().lint(zfl, "flow.zfl").model, zdls).filter { it.severity == Severity.WARNING && "cannot answer" in it.message }.map { "${it.sourceRef?.line}: ${it.message}" }
    }

    private val declaredTypo = text("declared.zfl").replace("Reserved emits", "Typo emits").replace("response Reserved", "response Typo")

    @Test
    fun aNameTheMethodCannotAnswerIsAWarningAtItsLine() {
        fun at(zfl: String, fragment: String) = ExplorerFixtures.lineOf(zfl, fragment)
        val typo = text("typo.zfl")
        assertEquals(listOf("${at(typo, "on Typo")}: 'place' handles 'Typo', which 'Inventory.StockService.reserve' cannot answer: its ZDL method answers Reserved, Unavailable."), warnings(typo))
        assertEquals(
            listOf(
                "${at(declaredTypo, "on Typo")}: 'place' handles 'Typo', which 'reserve' cannot answer: its ZDL method answers Reserved, Unavailable.",
                "${at(declaredTypo, "response Typo")}: 'reserve' responds 'Typo', which its ZDL method cannot answer: it answers Reserved, Unavailable.",
            ),
            warnings(declaredTypo).sortedBy { it.substringBefore(':').toInt() },
        )
        // an `on` that is no response of the declared command is an error already: it is not told twice
        assertEquals(emptyList(), warnings(text("declared.zfl").replace("on Reserved", "on Typo")))
        // nor is what a command that nobody calls answers to the outside
        assertEquals(emptyList(), warnings(text("qualified.zfl").replace("on Reserved emits OrderPlaced", "on Reserved response Outside")))
    }

    @Test
    fun withNoZdlOrNoMethodNothingIsChecked() {
        listOf(null, stockZdl.replace("reserve(", "keep(")).forEach { stock ->
            listOf(text("typo.zfl"), declaredTypo).forEach { assertEquals(emptyList(), warnings(it, stock)) }
        }
    }

    @Test
    fun theTypeOfAFieldOfTheOutputReturnedIsAnAnswer() {
        val wrapped = stockZdl.replace("service StockService", "output ReserveResult { reserved Reserved unavailable Unavailable lines Line[] }\noutput Line { sku String }\nservice StockService").replace("Reserved | Unavailable", "ReserveResult")
        listOf("qualified.zfl", "declared.zfl").forEach { assertEquals(emptyList(), warnings(text(it), wrapped)) }
        assertEquals(listOf("${ExplorerFixtures.lineOf(text("typo.zfl"), "on Typo")}: 'place' handles 'Typo', which 'Inventory.StockService.reserve' cannot answer: its ZDL method answers ReserveResult, Reserved, Unavailable."), warnings(text("typo.zfl"), wrapped))
    }

    /** The warnings of what a declared command does not list, at the line of its block. */
    private fun omitted(zfl: String, stock: String? = stockZdl): List<String> {
        val zdls = listOfNotNull("Orders" to text("orders.zdl"), stock?.let { "Inventory" to it }).associate { (name, zdl) -> name to ZdlParser().parseModel(zdl) }
        return ZflZdlLinter().lint(ZflLinter().lint(zfl, "flow.zfl").model, zdls).filter { "can also answer" in it.message }.map {
            assertEquals(Severity.WARNING, it.severity)
            assertEquals(ExplorerFixtures.lineOf(zfl, "do reserve"), it.sourceRef?.line)
            it.message
        }
    }

    private fun also(names: String) = listOf("'reserve' can also answer $names, which the flow does not list.")

    /** The declared flow, whose reserve has [lines]. */
    private fun reserving(lines: String, handlers: String = "") = text("declared.zfl").replace(Regex("""response Reserved\s+response Unavailable"""), lines)
        .replace(Regex("""on Reserved emits OrderPlaced\s+on Unavailable emits OrderRefused"""), handlers.ifEmpty { "emits OrderPlaced" })

    private fun stock(outcomes: String, signature: String) = stockZdl.replace("reserve(ReserveInput) Reserved | Unavailable", "$outcomes\n    reserve(ReserveInput) $signature")
        .replace("service StockService", "output Gone { orderId String }\nevent StockTaken { orderId String }\nevent StockMissed { orderId String }\nservice StockService")

    @Test
    fun anAnswerThatADeclaredCommandDoesNotListIsAWarning() {
        assertEquals(emptyList(), omitted(text("declared.zfl")))
        assertEquals(also("Unavailable"), omitted(reserving("response Reserved")))
        assertEquals(also("Reserved"), omitted(reserving("response Unavailable")))
        // with nothing listed, only what may fail
        assertEquals(also("Unavailable"), omitted(reserving("")))
        // the error of a `@failure` counts as the types of the union do
        assertEquals(also("Unavailable, Gone"), omitted(reserving("response Reserved"), stock("@failure(error: Gone)", "Reserved | Unavailable")))
        // one warning for a command, whoever calls it and as often as they do
        assertEquals(also("Unavailable"), omitted(reserving("response Reserved", "call reserve\nemits OrderPlaced")))
    }

    @Test
    fun anAnswerIsListedByItsNameItsEventOrTheOnOfAnInnerCall() {
        val events = stock("@success(events: StockTaken)\n    @failure(error: Unavailable, events: StockMissed)", "Reserved | Unavailable withEvents [StockTaken | StockMissed]")
        assertEquals(emptyList(), omitted(reserving("emits StockTaken\nemits StockMissed"), events))
        assertEquals(emptyList(), omitted(reserving("response StockTaken\nresponse StockMissed"), events))
        assertEquals(also("Unavailable"), omitted(reserving("emits StockTaken"), events))
        assertEquals(also("Reserved"), omitted(reserving("emits StockMissed"), events))
        val inner = "call Inventory.StockService.check\non Blocked response Unavailable\non Fine response Reserved"
        val checked = stockZdl.replace("service StockService for (Stock) {", "output Fine { orderId String }\noutput Blocked { orderId String }\nservice StockService for (Stock) {\n    check(ReserveInput) Fine | Blocked")
        assertEquals(emptyList(), omitted(reserving(inner), checked))
        assertEquals(also("Unavailable"), omitted(reserving(inner.replace("response Unavailable", "noop")), checked))
        // another block of the command lists it
        assertEquals(emptyList(), omitted(reserving("response Reserved").replace("    end {", "    when OrderPlaced do reserve { service Inventory.StockService\n response Unavailable }\n    end {")))
    }

    @Test
    fun aCommandWithNoCallerToTellOrNoOtherAnswerIsNoWarning() {
        assertEquals(emptyList(), omitted(reserving("response Reserved").replace("call reserve", "async call reserve")))
        assertEquals(emptyList(), omitted(reserving("response Reserved").replace("call reserve", "")))
        assertEquals(emptyList(), omitted(reserving("response Reserved"), null))
        assertEquals(emptyList(), omitted(reserving("response Reserved"), stockZdl.replace("reserve(", "keep(")))
        // one answer is all there is
        assertEquals(emptyList(), omitted(reserving("emits OrderPlaced"), stock("", "Reserved")))
        val wrapped = stockZdl.replace("service StockService", "output ReserveResult { reserved Reserved unavailable Unavailable }\nservice StockService").replace("Reserved | Unavailable", "ReserveResult")
        assertEquals(emptyList(), omitted(reserving("response Reserved"), wrapped))
        // a qualified call lists nothing
        assertEquals(emptyList(), ZflZdlLinter().lint(ZflLinter().lint(text("qualified.zfl"), "flow.zfl").model, mapOf("Inventory" to ZdlParser().parseModel(stockZdl))).filter { "can also answer" in it.message })
    }

    @Test
    fun aFailureIsToldWhateverTheReturnTypeIsAndTheSuccessNotWhenItIsAWrapper() {
        fun sale(outcomes: String, signature: String) = stock(outcomes, signature).replace("service StockService", "output Address { street String }\noutput Sale { orderId String address Address }\nservice StockService")
        assertEquals(also("Unavailable"), omitted(reserving("response Sale"), sale("", "Sale | Unavailable")))
        assertEquals(also("Gone"), omitted(reserving("response Sale"), sale("@failure(error: Gone)", "Sale")))
        // the parts of the wrapper may be what the flow lists: the success is not told
        assertEquals(emptyList(), omitted(reserving("response Unavailable"), sale("", "Sale | Unavailable")))
        assertEquals(also("Unavailable"), omitted(reserving("response Address"), sale("", "Sale | Unavailable")))
        assertEquals(emptyList(), omitted(reserving("response Address"), sale("", "Sale")))
    }

    @Test
    fun aFailureOfACallThatReadsAMemberIsTheInformationOfTheCallAndNoWarning() {
        // spec:dsl-kotlin/zfl-language#zfl-x6: a failure that a `call … returns` does not handle is an information
        val zdl = stock("", "Stock | Unavailable | Gone")
        fun all(zfl: String) = ZflZdlLinter().lint(ZflLinter().lint(zfl, "flow.zfl").model, mapOf("Inventory" to ZdlParser().parseModel(zdl)))
            .filter { "can also answer" in it.message || "may fail" in it.message }.map { it.severity to it.message }
        fun fails(names: String) = Severity.INFO to "'place' calls 'reserve', which may fail: $names, and no 'on' of the call handles it."
        fun warned(names: String) = Severity.WARNING to also(names).single()
        fun reading(lines: String) = reserving(lines).replace("call reserve", "call reserve returns Stock")
        listOf("", "response Stock", "response Stock\nresponse Unavailable").forEach { assertEquals(listOf(fails("Unavailable, Gone")), all(reading(it)), it) }
        // a call that does not read the member tells nothing of what it may fail with: the warning does, once
        fun andPlainly(lines: String) = reading(lines).replace("    end {", "    when OrderPlaced do audit {\n service Orders.OrderService\n call reserve\n }\n    when OrderPlaced do notify {\n service Orders.OrderService\n call reserve\n }\n    end {")
        assertEquals(setOf(fails("Unavailable, Gone"), warned("Unavailable, Gone")), all(andPlainly("response Stock")).also { assertEquals(2, it.size) }.toSet())
        assertEquals(setOf(fails("Unavailable, Gone"), warned("Gone")), all(andPlainly("response Stock\nresponse Unavailable")).also { assertEquals(2, it.size) }.toSet())
    }
}
