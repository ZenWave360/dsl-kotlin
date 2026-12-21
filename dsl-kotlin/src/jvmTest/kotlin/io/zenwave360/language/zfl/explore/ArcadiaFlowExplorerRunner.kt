package io.zenwave360.language.zfl.explore

import io.zenwave360.language.zdl.ZdlParser
import io.zenwave360.language.zfl.lint.ZflLinter
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.measureTime

/**
 * Explores the experimental Arcadia place-order flow, outside this repository, and prints its states and time.
 * Set ARCADIA_EDITIONS_DIR to the arcadia-editions checkout, and ARCADIA_FLOW_FILE to another flow file if needed (as
 * [io.zenwave360.language.zfl.lint.ArcadiaPlaceOrderFlowLintRunner]); without them the runner does nothing.
 * ARCADIA_SEMANTICS overrides switches, as `crossContextRead=stale,unlessRace=false`. spec:dsl-kotlin/flow-explorer#fx-ac6.
 */
class ArcadiaFlowExplorerRunner {

    private val systems = mapOf(
        "OrdersCheckout" to "orders-checkout",
        "CatalogInventory" to "catalog-inventory",
        "PaymentsProcessing" to "payments-processing",
        "FulfillmentShipping" to "fulfillment-shipping",
        "NotificationsConsumer" to "notifications-consumer",
    )

    @Test
    fun exploreExperimentalPlaceOrderFlow() {
        val root = System.getenv("ARCADIA_EDITIONS_DIR")?.let(::File)?.takeIf { it.isDirectory } ?: return
        val flowFile = System.getenv("ARCADIA_FLOW_FILE")?.let(::File) ?: root.resolve("arcadia-editions-architecture/business-flows/place-order-flow.experimental.zfl")
        val zdls = systems.mapValues { (_, name) -> ZdlParser().parseModel(root.resolve("arcadia-editions-modulith-api/$name-domain-model.zdl").readText()) }
        val flow = ZflLinter().lint(flowFile.readText(), flowFile.name).model.flows.single()
        val semantics = Semantics.of(System.getenv("ARCADIA_SEMANTICS").orEmpty().split(",").filter { "=" in it }.associate { it.substringBefore("=") to it.substringAfter("=") })
        lateinit var exploration: ZflExploration
        val first = measureTime { exploration = ZflFlowExplorer(semantics).explore(flow, zdls) }
        val warm = measureTime { exploration = ZflFlowExplorer(semantics).explore(flow, zdls) }
        println("== explored ${exploration.flow}: first run $first, second $warm; members ${exploration.members}; notes ${exploration.notes}")
        exploration.starts.forEach { start ->
            println("== start ${start.start}: ${start.result.label}, ${start.states.size} states, ${start.steps.size} steps, ${start.atRest.size} at rest; " +
                start.incomplete.joinToString { "${it.kind}: ${it.detail} (${it.line})" })
        }
        val all = exploration.starts.flatMap { it.findings } + exploration.findings
        println("== result ${exploration.result.label}; findings by check: " + all.groupBy { it.check }.toSortedMap().entries.joinToString { "${it.key} ${it.value.size}" })
        all.groupBy { it.check }.toSortedMap().forEach { (check, found) ->
            val example = found.first()
            println("== $check e.g. line ${example.line}: ${example.message} [trace ${example.trace.map { it.step.command ?: it.step.timer }}]")
        }
        all.forEachIndexed { i, found ->
            println("== story ${i + 1} ${found.check} line ${found.line}\n   what: ${found.story?.what}\n   how: ${found.story?.how}\n   expected: ${found.story?.expected}")
        }
        exploration.starts.forEach { start ->
            val nodes = Json.parseToJsonElement(start.graphJson(exploration.flow)).jsonObject["nodes"]!!.jsonArray.map { it.jsonObject.filterKeys { key -> key != "id" } }
            println("== graph ${start.start}: ${nodes.size} nodes, ${nodes.toSet().size} distinct in the JSON")
        }
        exploration.notes.filter { it.startsWith("Information") }.forEach { println("== $it") }
        System.getenv("ARCADIA_EXPLORE_OUT")?.let { File(it).writeText(exploration.toJson(pretty = true)) }
        assertTrue(warm.inWholeMilliseconds < 1000, "explored in $warm")
    }
}
