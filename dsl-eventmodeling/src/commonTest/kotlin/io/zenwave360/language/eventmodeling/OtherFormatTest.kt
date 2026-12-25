package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.emlang.EmlangReader
import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.lint.ZflFile
import io.zenwave360.language.eventmodeling.model.EventModel
import io.zenwave360.language.eventmodeling.model.EventModelBlock
import io.zenwave360.language.eventmodeling.model.EventModelField
import io.zenwave360.language.eventmodeling.model.EventModelFlow
import io.zenwave360.language.eventmodeling.model.EventModelGraph
import io.zenwave360.language.eventmodeling.model.EventModelPattern
import io.zenwave360.language.eventmodeling.model.EventModelPlace
import io.zenwave360.language.eventmodeling.model.EventModelReader
import io.zenwave360.language.eventmodeling.model.EventModelReading
import io.zenwave360.language.eventmodeling.model.EventModelSlice
import io.zenwave360.language.eventmodeling.model.EventModelTriggerKind
import io.zenwave360.language.eventmodeling.model.ZdlReference
import io.zenwave360.language.source.SourceRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * An invented format with its flows stated and without services, one thing per line:
 * `slice Name`, `<id> <kind> <name> <field:Type[]?>...` and `<id> -> <id>`. An id is of its slice.
 */
private class ArrowsReader : EventModelReader {
    override val format = "arrows"
    override fun acceptsName(fileName: String) = fileName.endsWith(".arrows")
    override fun recognises(text: String) = text.startsWith("slice ")

    override fun read(fileName: String, text: String): EventModelReading {
        val slices = mutableListOf<EventModelSlice>()
        val references = mutableMapOf<String, ZdlReference>()
        text.lines().forEachIndexed { index, line ->
            val words = line.trim().split(" ")
            fun place(word: String) = (line.indexOf(" $word") + 2).let { EventModelPlace(SourceRef(fileName, index + 1, it), it + word.length) }
            if (words[0] == "slice") {
                slices += EventModelSlice(words[1], emptyList(), emptyList(), place(words[1]))
                return@forEachIndexed
            }
            val slice = slices.removeLast()
            val id = "${slice.name}/${words[0]}"
            if (words[1] == "->") {
                slices += slice.copy(flows = slice.flows + EventModelFlow(id, "${slice.name}/${words[2]}", place("->")))
                return@forEachIndexed
            }
            val place = place(words[2])
            val context = words[2].substringBefore('.', "").ifEmpty { null }
            val name = words[2].substringAfter('.')
            val fields = words.drop(3).map { word ->
                val type = word.substringAfter(':')
                EventModelField(word.substringBefore(':'), type.removeSuffix("?").removeSuffix("[]"), "[]" in type, type.endsWith("?"), place(word))
            }.ifEmpty { null }
            val block = when (words[1]) {
                "person" -> EventModelBlock.Trigger(id, name, EventModelTriggerKind.PERSON, context, fields, place)
                "automation" -> EventModelBlock.Trigger(id, name, EventModelTriggerKind.AUTOMATION, null, fields, place)
                "system" -> EventModelBlock.Trigger(id, name, EventModelTriggerKind.EXTERNAL, null, fields, place)
                "command" -> EventModelBlock.Command(id, name, context, fields, place)
                "view" -> EventModelBlock.View(id, name, context, fields, place)
                else -> EventModelBlock.Event(id, name, context, words[1] == "external-event", fields, place)
            }
            if (block !is EventModelBlock.Trigger && context != null) references[id] = ZdlReference(context, null, name)
            slices += slice.copy(blocks = slice.blocks + block)
        }
        return EventModelReading(EventModel(format, fileName, slices, emptyList()), references, emptyList())
    }
}

/** spec:flows/event-modeling#em-r2: another format is another reader, and no check changes. */
class OtherFormatTest {

    private val modeling = EventModeling(listOf(EmlangReader(), ArrowsReader()))

