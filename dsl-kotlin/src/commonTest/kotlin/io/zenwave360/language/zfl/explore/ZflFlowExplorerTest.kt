package io.zenwave360.language.zfl.explore

import io.zenwave360.language.eventflow.view.ZflToFlowGraphTransformer
import io.zenwave360.language.zfl.explore.ExplorerFixtures.authorize
import io.zenwave360.language.zfl.explore.ExplorerFixtures.explore
import io.zenwave360.language.zfl.explore.ExplorerFixtures.flow
import io.zenwave360.language.zfl.explore.ExplorerFixtures.happy
import io.zenwave360.language.zfl.explore.ExplorerFixtures.happyEnd
import io.zenwave360.language.zfl.explore.ExplorerFixtures.lineOf
import io.zenwave360.language.zfl.explore.ExplorerFixtures.parse
import io.zenwave360.language.zfl.semantic.ZflSemanticModel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.measureTime

/**
 * spec:dsl-kotlin/flow-explorer#fx-r4, spec:dsl-kotlin/flow-explorer#fx-r5, spec:dsl-kotlin/flow-explorer#fx-r7,
 * spec:dsl-kotlin/flow-explorer#fx-r10 and spec:dsl-kotlin/flow-explorer#fx-r11: the explorer runs every order of the
 * deliveries and timers of one instance, and answers with a state graph and a JSON result.
 */
class ZflFlowExplorerTest {

    private val timer = """
        timer after OrderPlaced "10 minutes" unless PaymentAuthorized, PaymentDeclined do cancelOrder {
            service Shop.OrderService
            emits OrderExpired
        }
    """

    private val timerEnd = happyEnd + "\nexpired: OrderExpired { Order: CANCELLED }"

    private fun happyFlow() = explore(flow(happy, happyEnd)).starts.single()

    @Test
    fun aSequenceWithABranchByOutcomeIsAStateGraphWithOneStateAtRestPerOutcome() {
        val start = happyFlow()
        assertEquals(ZflExplorationResult.EXPLORED, start.result)
        assertEquals(false, start.checksRun)
        assertEquals(emptyList(), start.incomplete)
        // start, placeOrder, then authorizePayment's two outcomes, each followed by its policy; the two ends are at rest
        assertEquals(7, start.states.size)
        assertEquals(6, start.steps.size)
        assertEquals(
            listOf(
                mapOf("Order" to "CANCELLED", "Payment" to "DECLINED", "Notification" to "[SENT]"),
                mapOf("Order" to "CONFIRMED", "Payment" to "CAPTURED", "Notification" to "[SENT]"),
            ),
            start.atRest.map { it.members },
        )
        assertEquals(listOf(listOf("OrderCancelled"), listOf("PaymentCaptured")), start.atRest.map { it.ends })
        assertEquals(emptyList(), start.state("s0")!!.timers)
        assertEquals(listOf(ZflPendingDelivery("PlaceOrder", "placeOrder", ExplorerFixtures.lineOf(flow(happy, happyEnd), "when PlaceOrder"))), start.state("s0")!!.pending)
    }

