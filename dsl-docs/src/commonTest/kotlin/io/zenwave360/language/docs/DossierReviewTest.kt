package io.zenwave360.language.docs

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The dossier on small models: flows with joins, timers and several starts, and names that repeat. */
class DossierReviewTest {
    private val docs = DslDocs()

    private fun zdl(path: String, text: String) = DocsSource(SourceKind.ZDL, path, text.trimIndent())
    private fun zfl(path: String, text: String) = DocsSource(SourceKind.ZFL, path, text.trimIndent())
    private fun useCase(path: String, links: String) = DocsSource(
        SourceKind.USE_CASE, path, "# $path\n\n- **Actor:** Ann\n- **Goal:** g\n- **Outcomes:**\n  - e\n- **Model:** $links\n",
    )
    private fun input(vararg sources: DocsSource) = DossierInput(sources.toList())
    private fun messages(dossier: Dossier): List<String> = dossier.problems.map { "${it.source}: ${it.message}" }

    private fun DossierInput.with(path: String, content: String) = copy(sources = sources.map { if (it.path == path) it.copy(content = content) else it })

    // ---- flows, dos-r9 -----------------------------------------------------------------------

    private val steps = """
        @aggregate entity O { a String }
        service S for (O) {
            a(id) withEvents E1
            b(id) withEvents E2
            c(id) withEvents E3
            d(id) withEvents E4
            t(id) withEvents E5
            z(id) withEvents Fin
        }
        event E1 {}
        event E2 {}
        event E3 {}
        event E4 {}
        event E5 {}
        event Fin {}
    """

    /** The steps and the ends of a flow with the commands of [steps]. */
    private fun flow(body: String): Pair<List<String>, String> {
        val input = input(
            zdl("m.zdl", steps),
            zfl("f.zfl", "systems { @zdl(\"m.zdl\") M { service S { commands: a, b, c, d, t, z } } }\nflow F {\n${body.trimIndent()}\n}"),
        )
        val page = docs.dossier(input).content.replace("`", "")
        return section(page, "#### Happy path").lines().filter { it.isNotBlank() } to section(page, "#### Ends")
    }