    /** One pattern in each slice, and three mistakes: a type, an event that is not emitted and one that does not exist. */
    private val arrows = """
        slice Place
          screen person Clerk.Orders
          place command Shop.placeOrder sku:Long quantity:Integer note:String?
          placed event Shop.OrderPlaced
          screen -> place
          place -> placed
        slice See
          placed event Shop.OrderPlaced
          orders view Shop.listOrders
          placed -> orders
        slice Cancel
          screen person Clerk.Orders
          cancel command Shop.cancelOrder
          cancelled event Shop.OrderShipped
          screen -> cancel
          cancel -> cancelled
        slice Pay
          placed event Shop.OrderPlaced
          payer automation Payer
          take command Bank.takePayment
          taken event Bank.PaymentTaken
          placed -> payer
          payer -> take
          take -> taken
        slice Confirm
          taken event Bank.PaymentTaken
          confirmer automation Confirmer
          confirm command Shop.confirmOrder
          confirmed event Shop.OrderConfirmed
          taken -> confirmer
          confirmer -> confirm
          confirm -> confirmed
        slice Refund
          gateway system Gateway
          refund command Bank.refund
          refunded event Bank.PaymentReturned
          gateway -> refund
          refund -> refunded
    """.trimIndent()

    private val emlang = """
        slices:
          Place and see:
            - t: Clerk/Orders
            - c: Shop/OrderService.placeOrder
              props: { sku: Long, quantity: Integer, note: String }
            - e: Shop/OrderPlaced
            - v: Shop/OrderService.listOrders
          Cancel:
            - t: Clerk/Orders
            - c: Shop/OrderService.cancelOrder
            - e: Shop/OrderShipped
          Pay and confirm:
            - e: Shop/OrderPlaced
            - c: Bank/PaymentService.takePayment
            - e: Bank/PaymentTaken
            - c: Shop/OrderService.confirmOrder
            - e: Shop/OrderConfirmed
          Refund:
            - c: Bank/PaymentService.refund
            - e: Bank/PaymentReturned
    """.trimIndent()

    /** The rule of each finding and what it is about, without module or service. */
    private fun findings(file: String, text: String, zfls: List<ZflFile> = emptyList(), zdls: List<ZdlFile> = Fixture.zdls): List<String> =
        modeling.check(file, text, zdls, zfls).findings.map { finding ->
            val about = text.lines()[finding.sourceRef.line - 1].substring(finding.sourceRef.column - 1, finding.endColumn - 1)
            "${finding.ruleId} ${about.substringBefore(':').substringAfterLast('/').substringAfterLast('.')}"
        }

    @Test
    fun theSameProcessHasTheSameFindings() {
        val expected = listOf(
            "em.input-not-shown placeOrder", "em.input-type sku", "em.event-not-emitted OrderShipped", "em.belongs-in-zfl confirmOrder", "em.event-missing PaymentReturned",
        )
        assertEquals(expected, findings("a.arrows", arrows))
        assertEquals(expected, findings("a.em.yaml", emlang))

        val flow = """
            systems {
                Shop { service OrderService { commands: confirmOrder } }
                Bank { service PaymentService { commands: takePayment } }
            }
            flow Payment {
                when OrderPlaced do takePayment { service Bank.PaymentService emits PaymentTaken }
                when PaymentTaken do confirmOrder { service Shop.OrderService emits OrderConfirmed }
                end { completed: OrderConfirmed }
            }
        """
        val zfls = listOf(ZflFile("payment.zfl", flow))
        assertEquals(expected - "em.belongs-in-zfl confirmOrder", findings("a.arrows", arrows, zfls))
        assertEquals(expected - "em.belongs-in-zfl confirmOrder", findings("a.em.yaml", emlang, zfls))
    }

    private fun patterns(file: String, text: String): List<List<EventModelPattern>> {
        val model = modeling.read(file, text).model!!
        val graph = EventModelGraph(model)
        return model.slices.map { slice -> slice.blocks.mapNotNull(graph::patternOf) }
    }