    @Test
    fun aTraceIsTheShortestWayToAStateWithItsLinesDiffsAndTheEventFlowIdsItCrosses() {
        val zfl = flow(happy, happyEnd)
        val start = explore(zfl).starts.single()
        val declined = start.atRest.first { it.ends == listOf("OrderCancelled") }
        val trace = start.traceTo(declined.id)
        assertEquals(listOf(null, "placeOrder", "authorizePayment", "cancelOrder"), trace.map { it.step.command })
        assertEquals(listOf(ZflStepKind.START, ZflStepKind.DELIVERY, ZflStepKind.DELIVERY, ZflStepKind.DELIVERY), trace.map { it.step.kind })
        assertEquals("s0", trace.first().state)
        assertEquals(declined.id, trace.last().state)
        // every step names the state it reaches, and each starts where the one before ended
        assertEquals(trace.drop(1).map { it.step.from }, trace.dropLast(1).map { it.state })
        assertEquals(lineOf(zfl, "when PaymentDeclined do cancelOrder"), trace.last().step.line)
        assertEquals(mapOf("Payment" to "none→DECLINED"), trace[2].step.diff)
        assertEquals(listOf("PaymentDeclined"), trace[2].step.emits)
        assertEquals(mapOf("Order" to "CREATED→CANCELLED"), trace.last().step.diff)

        // the ids are the ids of the EventFlow graph, so a view can highlight them
        val graph = ZflToFlowGraphTransformer().transform(ZflSemanticModel(listOf(parse(zfl)), emptyMap(), emptyMap()))
        val nodes = graph.nodes.map { it.id }.toSet()
        val edges = graph.edges.map { it.id }.toSet()
        trace.forEach { assertTrue(nodes.containsAll(it.step.flowNodes), "${it.step.flowNodes} in $nodes") }
        trace.forEach { assertTrue(edges.containsAll(it.step.flowEdges), "${it.step.flowEdges} in $edges") }
        assertTrue("policy:OrderPlaced:authorizePayment" in trace[2].step.flowNodes)
        assertTrue("command:authorizePayment" in trace[2].step.flowNodes)
        assertTrue("event:PaymentDeclined" in trace[2].step.flowNodes)
        assertTrue("from[command:authorizePayment]to[event:PaymentDeclined]:CAUSATION" in trace[2].step.flowEdges)
    }

    @Test
    fun anOutcomeThatNamesNoStateBranchesOnEveryTargetAndSaysItChoseWithoutData() {
        val body = """
            when OrderPlaced do authorizePayment {
                service Shop.PaymentService
                @outcome(ok)
                emits PaymentOk
            }
            when PaymentOk do capturePayment {
                service Shop.PaymentService
                emits PaymentCaptured
            }
        """
        val start = explore(flow(body, "captured: PaymentCaptured { Payment: CAPTURED }")).starts.single()
        val authorizing = start.steps.filter { it.command == "authorizePayment" }
        assertEquals(
            listOf("open: authorizePayment Payment none→AUTHORIZED chosen without data", "open: authorizePayment Payment none→DECLINED chosen without data"),
            authorizing.flatMap { it.assumed },
        )
        // capturePayment leaves only AUTHORIZED: from DECLINED it is silent, with no event, and the flow stops without an end
        val silent = start.steps.single { it.command == "capturePayment" && it.assumed.isNotEmpty() }
        assertEquals(listOf("outsideFrom: capturePayment on Payment in DECLINED; no state change, no event"), silent.assumed)
        assertEquals(emptyList(), silent.emits)
        assertEquals(setOf(listOf("PaymentCaptured"), emptyList()), start.atRest.map { it.ends }.toSet())
    }

    @Test
    fun aTimerFiresBeforeAnyLaterStepWhileArmedAndAnUnlessEventDisarmsItAtomically() {
        val zfl = flow(happy + timer, timerEnd)
        val start = explore(zfl).starts.single()
        assertEquals(ZflExplorationResult.EXPLORED, start.result)
        val armed = start.states.filter { it.timers.isNotEmpty() }
        assertTrue(armed.isNotEmpty())
        assertEquals(listOf("cancelOrder after OrderPlaced"), armed.first().timers)
        // the timer fires in a step of its own, before authorizePayment, and the policies go on after it
        val fired = start.steps.filter { it.kind == ZflStepKind.TIMER }
        assertTrue(fired.isNotEmpty())
        assertTrue(fired.all { it.command == "cancelOrder" && it.trigger == "OrderPlaced" && it.emits == listOf("OrderExpired") })
        assertEquals(lineOf(zfl, "timer after OrderPlaced"), fired.first().line)
        // PaymentAuthorized and PaymentDeclined disarm it in the step that emits them
        start.steps.filter { "PaymentAuthorized" in it.emits || "PaymentDeclined" in it.emits }.forEach {
            assertEquals(emptyList(), start.state(it.to)!!.timers, "after ${it.emits}")
        }
        // a timer fires at most once
        assertTrue(start.steps.none { it.kind == ZflStepKind.TIMER && start.state(it.to)!!.timers.isNotEmpty() })
        assertTrue(start.atRest.any { "OrderExpired" in it.ends })
        assertTrue(start.atRest.all { it.timers.isEmpty() && it.pending.isEmpty() })
    }