    @Test
    fun aJoinWaitsForAllItsEvents() {
        val (steps, ends) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits E1 emits E2 }
            when E1 do z { service M.S emits Fin }
            when E1 and E2 do b { service M.S emits E3 }
            end { ok: Fin other: E3 }
            """,
        )
        assertEquals(listOf("1. a.", "2. z.", "Ends with ok."), steps)
        assertContains(ends, "No path of the flow gets to other.")
    }

    @Test
    fun aJoinGoesAfterTheCommandsItWaitsFor() {
        val (steps) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits E1 }
            when E1 do b { service M.S emits E2 }
            when E1 do c { service M.S emits E3 }
            when E2 and E3 do z { service M.S emits Fin }
            end { ok: Fin }
            """,
        )
        assertEquals(listOf("1. a.", "2. b.", "3. c.", "4. z.", "Ends with ok."), steps)
    }

    @Test
    fun anEndThatAnotherConsumerReachesIsTold() {
        val (steps, ends) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits E1 }
            when E1 do z { service M.S emits Fin }
            when E1 do b { service M.S emits E3 }
            when E3 do c { service M.S emits E4 }
            end { ok: Fin bad: E4 }
            """,
        )
        assertEquals(listOf("1. a.", "2. z.", "3. b.", "4. c.", "Ends with ok and bad."), steps)
        assertFalse("No path" in ends)
    }

    @Test
    fun theStepsFollowEveryConsumerToTheLast() {
        val (steps) = flow(
            """
            @actor(Bob) start Go { a String }
            when Go do a { service M.S emits E1 }
            /** side one */
            when E1 do b { service M.S emits E2 }
            /** side two */
            when E2 do c { service M.S emits E3 }
            /** last */
            when E1 do z { service M.S emits Fin }
            end { ok: Fin }
            """,
        )
        assertEquals(listOf("a", "b", "c", "z"), steps.dropLast(1).map { it.substringAfter(". ").removePrefix("**Bob**: ").substringBefore('.') }.sorted())
        assertTrue(steps.any { it.endsWith("c. side two") })
    }

    @Test
    fun everyTimerHasItsDelayAndItsPath() {
        val (_, ends) = flow(
            """
            view V by O.id { O }
            start Go { a String }
            when Go do a { service M.S emits E1 emits E2 }
            when E1 do z { service M.S emits Fin }
            timer after E1 "3 days" do t { service M.S emits E5 }
            timer after E2 "1 hour" do t { service M.S emits E5 }
            timer at O.due do c { service M.S emits E3 }
            end { ok: Fin late: E5 due: E3 }
            """,
        )
        assertFalse("No path" in ends)
    }

    @Test
    fun aTimerOfTheHappyPathHasItsDelay() {
        val (steps) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits E1 }
            /** waits */
            timer after E1 "3 days" do z { service M.S emits Fin }
            end { ok: Fin }
            """,
        )
        assertEquals(listOf("1. a.", "2. z, 3 days after E1. waits", "Ends with ok."), steps)
    }

    @Test
    fun everyStartAndEveryActorIsNamed() {
        val (steps) = flow(
            """
            @actor(Bob) start Go { a String }
            /** Ann comes. */
            @actor(Ann) start Come { a String }
            when Go do a { service M.S emits E1 }
            when Come do b { service M.S emits E1 emits E2 }
            @actor(Manager)
            when E1 do z { service M.S emits Fin }
            end { ok: Fin bad: E2 }
            """,
        )
        assertEquals(listOf("1. **Bob**: a.", "2. **Manager**: z.", "Ends with ok.", "It can also start with **Ann**: b. Ann comes."), steps)
    }

    @Test
    fun anAsyncCallIsAStep() {
        val (steps) = flow(
            """
            start Go { a String }
            when Go do a { service M.S async call b emits E1 }
            do b { service M.S emits E2 }
            when E2 do z { service M.S emits Fin }
            end { ok: Fin }
            """,
        )
        assertEquals(listOf("1. a.", "2. b.", "3. z.", "Ends with ok."), steps)
    }

    @Test
    fun aJoinWithAnEventFromOutsideRuns() {
        val (steps, ends) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits E1 }
            when E1 and Ext do z { service M.S emits Fin }
            end { ok: Fin }
            """,
        )
        assertEquals(listOf("1. a.", "2. z, which also waits for Ext.", "Ends with ok."), steps)
        assertFalse("No path" in ends)
    }

    @Test
    fun aJoinOfEventsFromOutsideIsOneAlternative() {
        val (steps, ends) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits Fin }
            when Ext and Ext2 do z { service M.S emits E3 }
            end { ok: Fin other: E3 }
            """,
        )
        assertEquals(listOf("1. a.", "Ends with ok."), steps)
        assertFalse("No path" in ends)
    }

    @Test
    fun aJoinOfTwoStartsRuns() {
        val (steps, ends) = flow(
            """
            start Go { a String }
            start Come { a String }
            when Go do a { service M.S emits E1 }
            when Come do b { service M.S emits E2 }
            when E1 and E2 do z { service M.S emits Fin }
            end { ok: Fin }
            """,
        )
        assertEquals(listOf("1. a.", "2. z, which also waits for E2.", "Ends with ok.", "It can also start with b."), steps)
        assertFalse("No path" in ends)
    }

    @Test
    fun aJoinOfOutcomesThatExcludeEachOtherNeverRuns() {
        val (steps, ends) = flow(
            """
            start Go { a String }
            start Come { a String }
            when Go, Come do a { service M.S emits E1 emits E2 }
            when E1 and E2 do z { service M.S emits Fin }
            end { ok: Fin one: E1 two: E2 }
            """,
        )
        assertContains(ends, "No path of the flow gets to ok.")
    }

    @Test
    fun aJoinOfAlternativesOfTwoCommandsIsTold() {
        val (steps, ends) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits E1 }
            when E1 do b { service M.S emits Fin emits E2 }
            when E1 do c { service M.S emits E3 emits E4 }
            when E2 and E4 do d { service M.S emits E5 }
            end { ok: Fin both: E5 }
            """,
        )
        assertEquals(listOf("1. a.", "2. b.", "3. c.", "Ends with ok."), steps)
        assertFalse("No path" in ends)
    }

    @Test
    fun aJoinIsToldWithTheAlternativeThatItWaitsFor() {
        val (steps, ends) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits E1 }
            when E1 do b { service M.S emits Fin emits E2 }
            when E1 do c { service M.S emits E3 }
            when E2 and E3 do d { service M.S emits E5 }
            end { ok: Fin late: E5 }
            """,
        )
        assertFalse("No path" in ends)
        assertEquals(listOf("1. a.", "2. b.", "3. c.", "Ends with ok."), steps)
    }

    @Test
    fun anEventOfTwoEndsGetsToBoth() {
        val (steps, ends) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits E1 emits E2 }
            when E1 do z { service M.S emits Fin }
            end { ok: Fin other: Fin bad: E2 worse: E2 }
            """,
        )
        assertEquals(listOf("1. a.", "2. z.", "Ends with ok and other."), steps)
        assertFalse("No path" in ends)
    }

    @Test
    fun twoEndEventsOfOneLineGetToBothEnds() {
        val (steps, ends) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits E1 }
            when E1 do z { service M.S emits Fin, E5 }
            end { ok: Fin bad: E5 }
            """,
        )
        assertEquals(listOf("1. a.", "2. z.", "Ends with ok and bad."), steps)
        assertFalse("No path" in ends)
    }

    @Test
    fun anAlternativeThatComesBackSaysWhere() {
        val (_, ends) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits E1 emits E2 }
            when E1, E3 do z { service M.S emits Fin }
            when E2 do b { service M.S emits E3 emits E4 }
            when E4 do c { service M.S emits E2 }
            end { ok: Fin }
            """,
        )
        assertFalse("No path" in ends)
    }

    private val two = """
        systems { @zdl("a.zdl") Alpha { service S { commands: run } } @zdl("b.zdl") Beta { service S { commands: notify } } }
        flow FirstFlow { start Go { a String } when Go do run { service Alpha.S emits Done } end { ok: Done } }
        flow SecondFlow { start Come { a String } when Come do notify { service Beta.S emits Told } end { told: Told } rules { one "Only one" } }
    """

    @Test
    fun everyFlowOfAFileIsAFlowOfTheDossier() {
        val input = input(useCase("u.md", "[a](f.zfl#FirstFlow)"), useCase("v.md", "[b](f.zfl#SecondFlow)"), zfl("f.zfl", two), alpha, beta)
        val dossier = docs.dossier(input)
        assertEquals(emptyList(), messages(dossier))
        assertEquals(listOf("### First flow", "### Second flow"), section(dossier.content, "## Flows").lines().filter { it.startsWith("### ") })
        assertContains(section(dossier.content, "### v.md"), "- **Model:** [Second flow](#second-flow)\n")
        assertEquals(listOf("Command S.notify", "Aggregate Order", "Event Told"), design(dossier.content, "v.md"))
        // A link to the file is to all its flows.
        assertContains(docs.dossier(input.with("u.md", useCase("u.md", "[a](f.zfl)").content)).content, "- **Model:** [First flow](#first-flow), [Second flow](#second-flow)\n")
    }

    // ---- systems and equal names, dos-r3, dos-r7 ---------------------------------------------

    private val alpha = zdl(
        "a.zdl",
        """
        config { title "S - Alpha" }
        apis { zdl client B "./b.zdl" asyncapi client X "./x.yml" }
        @aggregate entity Order { a String }
        service S for (Order) {
            @asyncapi(api: X, channel: "beta-told") run(id) Order withEvents Done
            @timer(api: X, channel: "each-night") notify(id) Order withEvents Told
        }
        event Done { a String }
        event Told { a String }
        """,
    )
    private val beta = zdl(
        "b.zdl",
        """
        config { title "S - Beta" }
        @aggregate entity Order { b String }
        service S for (Order) { run(id) Order withEvents Done  notify(id) Order withEvents Told }
        event Done { b String }
        @asyncapi({channel: "beta-told"})
        event Told { b String }
        """,
    )

    @Test
    fun aMissingFileOfASystemIsAWarningAndNoOtherTakesItsPlace() {
        val flow = """
            systems { @zdl("nope.zdl") Alpha { service S { commands: run } } }
            flow F { start Go { a String } when Go do run { service Alpha.S emits Done } end { ok: Done } }
        """
        val input = input(zfl("f.zfl", flow), alpha)
        assertTrue(messages(docs.dossier(input)).any { "nope.zdl" in it && "Alpha" in it })
        // Without `@zdl` the only file with the service is the one of the system.
        val byName = input.with("f.zfl", flow.trimIndent().replace("@zdl(\"nope.zdl\") ", ""))
        assertEquals(emptyList(), messages(docs.dossier(byName)))
        // With two such files it is not known which one.
        assertTrue(messages(docs.dossier(byName.copy(sources = byName.sources + beta))).any { "Alpha" in it })
    }

    @Test
    fun commandsWithOneNameInTwoSystemsAreTwo() {
        val input = input(
            useCase("u.md", "[F](f.zfl#F)"),
            zfl(
                "f.zfl",
                """
                systems { @zdl("a.zdl") Alpha { service S { commands: run, notify } } @zdl("./b.zdl") Beta { service S { commands: run, notify } } }
                flow F {
                  start Go { a String }
                  /** alpha runs */
                  when Go do run { service Alpha.S emits Done }
                  /** beta runs */
                  when Done do run { service Beta.S emits Told }
                  end { ok: Told }
                }
                """,
            ),
            alpha, beta,
        )
        val page = docs.dossier(input).content
        assertContains(page, "1. `run` (Alpha). alpha runs\n2. `run` (Beta). beta runs\n")
        assertContains(section(page, "### u.md"), "[`run`](a.zdl#L5 \"Command S.run\") (Alpha) · [`run`](b.zdl#L3 \"Command S.run\") (Beta) · ")
    }

    @Test
    fun aBlockCommandAndAMethodWithOneNameAreToldApart() {
        val model = zdl(
            "m.zdl",
            """
            aggregate Box (O) { a() withEvents Done }
            entity O { a String }
            service S for (Box) { a(id) withEvents Done }
            event Done {}
            """,
        )
        fun input(systems: String, service: String) = input(
            zfl("f.zfl", "systems { @zdl(\"m.zdl\") M { $systems } }\nflow F { start Go { a String } when Go do a { service $service emits Done } end { ok: Done } }"), model,
        )
        // The `systems` block says the service, when the command does not.
        for (known in listOf(input("service S { commands: a }", "M"), input("service S { commands: a }", "M.S"))) {
            assertEquals(emptyList(), messages(docs.dossier(known)))
        }
        val unknown = input("service T { commands: a }", "M")
        assertEquals(listOf("f.zfl: m.zdl has more than one command a: S.a, Box.a, and the flow does not say which"), messages(docs.dossier(unknown)))
    }

    @Test
    fun aCallToACommandOfAnotherSystemHasItsLink() {
        val input = input(
            zfl(
                "f.zfl",
                """
                systems { @zdl("a.zdl") Alpha { service S { commands: run } } @zdl("./b.zdl") Beta { service S { commands: notify } } }
                flow F { start Go { a String } when Go do run { service Alpha.S call Beta.S.run emits Done } end { ok: Done } }
                """,
            ),
            alpha, beta,
        )
        assertContains(docs.dossier(input).content, "1. `run` (Alpha).\n2. `run` (Beta).\n")
    }

    @Test
    fun aMethodThatTwoServicesHaveIsNamedWithItsService() {
        val model = zdl(
            "m.zdl",
            """
            @aggregate entity O { a String }
            service A for (O) { @post("/a") create(id) O withEvents E }
            service B for (O) { create(id) O withEvents E  other(id) }
            event E { a String }
            """,
        )
        val input = input(useCase("u.md", "[x](m.zdl#A.create)"), model)
        assertContains(docs.dossier(input).content, "- **Design:** [`A.create`](m.zdl#L2 \"Command A.create\") · ")
        assertContains(docs.dossier(input.copy(design = DossierDesign(commands = true))).content, "\n#### `B.create`\n")
    }

    // ---- the design --------------------------------------------------------------------------

    private val shop = zdl(
        "m.zdl",
        """
        config { title "Orders" }
        /** The block. */
        aggregate OrderAggregate (Order) {
            /** Places it. */
            placeOrder(OrderInput) withEvents OrderPlaced
            cancelOrder() withEvents OrderCancelled
        }
        entity Order { code String }
        entity Item { sku String }
        relationship OneToMany { Order{items required} to Item{order} }
        input OrderInput { code String }
        output Row { a String }
        output Fail { why String }
        service OrderService for (OrderAggregate) {
            place(OrderInput) Order | Fail | Unknown
            list() Row[]
            maybe(OrderInput?) Row?
            orders() Order[]
            names() String[]
        }
        event OrderPlaced { code String }
        event OrderCancelled { code String }
        """,
    )

    @Test
    fun theCommandsOfAnAggregateBlockAreCommands() {
        val input = input(useCase("u.md", "[x](m.zdl#OrderAggregate.placeOrder)"), shop)
        val dossier = docs.dossier(input)
        assertEquals(emptyList(), messages(dossier))
        assertEquals(listOf("Command OrderAggregate.placeOrder", "Aggregate OrderAggregate", "Event OrderPlaced"), design(dossier.content, "u.md"))
        // The name of the block brings its commands, the one of its root does not.
        fun commands(link: String) = design(docs.dossier(input(useCase("u.md", "[x](m.zdl#$link)"), shop)).content, "u.md").filter { it.startsWith("Command") }
        assertEquals(listOf("Command OrderAggregate.placeOrder", "Command OrderAggregate.cancelOrder"), commands("OrderAggregate"))
        assertEquals(emptyList(), commands("Order"))
    }

    @Test
    fun anEntityInNoAggregateIsAnElement() {
        val model = zdl(
            "m.zdl",
            """
            @aggregate entity Order { line Line }
            entity Line { a String }
            /** On its own. */
            entity Thing { a String part Part }
            entity Part { b String }
            rules (Thing) { ofThing "x" }
            service T for (Thing) { save(Thing) Thing  touch(id)  find(id) Order }
            """,
        )
        fun dossier(link: String) = docs.dossier(input(useCase("u.md", "[x](m.zdl#$link)"), model))
        fun chosen(link: String) = design(dossier(link).content, "u.md").filter { !it.startsWith("Command") }
        for (link in listOf("Thing", "Thing.a", "T.save", "T.touch")) assertEquals(listOf("Entity Thing"), chosen(link), link)
        assertEquals(listOf("Aggregate Order"), chosen("T.find"))
        // The validator wants the rules on an aggregate; the link is right.
        assertEquals(listOf("m.zdl: line 7:15: Thing is not an aggregate"), messages(dossier("Thing")))
    }

    // ---- use cases, dos-r2 -------------------------------------------------------------------

    @Test
    fun repeatedLinesAndNumberedEndsAreKept() {
        val text = "# T\n- **Actor:** Ann\n- **Actor:** Bob\n- **Goal:** g\n- **Outcomes:**\n  1. one\n  2. two\n- **Model:** [a](a.zdl#S.run)\n- **Model:** [b](a.zdl#S.notify)\n"
        val dossier = docs.dossier(input(DocsSource(SourceKind.USE_CASE, "u.md", text), alpha))
        assertEquals(emptyList(), messages(dossier))
        assertContains(dossier.content, "- **Actor:** Ann, Bob\n- **Goal:** g\n- **Outcomes:**\n  - one\n  - two\n- **Design:** [`run`](a.zdl#L5 \"Command S.run\") · [`notify`](a.zdl#L6 \"Command S.notify\") · ")
    }

    @Test
    fun theSpacesAroundALinkStay() {
        val page = docs.previewZdl("/** see [the docs](https://a.test/x) for *more* [b](https://b.test), end */\n@aggregate entity O { a String }")
        assertContains(page, "see [the docs](https://a.test/x) for *more* [b](https://b.test), end")
    }

    // ---- what is wrong -----------------------------------------------------------------------

    @Test
    fun whatIsWrongInTheSourcesIsAWarning() {
        val flow = """
            systems { @zdl("a.zdl") Alpha { service S { commands: nope } } Gamma { service T { commands: other } } }
            flow F { start Go { a String } when Go do nope { service Alpha.S emits Done } end { ok: Done } }
            flow G { start Go { a String } when Go do nope { service Alpha.S emits Done } end { ok: Done } }
        """
        val found = messages(docs.dossier(input(useCase("u.md", "[g](f.zfl#G)"), zfl("f.zfl", flow), alpha, alpha)))
        for (text in listOf("more than once", "Gamma", "has no command nope")) assertTrue(found.any { text in it }, "$text in $found")
        assertFalse(found.any { "finds nothing" in it }, "the second flow exists")
        // What is wrong in the file is told once, not once per flow.
        assertEquals(found.distinct(), found)
    }

    // ---- the aggregates of a command, dos-r7 -------------------------------------------------

    @Test
    fun aCommandBringsTheAggregatesItTouches() {
        val model = zdl(
            "m.zdl",
            """
            @aggregate @lifecycle(field: status, initial: NEW) entity Order { status Status }
            @aggregate entity Invoice { a String }
            aggregate Basket (Cart) { fill() }
            entity Cart { a String }
            enum Status { NEW(1) PAID(2) }
            rules (Order) { ofOrder "x" }
            rules (Invoice) { ofInvoice "x" }
            service S for (Order, Invoice) {
                one(id) Order
                many() Order[]
                union(id) Receipt | Invoice
                takes(Invoice)
                silent(id)
                @transition(from: NEW, to: PAID)
                pay(id)
                @transition(from: NEW, to: PAID)
                payOrder(id) Order
            }
            service Bills for (Invoice) {
                @transition(from: NEW, to: PAID)
                bill(id)
                fromOrder(id) Order
            }
            output Receipt { a String }
            """,
        )
        fun reached(vararg commands: String) = design(docs.dossier(input(useCase("u.md", commands.joinToString(", ") { "[x](m.zdl#$it)" }), model)).content, "u.md").filter { it.startsWith("Aggregate") }
        val order = listOf("Aggregate Order")
        val invoice = listOf("Aggregate Invoice")
        val both = order + invoice
        for (command in listOf("S.one", "S.many", "S.payOrder")) assertEquals(order, reached(command), command)
        for (command in listOf("S.union", "S.takes", "Bills.bill")) assertEquals(invoice, reached(command), command)
        // The model does not say. A `@transition` belongs to an aggregate by the same rule, so alone it does not say either.
        for (command in listOf("S.silent", "S.pay")) assertEquals(both, reached(command), command)
        // It changes its Invoice and returns an Order.
        assertEquals(both.toSet(), reached("Bills.fromOrder").toSet())
        assertEquals(both, reached("S.one", "S.takes"))
        assertEquals(listOf("Aggregate Basket"), reached("Basket.fill"))
    }

    @Test
    fun aProblemSaysWhatItIsAndWhereItIs() {
        val problems = docs.dossier(input(useCase("u.md", "[a](a.zdl#S.nope)"), alpha).with("a.zdl", "config { title \"S - Alpha\" } @aggr")).problems
        assertTrue(problems.any { it.severity == DossierSeverity.ERROR && it.kind == DossierProblemKind.MODEL && it.source == "a.zdl" })
        assertTrue(DossierProblem(DossierSeverity.WARNING, DossierProblemKind.LINK, "the link a.zdl#S.nope finds nothing", "u.md") in problems)
    }

    // ---- small things ------------------------------------------------------------------------

    @Test
    fun theTitleOfADecisionIsNotInItsFrontMatterNorInACodeBlock() {
        val adr = DocsSource(SourceKind.ADR, "1.md", "---\n# comment\nstatus: accepted\n---\n```\n# code\n```\n# Real title\n")
        assertContains(docs.dossier(input(adr)).content, "- Real title: [`1.md`](1.md)")
    }

    @Test
    fun aHeadingInsideAListInsideAListIsText() {
        val page = docs.previewZdl("/**\n * - - # Title\n * - 1. > quote\n */\n@aggregate entity O { a String }")
        assertContains(page, "- - \\# Title")
        assertFalse("- - # Title" in page)
    }

    @Test
    fun aDossierOfOneModelHasItsTitle() {
        assertTrue(docs.dossier(input(shop)).content.startsWith("# Orders\n"))
    }

    @Test
    fun manyAggregatesCanBeWritten() {
        val n = 120
        val model = (0 until n).joinToString("\n") { "@aggregate entity E$it { n N$it }\nentity N$it { x N${(it + 1) % n} s String }\nservice S$it for (E$it) { c$it(id) E$it }" }
        val content = docs.dossier(input(DocsSource(SourceKind.ZDL, "m.zdl", model)).copy(design = DossierDesign(commands = true))).content
        assertEquals(2 * n, Regex("classDiagram").findAll(content).count())
    }
}
