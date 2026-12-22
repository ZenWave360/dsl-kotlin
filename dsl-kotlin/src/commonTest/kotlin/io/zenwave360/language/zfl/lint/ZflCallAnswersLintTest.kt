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
}