    @Test
    fun aBracketsMemberIsAMultisetOfInstanceStates() {
        val notify = """
            when OrderConfirmed do notifyCustomer {
                service Shop.NotificationService
                @outcome(sent)
                emits CustomerNotified
            }
            when CustomerNotified do notifyCustomer {
                service Shop.NotificationService
                emits CustomerNotifiedTwice
            }
        """
        val start = explore(
            flow(
                happy.replace("when OrderConfirmed do capturePayment", "when PaymentCaptured do capturePayment") + notify,
                "completed: CustomerNotifiedTwice { Notification: SENT }\ncancelled: OrderCancelled { Notification: none }",
            ),
        ).starts.single()
        val members = start.atRest.map { it.members.getValue("Notification") }
        // the instances are in no order: a multiset
        assertEquals(setOf("[SENT, SENT]", "[FAILED, SENT]", "none"), members.toSet())
        assertEquals(ZflExplorationResult.EXPLORED, start.result)
    }

    @Test
    fun reachingTheStateCapStopsTheStartAsIncompleteAndTheGraphSaysItWasCut() {
        val exploration = explore(flow(happy, happyEnd), Semantics(stateCap = 3))
        val start = exploration.starts.single()
        assertEquals(ZflExplorationResult.INCOMPLETE, start.result)
        assertEquals(listOf(ZflIncompleteReason("stateCap", "stopped at 3 states")), start.incomplete)
        assertEquals(3, start.states.size)
        assertEquals(true, start.cut)
        assertEquals(mapOf("stateCap" to "3"), exploration.semantics)
        val graph = Json.parseToJsonElement(start.graphJson("OrderFlow", exploration.semantics)).jsonObject
        assertEquals("true", graph.getValue("cut").jsonPrimitive.content)
        assertEquals("false", graph.getValue("complete").jsonPrimitive.content)
        // a state in the queue when the search stopped has no successors in the graph
        assertEquals(false, start.states.last().expanded)
        // the state being expanded when the cap was hit is not expanded either: not all its successors were generated
        assertEquals(false, start.states[1].expanded)
        assertEquals(true, start.states[0].expanded)
        assertTrue(start.steps.all { start.state(it.to) != null })
    }

    @Test
    fun anAndJoinAndAnAsyncCallAreExploredAndDoNotMakeTheStartIncomplete() {
        val join = """
            when PaymentAuthorized and OrderPlaced do confirmOrder {
                service Shop.OrderService
                emits OrderConfirmed
            }
        """
        val joined = flow(authorize + join, "confirmed: OrderConfirmed")
        val start = explore(joined).starts.single()
        assertEquals(emptyList(), start.incomplete)
        assertTrue(start.atRest.any { it.ends == listOf("OrderConfirmed") && it.members["Order"] == "CONFIRMED" })
        assertEquals(setOf(lineOf(joined, "when PaymentAuthorized and OrderPlaced")), start.steps.filter { it.command == "confirmOrder" }.map { it.line }.toSet())

        val async = """
            when PaymentAuthorized do confirmOrder {
                service Shop.OrderService
                async call notifyCustomer
            }
            do notifyCustomer {
                service Shop.NotificationService
                emits CustomerNotified
            }
        """
        val asynced = explore(flow(authorize + async, "confirmed: CustomerNotified")).starts.single()
        assertEquals(emptyList(), asynced.incomplete)
        // the notification is sent or failed: two steps from the state the call was sent in
        val called = asynced.steps.filter { it.kind == ZflStepKind.ASYNC_CALL }
        assertEquals(setOf(listOf("CustomerNotified")), called.map { it.emits }.toSet())
        assertEquals(setOf<String?>("notifyCustomer"), called.map { it.command }.toSet())
        called.forEach { assertNotNull(it.line) }
    }

    @Test
    fun aSwitchValueThisVersionDoesNotRunAndAFlowWithoutViewAndImplicitViewOffAreIncomplete() {
        val unsupported = explore(flow(happy, happyEnd), Semantics(chainedCall = ChainedCall.SAME_STEP_EXIT)).starts.single()
        assertEquals(ZflExplorationResult.INCOMPLETE, unsupported.result)
        assertEquals("chainedCall=sameStepExit is not explored by this version", unsupported.incomplete.single().detail)

        val noView = flow(happy, happyEnd, view = "")
        assertEquals(ZflExplorationResult.EXPLORED, explore(noView).starts.single().result)
        val off = explore(noView, Semantics(implicitView = ImplicitView.OFF)).starts.single()
        assertEquals(ZflExplorationResult.INCOMPLETE, off.result)
        assertEquals("noView", off.incomplete.single().kind)
    }

