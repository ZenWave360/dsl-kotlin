package io.zenwave360.language.zfl.formatter

import io.zenwave360.language.readTestFile
import io.zenwave360.language.zfl.ZflParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ZflFormatterTest {

    @Test
    fun format_preserves_existing_subscriptions_flow() {
        val input = readTestFile("flow/subscriptions.zfl")

        val formatted = ZflFormatter().format(input)

        assertEquals(normalizeForComparison(input), normalizeForComparison(formatted))
    }

    @Test
    fun format_normalizes_indentation_spacing_and_trailing_whitespace() {
        val input = """
            systems   {
            TestSystem {
            service TestService   {
            commands: doSomething   
            }
            }
            }
            
            flow  SimpleFlow {
            start   UserAction {}
            
            
            // comment about the flow   
            when   UserAction   do   doSomething   {
            emits SomethingDone    
            }
            
            end   {
            completed:   SomethingDone   
            }
            }
        """.trimIndent()

        val expected = """
            systems {
                TestSystem {
                    service TestService {
                        commands: doSomething
                    }
                }
            }

            flow SimpleFlow {
                start UserAction {}


                // comment about the flow
                when UserAction do doSomething {
                    emits SomethingDone
                }

                end {
                    completed: SomethingDone
                }
            }
        """.trimIndent() + "\n"

        val formatted = ZflFormatter().format(input)

        assertEquals(expected, formatted)
    }

    @Test
    fun format_is_idempotent_for_subscriptions_fixture() {
        val input = readTestFile("flow/subscriptions.zfl")

        val once = ZflFormatter().format(input)
        val twice = ZflFormatter().format(once)

        assertEquals(once, twice)
    }

    @Test
    fun format_is_idempotent_for_place_order_fixture() {
        val input = readTestFile("flow/place-order-flow.zfl")

        val once = ZflFormatter().format(input)
        val twice = ZflFormatter().format(once)

        assertEquals(once, twice)
    }

    @Test
    fun format_preserves_parseability_for_place_order_fixture() {
        val input = readTestFile("flow/place-order-flow.zfl")

        val formatted = ZflFormatter().format(input)
        val model = ZflParser().parseModel(formatted)

        assertTrue(model.getProblems().isEmpty(), "Formatted ZFL should parse without problems")
    }

    @Test
    fun format_preserves_javadoc_and_empty_block_shape() {
        val input = """
            /**
             * Flow doc
             */
            flow SampleFlow {
            start Trigger {}
            }
        """.trimIndent()

        val expected = """
            /**
             * Flow doc
             */
            flow SampleFlow {
                start Trigger {}
            }
        """.trimIndent() + "\n"

        val formatted = ZflFormatter().format(input)

        assertEquals(expected, formatted)
    }

    @Test
    fun format_keeps_comma_separated_when_triggers_single_line() {
        val input = """
            flow TestFlow {
            when PaymentDeclined,PaymentFailed,PaymentVoided do releaseStock {
            emits StockReleased
            }
            }
        """.trimIndent()

        val expected = """
            flow TestFlow {
                when PaymentDeclined, PaymentFailed, PaymentVoided do releaseStock {
                    emits StockReleased
                }
            }
        """.trimIndent() + "\n"

        val formatted = ZflFormatter().format(input)

        assertEquals(expected, formatted)
    }

    @Test
    fun format_normalizes_pipe_separated_when_triggers_to_multiline() {
        val input = """
            flow TestFlow {
            when PaymentDeclined | PaymentFailed | PaymentVoided | ReservationExpired do releaseStock {
            emits StockReleased
            }
            }
        """.trimIndent()

        val expected = """
            flow TestFlow {
                when PaymentDeclined
                    | PaymentFailed
                    | PaymentVoided
                    | ReservationExpired
                do releaseStock {
                    emits StockReleased
                }
            }
        """.trimIndent() + "\n"

        val formatted = ZflFormatter().format(input)

        assertEquals(expected, formatted)
    }

    @Test
    fun format_preserves_response_signal_declarations() {
        val input = """
            flow TestFlow {
            do reserveStock {
            service Stock.StockService
            response StockUnavailable
            emits response StockReserved
            }
            }
        """.trimIndent()

        val expected = """
            flow TestFlow {
                do reserveStock {
                    service Stock.StockService
                    response StockUnavailable
                    emits response StockReserved
                }
            }
        """.trimIndent() + "\n"

        val formatted = ZflFormatter().format(input)

        assertEquals(expected, formatted)
    }

    /** spec:dsl-kotlin/zfl-language#zfl-x5, zfl-x6, zfl-x7: the new lines survive the formatter, and formatting twice changes nothing. */
    @Test
    fun format_keeps_noop_conditions_and_returns_lines() {
        val source = """
            flow F {
                view OrderView by Order.id {Order StockReservation[].orderId Payment.orderId}
                rules(Order) {
                    minimumAmount "At least 10"
                }
                start OrderCreated {}
                timer after OrderCreated "10 minutes" do expireReservation {
                    on {StockReservation: not RESERVED} noop("late fire")
                    service Catalog.InventoryService
                    call getPayment returns Payment
                    on {Payment: not none, Order: [CREATED, CONFIRMED]} noop("payment owns the end")
                    on rules(minimumAmount) noop
                    on {Order: CREATED} emits StockReleased
                    on {StockReservation: any RESERVED, Order: not any [A, B]} noop("some")
                    noop
                }
            }
        """.trimIndent() + "\n"

        val once = ZflFormatter().format(source)
        assertEquals(source, once)
        assertEquals(once, ZflFormatter().format(once))
    }

    @Test
    fun format_normalizes_spacing_of_noop_conditions() {
        val messy = """
            flow F {
            timer after A "1 minute" do c {
            on   {StockReservation:not RESERVED}   noop( "late" )
            call   getPayment   returns   Payment
            on rules( minimumAmount )   noop
            }
            }
        """.trimIndent()
        val expected = """
            flow F {
                timer after A "1 minute" do c {
                    on {StockReservation: not RESERVED} noop("late")
                    call getPayment returns Payment
                    on rules(minimumAmount) noop
                }
            }
        """.trimIndent() + "\n"

        assertEquals(expected, ZflFormatter().format(messy))
    }

    private fun withTrailingNewline(value: String): String =
        if (value.endsWith("\n")) value else "$value\n"

    private fun normalizeLineEndings(value: String): String =
        value.replace("\r\n", "\n")

    private fun normalizeForComparison(value: String): String =
        withTrailingNewline(normalizeLineEndings(value).trimEnd('\n'))
}