    /** spec:flows/event-modeling#em-r14 */
    @Test
    fun thePatternsComeFromTheFlowsHoweverTheSlicesAreCut() {
        val change = EventModelPattern.STATE_CHANGE
        val view = EventModelPattern.STATE_VIEW
        val automation = EventModelPattern.AUTOMATION
        assertEquals(listOf(listOf(change), listOf(view), listOf(change), listOf(automation), listOf(automation), listOf(EventModelPattern.TRANSLATION)), patterns("a.arrows", arrows))
        // Emlang cannot say that a system from outside asks for the refund
        assertEquals(listOf(listOf(change, view), listOf(change), listOf(automation, automation), emptyList()), patterns("a.em.yaml", emlang))

        val others = """
            slice FromAView
              orders view Shop.listOrders
              payer automation Payer
              take command Bank.takePayment
              orders -> payer
              payer -> take
            slice FromOutside
              taken external-event Gateway.Taken
              confirm command Shop.confirmOrder
              taken -> confirm
        """.trimIndent()
        assertEquals(listOf(listOf(automation), listOf(EventModelPattern.TRANSLATION)), patterns("a.arrows", others))
    }

    /** The order of the lines says nothing when the flows are stated. */
    @Test
    fun theOrderOfTheBlocksMeansNothingToTheChecks() {
        fun reversed(slice: String) = slice.lines().let { lines -> (lines.take(1) + lines.drop(1).reversed()).joinToString("\n") }
        val text = arrows.split("\nslice ").joinToString("\nslice ", transform = ::reversed)
        assertEquals(findings("a.arrows", arrows).toSet(), findings("a.arrows", text).toSet())
    }

    /** spec:flows/event-modeling#em-r8 */
    @Test
    fun aStatedFlowHasToBeTrueAlsoWithAnotherReading() {
        val stated = """
            slice Count
              cancel command Shop.cancelOrder
              placed event Shop.OrderPlaced
              count command Shop.countOrder
              cancel -> placed
              placed -> count
        """.trimIndent()
        assertEquals(listOf("em.event-not-emitted OrderPlaced"), findings("a.arrows", stated))
        val inferred = "slices:\n  Count:\n    - c: Shop/OrderService.cancelOrder\n    - e: Shop/OrderPlaced\n    - c: Shop/OrderService.countOrder\n"
        assertEquals(emptyList(), findings("a.em.yaml", inferred))
    }

    /** spec:flows/event-modeling#em-r15 */
    @Test
    fun aNameWithoutServiceIsTheOnlyOneOfItsModule() {
        val shop = Fixture.SHOP + "\n service DeskService for (Order) { placeOrder(OrderInput) Order\n listOrders() Order[] }"
        val text = "slice A\n  a command Shop.placeOrder\n  b view Shop.listOrders\n  c command Shop.nothing\n  d view Nowhere"
        val findings = modeling.check("a.arrows", text, listOf(ZdlFile("shop.zdl", shop)))
            .findings.map { "${it.at} ${it.message}" }
        assertEquals(
            listOf(
                "ERROR em.name-ambiguous arrows a.arrows:2:13-28 Command 'placeOrder' is in several services of Shop: OrderService, DeskService.",
                "ERROR em.name-ambiguous arrows a.arrows:3:10-25 View 'listOrders' is in several services of Shop: OrderService, DeskService.",
                "ERROR em.command-missing arrows a.arrows:4:13-25 Command 'nothing' is not in any service of Shop.",
            ),
            findings,
        )
    }

    @Test
    fun theFormatsKnownAreInTheError() {
        assertTrue(modeling.isEventModel("a.arrows") && modeling.isEventModel("a.em.yaml"))
        assertTrue(modeling.read("a.arrows", "?").findings.single().message.endsWith("The formats known are: emlang, arrows."))
    }

    /** spec:flows/event-modeling#em-r10: only the inferred flows are narrowed to the event that a command reacts to. */
    @Test
    fun aStatedFlowAlwaysCountsInAChain() {
        val stated = """
            slice Count
              placed event Shop.OrderPlaced
              count command Shop.countOrder
              counted event Shop.OrderCounted
              taken event Bank.PaymentTaken
              confirm command Shop.confirmOrder
              placed -> count
              count -> counted
              counted -> confirm
              taken -> confirm
        """.trimIndent()
        assertEquals(listOf("em.belongs-in-zfl confirmOrder"), findings("a.arrows", stated))
        val inferred = listOf("e: Shop/OrderPlaced", "c: Shop/OrderService.countOrder", "e: Shop/OrderCounted", "e: Bank/PaymentTaken", "c: Shop/OrderService.confirmOrder")
        assertEquals(emptyList(), findings("a.em.yaml", "slices:\n  Count:\n" + inferred.joinToString("\n") { "    - $it" }))
    }
}