    @Test
    fun aFlowWithoutAViewExploresTheAggregatesItsCommandsChange() {
        val exploration = explore(flow(happy, happyEnd, view = ""))
        assertNull(exploration.view)
        assertEquals(listOf("Order", "Payment"), exploration.members)
        assertTrue(exploration.notes.first().startsWith("No view: the members are"))
        assertEquals(setOf("CANCELLED", "CONFIRMED"), exploration.starts.single().atRest.map { it.members.getValue("Order") }.toSet())
    }

    @Test
    fun atLeastOnceDeliveryAddsADuplicateOfEveryEventAndTheSwitchIsPrintedInTheResult() {
        val default = happyFlow()
        val twice = explore(flow(happy, happyEnd), Semantics(delivery = Delivery.AT_LEAST_ONCE))
        assertTrue(twice.starts.single().states.size > default.states.size)
        assertEquals(mapOf("delivery" to "atLeastOnce"), twice.semantics)
        assertTrue(""""semantics":{"delivery":"atLeastOnce"}""" in twice.toJson())
        // a second authorizePayment finds the payment created already: silent, and said
        assertTrue(twice.starts.single().steps.any { step -> step.assumed.any { it.startsWith("createWhenExists: authorizePayment on Payment in") } })
        assertTrue(default.steps.none { it.assumed.any { text -> text.startsWith("createWhenExists") } })
    }

    private val chainZdl = """
        @aggregate
        @lifecycle(field: status, initial: FAILED)
        entity Payment {
            orderId String required unique
            status PaymentStatus
        }
        enum PaymentStatus { FAILED, REQUESTED, AUTHORIZED, VOIDED }
        input OrderInput { orderId String }
        service PaymentService for (Payment) {
            @transition(from: FAILED, to: REQUESTED)
            @transition(from: REQUESTED, to: AUTHORIZED)
            reauthorizePayment(OrderInput) Payment
            @transition(from: REQUESTED, to: VOIDED)
            voidPayment(OrderInput) Payment
        }
    """

    /** Rows run one after another only when asked for: a call takes one (spec:dsl-kotlin/flow-explorer#fx-g9). */
    private val steps = Semantics(rowChaining = RowChaining.STEPS)

    private val chainZfl = """
        systems { Shop { service PaymentService { commands: reauthorizePayment, voidPayment } } }
        flow RetryFlow {
            view RetryView by Payment.orderId { Payment }
            start Retry { orderId String }
            when Retry do reauthorizePayment {
                service Shop.PaymentService
                emits RetryDone
            }
            end { done: RetryDone }
        }
    """

    @Test
    fun rowsThatChainRunInSeparateStepsWhenAskedForAndTheEventsComeWithTheLastOne() {
        val start = explore(chainZfl, steps, chainZdl).starts.single()
        assertEquals("AUTHORIZED", start.atRest.single().members["Payment"])
        val trace = start.traceTo(start.atRest.single().id)
        assertEquals(listOf(ZflStepKind.START, ZflStepKind.DELIVERY, ZflStepKind.CONTINUATION), trace.map { it.step.kind })
        // the first step saves REQUESTED and emits nothing; the continuation saves AUTHORIZED and emits the command's event
        assertEquals(listOf(emptyList(), listOf("RetryDone")), trace.drop(1).map { it.step.emits })
        assertEquals(mapOf("Payment" to "FAILED→REQUESTED"), trace[1].step.diff)
        assertEquals(mapOf("Payment" to "REQUESTED→AUTHORIZED"), trace[2].step.diff)
        assertEquals("reauthorizePayment", trace[2].step.command)
        // the state in between has work pending, so it is not at rest
        val between = start.state(trace[1].state)!!
        assertEquals(listOf("reauthorizePayment on Payment (REQUESTED)"), between.continuations)
        assertTrue(!between.atRest)
        assertEquals(mapOf("rowChaining" to "steps"), explore(chainZfl, steps, chainZdl).semantics)
    }

