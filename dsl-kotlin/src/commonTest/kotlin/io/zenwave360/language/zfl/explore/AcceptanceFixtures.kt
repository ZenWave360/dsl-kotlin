package io.zenwave360.language.zfl.explore

import io.zenwave360.language.readTestFile
import io.zenwave360.language.zdl.ZdlModel
import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.lint.ZflLinter
import io.zenwave360.language.zfl.semantic.Severity
import io.zenwave360.language.zfl.semantic.ZflFlow

/**
 * The real flows and ZDLs of the acceptance (spec:dsl-kotlin/flow-explorer#fx-ac1 to fx-ac6), copied under
 * `src/commonTest/resources/explore/` (see the README there): Arcadia at the report's revision and today, and Pista Aberta.
 */
internal object AcceptanceFixtures {

    /** The five Arcadia systems of the flow, by system name, with the ZDL file of each. */
    val arcadiaZdls = mapOf(
        "OrdersCheckout" to "orders-checkout-domain-model.zdl",
        "CatalogInventory" to "catalog-inventory-domain-model.zdl",
        "PaymentsProcessing" to "payments-processing-domain-model.zdl",
        "FulfillmentShipping" to "fulfillment-shipping-domain-model.zdl",
        "NotificationsConsumer" to "notifications-consumer-domain-model.zdl",
    )

    val pistaFlows = listOf("account-erasure-flow", "block-slots-flow", "book-slot-flow", "booking-lifecycle-flow", "cancel-booking-flow", "modify-booking-flow")

    class Loaded(val flow: ZflFlow, val zdls: Map<String, ZdlModel>, val source: String, val errors: List<String>, val warnings: List<String>)

    fun load(dir: String, flowFile: String, zdls: Map<String, String>? = null, flowDir: String = dir, overrides: Map<String, String> = emptyMap(), flowSource: String? = null): Loaded {
        val source = flowSource ?: readTestFile("explore/$flowDir/$flowFile")
        val result = ZflLinter().lint(source, flowFile)
        val files = zdls ?: systemFiles(source)
        val models = files.mapValues { (_, file) -> ZdlParser().parseModel(overrides[file] ?: readTestFile("explore/$dir/$file")) }
        return Loaded(
            result.model.flows.single(), models, source,
            result.diagnostics.filter { it.severity == Severity.ERROR }.map { "line ${it.sourceRef?.line}: ${it.message}" },
            result.diagnostics.filter { it.severity != Severity.ERROR }.map { "line ${it.sourceRef?.line}: ${it.message}" },
        )
    }

    fun text(dir: String, file: String): String = readTestFile("explore/$dir/$file")

    /** `@zdl("…/file.zdl") System {`: the system name and the file name of its ZDL. */
    fun systemFiles(zfl: String): Map<String, String> =
        Regex("""@zdl\("([^"]+)"\)\s+(\w+)\s*\{""").findAll(zfl).associate { it.groupValues[2] to it.groupValues[1].substringAfterLast('/') }

    fun explore(loaded: Loaded, semantics: Semantics = Semantics()): ZflExploration = ZflFlowExplorer(semantics).explore(loaded.flow, loaded.zdls)

    /** Every finding of an exploration, those of each start and those of the flow. */
    fun findings(exploration: ZflExploration): List<ZflExplorationFinding> = exploration.starts.flatMap { it.findings } + exploration.findings

    /** A finding, one line: check, line, subject, message, and the commands and timers of its trace. */
    fun describe(finding: ZflExplorationFinding): String =
        "${finding.check} line ${finding.line} [${finding.subject.orEmpty()}] ${finding.message}\n      trace: " +
            finding.trace.joinToString(" > ") { (it.step.command ?: it.step.timer ?: it.step.trigger ?: "start") + (it.step.emits.takeIf { e -> e.isNotEmpty() }?.joinToString(",", "(", ")") ?: "") }

    /** What one exploration costs: the median of five runs, after the caller has warmed the explorer up with one (FX-AC6 is measured warm). */
    fun medianOf5(run: () -> Unit): kotlin.time.Duration = (1..5).map { kotlin.time.measureTime(run) }.sorted()[2]
}
