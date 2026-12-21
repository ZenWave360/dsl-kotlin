package io.zenwave360.language.zfl.semantic

import io.zenwave360.language.zfl.ZflParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The line of an element is the one of its keyword, not the one of its doc comment or annotations (spec:dsl-kotlin/flow-explorer#fx-r7). */
class ZflSourceLinesTest {

    private val zfl = """
        systems {
            Stock { service StockService { commands: reserve, release, notify, orphan } }
        }
        /**
         * The flow.
         */
        @title("Orders")
        flow Orders {
            /**
             * The view.
             */
            view OrderView by Order.orderId {
                Order
            }
            rules {
                /**
                 * One rule.
                 */
                @invariant
                atLeastOne "At least one"
            }
            /**
             * The start.
             */
            @actor(Customer)
            start OrderPlaced { orderId String }
            /** The other start, on one line. */ start OrderImported { orderId String }
            /**
             * The when.
             */
            @title("Reserve")
            when OrderPlaced do reserve {
                service Stock.StockService
                call notify
                emits Reserved
            }
            /**
             * The timer.
             */
            @compensates(reserve)
            timer after Reserved "10 minutes" do release {
                service Stock.StockService
                emits Released
            }
            /**
             * The do.
             */
            @title("Notify")
            do notify {
                service Stock.StockService
            }
            /**
             * A command with no service.
             */
            when OrderImported do orphan {
            }
            /**
             * The end.
             */
            end {
                completed: Released
            }
        }
    """.trimIndent()

    private val model = ZflParser().parseModel(zfl)
    private val semantic = ZflSemanticAnalyzer().analyze(model)
    private val flow = semantic.flows.single()

    private fun assertAt(fragment: String, ref: io.zenwave360.language.source.SourceRef?) {
        val at = zfl.indexOf(fragment)
        assertEquals(zfl.substring(0, at).count { it == '\n' } + 1 to at - zfl.lastIndexOf('\n', at), ref!!.line to ref.column, fragment)
    }

    private fun command(name: String) = flow.commands.single { it.name == name }

    @Test
    fun aFlow() = assertAt("flow Orders", flow.sourceRef)

    @Test
    fun aStart() {
        assertAt("start OrderPlaced", flow.starts.single { it.name == "OrderPlaced" }.sourceRef)
        assertAt("start OrderImported", flow.starts.single { it.name == "OrderImported" }.sourceRef)
        assertAt("start OrderPlaced", semantic.actors.getValue("Customer").sourceRef)
    }

    @Test
    fun aWhenAndItsCommand() {
        assertAt("when OrderPlaced", flow.policies.single { it.command == "reserve" }.sourceRef)
        assertAt("when OrderPlaced", command("reserve").occurrences.single().sourceRef)
        assertAt("when OrderPlaced", command("reserve").sourceRef)
    }

    @Test
    fun aDo() {
        assertAt("do notify {", command("notify").occurrences.single().sourceRef)
        assertAt("do notify {", command("notify").sourceRef)
    }

    @Test
    fun aTimer() {
        assertAt("timer after", flow.timers.single().sourceRef)
        assertAt("timer after", flow.policies.single { it.fromTimerBlock }.sourceRef)
        assertAt("timer after", command("release").sourceRef)
    }

    @Test
    fun anEnd() = assertAt("end {", flow.end.sourceRef)

    @Test
    fun aViewAndARule() {
        assertAt("view OrderView", flow.view!!.sourceRef)
        assertAt("atLeastOne", flow.rules.single().sourceRef)
    }

    @Test
    fun aDiagnosticOfACommandIsOnItsBlock() =
        assertAt("when OrderImported", semantic.diagnostics.single { "'orphan' does not declare a service" in it.message }.sourceRef)

    @Test
    fun theRangesStillHaveTheDocComment() {
        val lines = zfl.lines()
        listOf("flows.Orders", "starts.OrderPlaced", "flows.Orders.starts.OrderPlaced", "flows.Orders.whens[0]", "flows.Orders.timers[0]", "flows.Orders.end").forEach { path ->
            val range = model.getLocations()[path] as IntArray
            assertTrue(lines[range[2] - 1].trim().startsWith("/**"), "$path starts at line ${range[2]}")
        }
        // inside the doc comment of a start is still that start
        assertEquals("starts.OrderPlaced", model.getLocation(lines.indexOfFirst { "* The start." in it } + 1, 8))
    }

    @Test
    fun startsOfTheSameNameInTwoFlowsHaveTheirOwnLine() {
        val two = "flow A {\n    start Go { id String }\n}\nflow B {\n    /** Again. */\n    start Go { id String }\n}\n"
        val flows = ZflSemanticAnalyzer().analyze(ZflParser().parseModel(two)).flows
        assertEquals(listOf(2, 6), flows.map { it.starts.single().sourceRef.line })
    }
}