    @Test
    fun byDefaultACallTakesOneRowAndChainedRunsAllInOneStep() {
        val alternatives = explore(chainZfl, zdl = chainZdl)
        assertEquals("REQUESTED", alternatives.starts.single().atRest.single().members["Payment"])
        assertTrue(alternatives.starts.single().steps.none { it.kind == ZflStepKind.CONTINUATION })
        assertEquals(emptyMap(), alternatives.semantics)
        val chained = explore(chainZfl, Semantics(rowChaining = RowChaining.CHAINED), chainZdl)
        assertEquals("AUTHORIZED", chained.starts.single().atRest.single().members["Payment"])
        assertTrue(chained.starts.single().steps.none { it.kind == ZflStepKind.CONTINUATION })
        assertEquals(mapOf("rowChaining" to "chained"), chained.semantics)
    }

    @Test
    fun aTimerCanFireBetweenTheRowsAndTheContinuationFindsTheMemberMovedOn() {
        val zfl = chainZfl.replace(
            "end { done: RetryDone }",
            """
            timer after Retry "1 minutes" do voidPayment {
                service Shop.PaymentService
                emits PaymentVoided
            }
            end {
                done: RetryDone { Payment: AUTHORIZED }
                voided: PaymentVoided { Payment: VOIDED }
            }
            """,
        )
        val start = explore(zfl, steps, chainZdl, enabled = setOf("E5")).starts.single()
        // the timer fires while the payment is in flight (REQUESTED), voids it, and the continuation finds it VOIDED
        val interleaved = start.steps.filter { it.kind == ZflStepKind.TIMER }.filter { start.state(it.from)!!.continuations.isNotEmpty() }
        assertTrue(interleaved.isNotEmpty())
        assertTrue(interleaved.all { it.diff == mapOf("Payment" to "REQUESTED→VOIDED") })
        val lost = start.findings.single { it.message.startsWith("the next row of reauthorizePayment found Payment in VOIDED") }
        assertEquals(ZflStepKind.CONTINUATION, lost.trace.last().step.kind)
        assertEquals(emptyList(), lost.trace.last().step.emits)
        // without interleaving the payment ends AUTHORIZED, and the voided outcome never carries the command's event
        assertTrue(start.atRest.any { it.members["Payment"] == "AUTHORIZED" })
    }

    @Test
    fun theGraphJsonCarriesTheContinuationStateAndEdge() {
        val start = explore(chainZfl, steps, chainZdl).starts.single()
        val graph = Json.parseToJsonElement(start.graphJson("RetryFlow")).jsonObject
        val edges = graph["edges"]!!.jsonArray.map { it.jsonObject }
        assertTrue(edges.any { it["kind"]!!.jsonPrimitive.content == "continuation" && it["command"]!!.jsonPrimitive.content == "reauthorizePayment" })
        val nodes = graph["nodes"]!!.jsonArray.map { it.jsonObject }
        assertTrue(nodes.any { "continuations" in it && !it["atRest"]!!.jsonPrimitive.content.toBoolean() })
    }

    @Test
    fun aChainThatLoopsBackStopsAtTheRowsAlreadyRun() {
        val zdl = chainZdl.replace(
            "@transition(from: REQUESTED, to: AUTHORIZED)",
            "@transition(from: REQUESTED, to: FAILED)",
        )
        val start = explore(chainZfl, steps, zdl).starts.single()
        // FAILED → REQUESTED → FAILED: each row runs once, the chain does not go round again
        assertEquals("FAILED", start.atRest.single().members["Payment"])
        assertEquals(1, start.steps.count { it.kind == ZflStepKind.CONTINUATION })
    }

    @Test
    fun aRetryLoopIsBoundedByRetryBoundAndTheDroppedDeliveryIsSaid() {
        val zdl = """
            @aggregate
            @lifecycle(field: status, initial: PENDING)
            entity Job {
                jobId String required unique
                status JobStatus
            }
            enum JobStatus { PENDING, FAILED }
            input JobInput { jobId String }
            service JobService for (Job) {
                @transition(from: [PENDING, FAILED], to: FAILED)
                runJob(JobInput) Job
            }
        """
        val zfl = """
            systems { Shop { service JobService { commands: runJob } } }
            flow JobFlow {
                view JobView by Job.jobId { Job }
                start StartJob { jobId String }
                when StartJob, JobFailed do runJob {
                    service Shop.JobService
                    emits JobFailed
                }
                end { failed: JobFailed }
            }
        """
        // no outcome leaves the cycle: past the bound the delivery has no step, and no rest is made up for it
        val start = explore(zfl, zdl = zdl).starts.single()
        assertEquals(ZflExplorationResult.INCOMPLETE, start.result)
        assertEquals("retryBound", start.incomplete.single().kind)
        assertEquals(0, start.atRest.size)
        assertTrue(start.states.last().pending.isNotEmpty())
        // with a bound of 3 the loop runs one more time
        val three = explore(zfl, Semantics(retryBound = 3), zdl)
        assertEquals(start.states.size + 1, three.starts.single().states.size)
        assertEquals(mapOf("retryBound" to "3"), three.semantics)
    }

    @Test
    fun theGraphJsonHasNodesAndEdgesWithStableIdsAndSaysTheChecksDidNotRun() {
        val exploration = explore(flow(happy, happyEnd))
        val graph = Json.parseToJsonElement(exploration.starts.single().graphJson("OrderFlow", exploration.semantics, pretty = true)).jsonObject
        assertEquals("not run", graph.getValue("checks").jsonPrimitive.content)
        assertEquals("true", graph.getValue("complete").jsonPrimitive.content)
        val nodes = graph.getValue("nodes").jsonArray
        assertEquals((0 until 7).map { "s$it" }, nodes.map { it.jsonObject.getValue("id").jsonPrimitive.content })
        val node = nodes[1].jsonObject
        assertEquals(setOf("id", "members", "pending", "timers", "ends", "atRest", "expanded"), node.keys)
        assertEquals("OrderPlaced", node.getValue("pending").jsonArray.single().jsonObject.getValue("event").jsonPrimitive.content)
        val edges = graph.getValue("edges").jsonArray
        assertEquals(6, edges.size)
        val first = edges.first().jsonObject
        assertEquals("s0", first.getValue("from").jsonPrimitive.content)
        assertEquals("s1", first.getValue("to").jsonPrimitive.content)
        assertEquals("delivery", first.getValue("kind").jsonPrimitive.content)
        assertEquals("placeOrder", first.getValue("command").jsonPrimitive.content)
        // a state at rest has a verdict, unknown until the checks run
        assertTrue(nodes.filter { it.jsonObject.getValue("atRest").jsonPrimitive.content == "true" }.all { "verdict" in it.jsonObject })
    }

    @Test
    fun theResultJsonCarriesSemanticsSummaryAndATracePerStateAtRest() {
        val exploration = explore(flow(happy, happyEnd))
        val json = Json.parseToJsonElement(exploration.toJson()).jsonObject
        assertEquals("OrderFlow", json.getValue("flow").jsonPrimitive.content)
        assertEquals(JsonObject(emptyMap()), json.getValue("semantics"))
        val start = json.getValue("starts").jsonArray.single().jsonObject
        assertEquals("explored", start.getValue("result").jsonPrimitive.content)
        assertEquals("not run", start.getValue("checks").jsonPrimitive.content)
        val summary = start.getValue("summary").jsonObject
        assertEquals("7", summary.getValue("states").jsonPrimitive.content)
        assertEquals("6", summary.getValue("transitions").jsonPrimitive.content)
        assertEquals("2", summary.getValue("atRest").jsonPrimitive.content)
        assertEquals("null", summary.getValue("good").jsonPrimitive.content)
        assertEquals(JsonArray(emptyList()), start.getValue("findings"))
        val rest = start.getValue("atRest").jsonArray.first().jsonObject
        val step = rest.getValue("trace").jsonArray[2].jsonObject
        assertEquals(setOf("state", "kind", "command", "trigger", "line", "emits", "diff", "chosen", "flowNodes", "flowEdges"), step.keys)
    }

    @Test
    fun aCheckPlugsInAndTurnsTheAnswerIntoOkOrViolationsWithTheTraceOfItsState() {
        val noCancelled = ZflExplorationCheck { start ->
            start.atRest.filter { it.members["Order"] == "CANCELLED" }.map { ZflCheckFinding("X1", "cancelled order", 45, it.id) }
        }
        val violated = explore(flow(happy, happyEnd), checks = listOf(noCancelled)).starts.single()
        assertEquals(ZflExplorationResult.VIOLATIONS, violated.result)
        assertEquals(true, violated.checksRun)
        assertEquals(listOf(null, "placeOrder", "authorizePayment", "cancelOrder"), violated.findings.single().trace.map { it.step.command })
        val ok = explore(flow(happy, happyEnd), checks = listOf(ZflExplorationCheck { emptyList() })).starts.single()
        assertEquals(ZflExplorationResult.OK, ok.result)
        // incomplete is never ok
        val capped = explore(flow(happy, happyEnd), Semantics(stateCap = 2), checks = listOf(ZflExplorationCheck { emptyList() }))
        assertEquals(ZflExplorationResult.INCOMPLETE, capped.starts.single().result)
    }

    @Test
    fun theSameInputGivesTheSameIdsAndByteIdenticalJson() {
        val zfl = flow(happy + timer, timerEnd)
        val one = explore(zfl)
        val two = explore(zfl)
        assertEquals(one.toJson(), two.toJson())
        assertEquals(one.starts.single().graphJson("OrderFlow"), two.starts.single().graphJson("OrderFlow"))
        assertEquals(one.starts.single().states.map { it.id }, two.starts.single().states.map { it.id })
    }

    /** The same text on the JVM and on JS: this test runs on both, with the same digests (spec:dsl-kotlin/flow-explorer#fx-r5). */
    @Test
    fun theJsonIsTheSameOnEveryPlatform() {
        val exploration = explore(flow(happy + timer, timerEnd), Semantics(delivery = Delivery.AT_LEAST_ONCE))
        val result = exploration.toJson()
        val graph = exploration.starts.single().graphJson("OrderFlow", exploration.semantics)
        assertEquals(PARITY_RESULT, digest(result), "result of ${result.length} chars")
        assertEquals(PARITY_GRAPH, digest(graph), "graph of ${graph.length} chars")
        val race = explore(flow(happy + timer, timerEnd), Semantics(delivery = Delivery.AT_LEAST_ONCE, unlessRace = true))
        assertEquals(PARITY_GRAPH_RACE, digest(race.starts.single().graphJson("OrderFlow", exploration.semantics)))
    }

    @Test
    fun aFlowOfArcadiaSizeExploresInUnderASecond() {
        val zfl = flow(happy + timer, timerEnd)
        val spent = measureTime { explore(zfl, Semantics(delivery = Delivery.AT_LEAST_ONCE)) }
        assertTrue(spent.inWholeMilliseconds < 1000, "took $spent")
    }

    @Test
    fun semanticsOfOverridesSwitchesByNameAndRejectsWhatDoesNotExist() {
        val semantics = Semantics.of(mapOf("delivery" to "atLeastOnce", "stateCap" to "10", "rowChaining" to "chained"))
        assertEquals(Delivery.AT_LEAST_ONCE, semantics.delivery)
        assertEquals(mapOf("delivery" to "atLeastOnce", "rowChaining" to "chained", "stateCap" to "10"), semantics.differences())
        assertEquals(emptyMap(), Semantics.DEFAULT.differences())
        assertEquals("true", Semantics.DEFAULT.values().getValue("atomicCommand"))
        assertEquals("100000", Semantics.DEFAULT.values().getValue("stateCap"))
        assertEquals("8", Semantics.DEFAULT.values().getValue("callDepth"))
        assertFailsWith<IllegalArgumentException> { Semantics.of(mapOf("delivery" to "never")) }
        assertFailsWith<IllegalArgumentException> { Semantics.of(mapOf("atomicCommand" to "false")) }
    }

    private fun digest(text: String): String {
        var hash = 0x811c9dc5L
        text.forEach { char ->
            hash = (hash xor char.code.toLong()) and 0xffffffffL
            hash = (hash * 0x01000193L) and 0xffffffffL
        }
        return hash.toString(16)
    }

    private companion object {
        const val PARITY_RESULT = "b154020d"
        const val PARITY_GRAPH = "4c524d59"
        const val PARITY_GRAPH_RACE = "bccc79e7"
    }
}
