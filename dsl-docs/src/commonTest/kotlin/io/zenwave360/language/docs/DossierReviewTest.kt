package io.zenwave360.language.docs

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/** The dossier on small models: flows with joins, timers and several starts, names that repeat, and what a saved selection keeps. */
class DossierReviewTest {
    private val docs = DslDocs()

    private fun zdl(path: String, text: String) = DocsSource(SourceKind.ZDL, path, text.trimIndent())
    private fun zfl(path: String, text: String) = DocsSource(SourceKind.ZFL, path, text.trimIndent())
    private fun useCase(path: String, links: String) = DocsSource(
        SourceKind.USE_CASE, path, "# $path\n\n- **Actor:** Ann\n- **Goal:** g\n- **Outcomes:**\n  - e\n- **Model:** $links\n",
    )
    private fun architects(vararg sources: DocsSource) = DossierInput(sources.toList(), DossierSelection(DossierPreset.ARCHITECTS))
    private fun messages(dossier: Dossier): List<String> = dossier.problems.map { "${it.item ?: it.source}: ${it.message}" }

    private fun nodes(input: DossierInput): List<DossierNode> {
        fun all(node: DossierNode): List<DossierNode> = listOf(node) + node.children.flatMap(::all)
        return docs.dossierOutline(input).parts.flatMap(::all)
    }
    private fun node(input: DossierInput, id: String) = nodes(input).first { it.id == id }
    private fun DossierInput.check(id: String, checked: Boolean) = copy(selection = docs.dossierCheck(this, id, checked))
    private fun DossierInput.full(id: String, full: Boolean) = copy(selection = docs.dossierFull(this, id, full))
    private fun DossierInput.saved() = copy(selection = selection.copy(items = docs.dossierOutline(this).items()))
    private fun DossierInput.with(path: String, content: String) = copy(sources = sources.map { if (it.path == path) it.copy(content = content) else it })

    private fun section(page: String, title: String): String {
        val lines = page.lines()
        val start = lines.indexOf(title)
        assertTrue(start >= 0, "no heading $title in:\n$page")
        val level = title.takeWhile { it == '#' }.length
        val rest = lines.drop(start + 1)
        val end = rest.indexOfFirst { l -> l.startsWith("#") && l.takeWhile { it == '#' }.length <= level }
        return (if (end < 0) rest else rest.take(end)).joinToString("\n")
    }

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

    /** The steps, the alternative paths and the ends of a flow with the commands of [steps], without the links. */
    private fun flow(body: String): Triple<List<String>, List<String>, String> {
        val input = architects(
            zdl("m.zdl", steps),
            zfl("f.zfl", "systems { @zdl(\"m.zdl\") M { service S { commands: a, b, c, d, t, z } } }\nflow F {\n${body.trimIndent()}\n}"),
        ).check("f.zfl#F#steps", true)
        val page = docs.dossier(input).content.replace(Regex("\\[([^\\]]*)\\]\\(#[^)]*\\)"), "$1").replace("`", "")
        val happy = if ("### Happy path, step by step" in page) section(page, "### Happy path, step by step") else section(page, "### Happy path")
        val paths = if ("### Alternative paths" in page) section(page, "### Alternative paths").lines().filter { it.startsWith("| ") }.drop(2) else emptyList()
        return Triple(happy.lines().filter { it.isNotBlank() }, paths, section(page, "### Ends"))
    }

    @Test
    fun aJoinWaitsForAllItsEvents() {
        val (steps, paths, ends) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits E1 emits E2 }
            when E1 do z { service M.S emits Fin }
            when E1 and E2 do b { service M.S emits E3 }
            end { ok: Fin other: E3 }
            """,
        )
        assertEquals(listOf("1. a.", "2. z.", "Ends with ok."), steps)
        assertFalse(paths.any { it.startsWith("| b ") })
        assertContains(ends, "No path of the flow gets to other.")
    }

    @Test
    fun aJoinGoesAfterTheCommandsItWaitsFor() {
        val (steps, _, _) = flow(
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
        val (steps, paths, ends) = flow(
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
        assertEquals(listOf("| b | E3 → c | bad |"), paths)
        assertFalse("No path" in ends)
    }

    @Test
    fun theStepsFollowEveryConsumerToTheLast() {
        val (steps, paths, _) = flow(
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
        assertEquals(emptyList(), paths)
    }

    @Test
    fun everyTimerHasItsDelayAndItsPath() {
        val (_, paths, ends) = flow(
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
        assertContains(paths, "| t, 3 days after E1 | E5 | late |")
        assertContains(paths, "| t, 1 hour after E2 | E5 | late |")
        assertContains(paths, "| c, at O.due | E3 | due |")
        assertFalse("No path" in ends)
    }

    @Test
    fun aTimerOfTheHappyPathHasItsDelay() {
        val (steps, _, _) = flow(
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
        val (steps, paths, _) = flow(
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
        assertEquals(listOf("| **Ann**: b | E1 | back to z |", "| b | E2 | bad |"), paths)
    }

    @Test
    fun anAsyncCallIsAStep() {
        val (steps, paths, _) = flow(
            """
            start Go { a String }
            when Go do a { service M.S async call b emits E1 }
            do b { service M.S emits E2 }
            when E2 do z { service M.S emits Fin }
            end { ok: Fin }
            """,
        )
        assertEquals(listOf("1. a.", "2. b.", "3. z.", "Ends with ok."), steps)
        assertEquals(emptyList(), paths)
    }

    @Test
    fun aJoinWithAnEventFromOutsideRuns() {
        val (steps, paths, ends) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits E1 }
            when E1 and Ext do z { service M.S emits Fin }
            end { ok: Fin }
            """,
        )
        assertEquals(listOf("1. a.", "2. z, which also waits for Ext.", "Ends with ok."), steps)
        assertEquals(emptyList(), paths)
        assertFalse("No path" in ends)
    }

    @Test
    fun aJoinOfEventsFromOutsideIsOneAlternative() {
        val (steps, paths, ends) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits Fin }
            when Ext and Ext2 do z { service M.S emits E3 }
            end { ok: Fin other: E3 }
            """,
        )
        assertEquals(listOf("1. a.", "Ends with ok."), steps)
        assertEquals(listOf("| z, on Ext and Ext2 | E3 | other |"), paths)
        assertFalse("No path" in ends)
    }

    @Test
    fun aJoinOfTwoStartsRuns() {
        val (steps, paths, ends) = flow(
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
        assertEquals(listOf("| b | E2 | back to z |"), paths)
        assertFalse("No path" in ends)
    }

    @Test
    fun aJoinOfOutcomesThatExcludeEachOtherNeverRuns() {
        val (steps, paths, ends) = flow(
            """
            start Go { a String }
            start Come { a String }
            when Go, Come do a { service M.S emits E1 emits E2 }
            when E1 and E2 do z { service M.S emits Fin }
            end { ok: Fin one: E1 two: E2 }
            """,
        )
        assertFalse((steps + paths).any { "z" in it })
        assertContains(ends, "No path of the flow gets to ok.")
    }

    @Test
    fun aJoinOfAlternativesOfTwoCommandsIsTold() {
        val (steps, paths, ends) = flow(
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
        assertContains(paths, "| d, on E2 and E4 | E5 | both |")
        assertFalse("No path" in ends)
    }

    @Test
    fun aJoinIsToldWithTheAlternativeThatItWaitsFor() {
        val (steps, paths, ends) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits E1 }
            when E1 do b { service M.S emits Fin emits E2 }
            when E1 do c { service M.S emits E3 }
            when E2 and E3 do d { service M.S emits E5 }
            end { ok: Fin late: E5 }
            """,
        )
        assertContains(paths, "| b | E2 → d | late |")
        assertFalse("No path" in ends)
        assertEquals(listOf("1. a.", "2. b.", "3. c.", "Ends with ok."), steps)
    }

    @Test
    fun anEventOfTwoEndsGetsToBoth() {
        val (steps, paths, ends) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits E1 emits E2 }
            when E1 do z { service M.S emits Fin }
            end { ok: Fin other: Fin bad: E2 worse: E2 }
            """,
        )
        assertEquals(listOf("1. a.", "2. z.", "Ends with ok and other."), steps)
        assertEquals(listOf("| a | E2 | bad and worse |"), paths)
        assertFalse("No path" in ends)
    }

    @Test
    fun twoEndEventsOfOneLineGetToBothEnds() {
        val (steps, paths, ends) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits E1 }
            when E1 do z { service M.S emits Fin, E5 }
            end { ok: Fin bad: E5 }
            """,
        )
        assertEquals(listOf("1. a.", "2. z.", "Ends with ok and bad."), steps)
        assertEquals(emptyList(), paths)
        assertFalse("No path" in ends)
    }

    @Test
    fun anAlternativeThatComesBackSaysWhere() {
        val (_, paths, ends) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits E1 emits E2 }
            when E1, E3 do z { service M.S emits Fin }
            when E2 do b { service M.S emits E3 emits E4 }
            when E4 do c { service M.S emits E2 }
            end { ok: Fin }
            """,
        )
        assertEquals(listOf("| a | E2 → b → E3 | back to z |", "| b | E4 → c → E2 | back to b |"), paths)
        assertFalse("No path" in ends)
    }

    @Test
    fun aLoopWithoutAWayOutIsTold() {
        val (_, paths, _) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits Fin emits E2 }
            when E2 do b { service M.S emits E3 }
            when E3 do c { service M.S emits E2 }
            end { ok: Fin }
            """,
        )
        assertEquals(listOf("| a | E2 → b → E3 → c → E2 | back to b |"), paths)
    }

    @Test
    fun anAlternativeWithoutAnEndSaysSoAndIsNotRepeated() {
        val (_, paths, _) = flow(
            """
            start Go { a String }
            when Go do a { service M.S emits E1 emits E2 }
            when E1 do z { service M.S emits Fin emits E4 }
            when E2 do z { service M.S emits Fin emits E4 }
            end { ok: Fin }
            """,
        )
        assertEquals(1, paths.count { it == "| z | E4 | no end |" }, "$paths")
        assertEquals(paths.distinct(), paths)
    }

    private val two = """
        systems { @zdl("a.zdl") Alpha { service S { commands: run } } @zdl("b.zdl") Beta { service S { commands: notify } } }
        flow FirstFlow { start Go { a String } when Go do run { service Alpha.S emits Done } end { ok: Done } }
        flow SecondFlow { start Come { a String } when Come do notify { service Beta.S emits Told } end { told: Told } rules { one "Only one" } }
    """

    @Test
    fun everyFlowOfAFileIsAFlowOfTheDossier() {
        val input = architects(useCase("u.md", "[a](f.zfl#FirstFlow)"), useCase("v.md", "[b](f.zfl#SecondFlow)"), zfl("f.zfl", two), alpha, beta)
        val flows = nodes(input).filter { it.kind == DossierNodeKind.FLOW }
        assertEquals(listOf("FirstFlow", "SecondFlow"), flows.map { it.title })
        assertEquals(listOf(listOf("u.md"), listOf("v.md")), flows.map { it.usedBy })
        assertFalse(node(input.check("v.md", false), "f.zfl#SecondFlow").checked)
        assertFalse(node(input.check("v.md", false), "b.zdl#commands.S.notify").checked)
        val dossier = docs.dossier(input)
        assertEquals(emptyList(), messages(dossier))
        assertContains(section(dossier.content, "### v.md"), "- **Model:** [Second flow](#second-flow). Contexts: [Beta](#beta)")
        val second = section(dossier.content, "## Second flow")
        for (text in listOf("ends with the outcome `told`", "- `one`: Only one", "| `Beta` | [`notify`]")) assertContains(second, text)
        // A system of the other flow is not one of this one.
        assertFalse("`Alpha`" in second)
        // A link to the file is to all its flows.
        assertContains(docs.dossier(input.with("u.md", useCase("u.md", "[a](f.zfl)").content)).content, "- **Model:** [First flow](#first-flow), [Second flow](#second-flow). Contexts: ")
    }

    @Test
    fun aFlowKeepsItsIdWhenAnotherIsAdded() {
        val one = two.trimIndent().lines().filterNot { "SecondFlow" in it }.joinToString("\n")
        val saved = architects(zfl("f.zfl", one), alpha, beta).saved().check("f.zfl#FirstFlow#flowchart", true)
        // Also before it.
        val lines = two.trimIndent().lines()
        for (more in listOf(two.trimIndent(), listOf(lines[0], lines[2], lines[1]).joinToString("\n"))) {
            val input = saved.with("f.zfl", more)
            assertEquals(listOf("SecondFlow"), nodes(input).filter { it.new && it.kind == DossierNodeKind.FLOW }.map { it.title })
            assertTrue(node(input, "f.zfl#FirstFlow#flowchart").checked)
            assertEquals(emptyList(), messages(docs.dossier(input)))
        }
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
        val input = architects(zfl("f.zfl", flow), alpha)
        assertTrue(messages(docs.dossier(input)).any { "nope.zdl" in it && "Alpha" in it })
        assertFalse(node(input, "a.zdl").checked)
        // Without `@zdl` the only file with the service is the one of the system.
        val byName = input.with("f.zfl", flow.trimIndent().replace("@zdl(\"nope.zdl\") ", ""))
        assertEquals(emptyList(), messages(docs.dossier(byName)))
        assertTrue(node(byName, "a.zdl").checked)
        // With two such files it is not known which one.
        assertTrue(messages(docs.dossier(byName.copy(sources = byName.sources + beta))).any { "Alpha" in it })
    }

    @Test
    fun commandsWithOneNameInTwoSystemsAreTwo() {
        val input = architects(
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
        ).check("f.zfl#F#steps", true)
        assertTrue(node(input, "b.zdl#commands.S.run").checked)
        val page = docs.dossier(input).content
        assertContains(page, "1. [`run`](#run) (Alpha). alpha runs\n2. [`run`](#run-1) (Beta). beta runs\n")
        assertContains(page, "| `Alpha` | [`run`](#run) (Alpha) | [Alpha](#alpha) |")
        assertContains(page, "| `Beta` | [`run`](#run-1) (Beta) | [Beta](#beta) |")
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
        fun input(systems: String, service: String) = architects(
            zfl("f.zfl", "systems { @zdl(\"m.zdl\") M { $systems } }\nflow F { start Go { a String } when Go do a { service $service emits Done } end { ok: Done } }"), model,
        )
        // The `systems` block says the service, when the command does not.
        for (known in listOf(input("service S { commands: a }", "M"), input("service S { commands: a }", "M.S"))) {
            assertEquals(emptyList(), messages(docs.dossier(known)))
            assertTrue(node(known, "m.zdl#commands.S.a").checked)
        }
        val unknown = input("service T { commands: a }", "M")
        assertEquals(listOf("f.zfl: m.zdl has more than one command a: S.a, Box.a, and the flow does not say which"), messages(docs.dossier(unknown)))
    }

    @Test
    fun aCallToACommandOfAnotherSystemHasItsLink() {
        val input = architects(
            zfl(
                "f.zfl",
                """
                systems { @zdl("a.zdl") Alpha { service S { commands: run } } @zdl("./b.zdl") Beta { service S { commands: notify } } }
                flow F { start Go { a String } when Go do run { service Alpha.S call Beta.S.run emits Done } end { ok: Done } }
                """,
            ),
            alpha, beta,
        ).check("f.zfl#F#steps", true)
        assertContains(docs.dossier(input).content, "1. [`run`](#run) (Alpha).\n2. [`run`](#run-1) (Beta).\n")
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
        val input = architects(useCase("u.md", "[x](m.zdl#A.create)"), model)
        val page = docs.dossier(input).content
        assertContains(page, "##### `A.create`\n")
        assertContains(page, "Left out: `B.create`, `other`.")
        assertContains(page, "| `POST /a` | [`A.create`](#acreate) |")
        assertContains(page, "[`A.create`](#acreate), in ")
        assertContains(docs.dossier(input.full("m.zdl", true)).content, "- Emitted by: [`A.create`](#acreate), [`B.create`](#bcreate)")
    }

    @Test
    fun aLinkToAServiceNamesIt() {
        val page = docs.dossier(architects(useCase("u.md", "[x](a.zdl#S)"), alpha)).content
        assertContains(page, "- **Model:** `S`, in [S - Alpha](#s---alpha-1)")
    }

    // ---- blueprints --------------------------------------------------------------------------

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
        val input = architects(useCase("u.md", "[x](m.zdl#OrderAggregate.placeOrder)"), shop)
        val dossier = docs.dossier(input)
        assertEquals(emptyList(), messages(dossier))
        assertContains(section(dossier.content, "##### `placeOrder`"), "Places it.\n\n- Emits: [`OrderPlaced`](#orderplaced)")
        assertContains(section(dossier.content, "##### `OrderPlaced`"), "- Emitted by: [`placeOrder`](#placeorder)")
        assertContains(dossier.content, "Left out: `place`, `list`, `maybe`, `orders`, `names`, `cancelOrder`, `OrderCancelled`.")
        assertTrue(node(input, "m.zdl#aggregates.OrderAggregate").checked)
        // The name of the block brings its commands, the one of its root does not.
        fun commands(link: String) = nodes(architects(useCase("u.md", "[x](m.zdl#$link)"), shop)).filter { it.kind == DossierNodeKind.COMMAND && it.checked }.map { it.title }
        assertEquals(listOf("OrderAggregate.placeOrder", "OrderAggregate.cancelOrder"), commands("OrderAggregate"))
        assertEquals(emptyList(), commands("Order"))
    }

    @Test
    fun theOutputTellsItsErrorsAndWhetherItIsAListOrOptional() {
        val page = docs.dossier(architects(shop)).content
        val place = section(page, "##### `place`")
        assertContains(place, "- Output: [`Order`](#aggregate-orderaggregate)\n- Errors: `Unknown`\n")
        assertContains(place, "<summary>Error Fail (1)</summary>")
        assertContains(section(page, "##### `list`"), "<summary>Output Row, list (1)</summary>")
        assertContains(section(page, "##### `maybe`"), "<summary>Input OrderInput, optional (1)</summary>")
        assertContains(section(page, "##### `maybe`"), "<summary>Output Row, optional (1)</summary>")
        assertContains(section(page, "##### `orders`"), "- Output: [`Order`](#aggregate-orderaggregate) (list)\n")
        assertContains(section(page, "##### `names`"), "- Output: `String` (list)\n")
    }

    @Test
    fun theFieldsHaveTheOnesOfTheRelationships() {
        val order = section(docs.dossier(architects(shop)).content, "#### Aggregate `OrderAggregate`")
        assertContains(order, "<summary>Fields of Order (2)</summary>")
        assertContains(order, "| `items` | `Item[]` | yes |  |")
        assertContains(order, "`Item`\n\n| Field | Type | Required | Description |\n| --- | --- | --- | --- |\n| `sku` | `String` |  |  |\n| `order` | [`Order`](#aggregate-orderaggregate) |  |  |")
    }

    @Test
    fun aTypeIsOpenedOnceInABlueprint() {
        val model = zdl(
            "m.zdl",
            """
            @aggregate entity A { x Shared other B }
            @aggregate entity B { x Shared }
            entity Shared { inner Inner }
            entity Inner { a String }
            service S for (A, B) { run() }
            """,
        )
        val page = docs.dossier(architects(model)).content
        assertEquals(1, page.lines().count { it == "`Shared`" })
        assertEquals(1, page.lines().count { it == "`Inner`" })
        assertContains(section(page, "#### Aggregate `A`"), "| `other` | [`B`](#aggregate-b) |  |  |")
        assertContains(section(page, "#### Aggregate `B`"), "`Shared` is in [`A`](#aggregate-a).")
    }

    @Test
    fun aChannelAndATimerTriggerACommand() {
        val page = docs.dossier(architects(alpha, beta)).content
        // The channel is the one of an event of another context.
        assertContains(page, "- Triggered by: event [`Told`](#told-1), in [Beta](#beta)\n")
        assertContains(page, "- Triggered by: timer `each-night`\n")
    }

    @Test
    fun aListAtTheEndOfADescriptionDoesNotTakeTheGeneratedLines() {
        fun page(javadoc: String) = docs.dossier(architects(zdl("m.zdl", "@aggregate entity O { a String }\nservice S for (O) {\n/**\n$javadoc\n*/\nrun(id) O withEvents E }\n/** - last */\nevent E { a String }"))).content
        val lines = "Emits: [`E`](#e)"
        for (list in listOf(" * Does:\n * - one\n * - two", " * - one\n * - two\n *   and more", " * - one\n *\n * - two")) assertContains(page(list), "\n\n* $lines\n* Input: `id`\n")
        // Another marker, or a paragraph after the list, already ends it.
        for (other in listOf(" * + one", " * 1. one", " * - one\n *\n * The end.", " * Runs it.")) assertContains(page(other), "\n\n- $lines\n- Input: `id`\n")
        assertContains(page(" * Runs it."), "- last\n\n* Emitted by: ")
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
        fun input(link: String) = architects(useCase("u.md", "[x](m.zdl#$link)"), model)
        fun chosen(link: String) = nodes(input(link)).filter { it.checked && !it.id.startsWith("lifecycle:") && it.kind in setOf(DossierNodeKind.ENTITY, DossierNodeKind.AGGREGATE, DossierNodeKind.RULE) }.map { it.title }
        assertEquals(listOf("Thing", "Part"), nodes(input("Thing")).filter { it.kind == DossierNodeKind.ENTITY }.map { it.title })
        for (link in listOf("Thing", "Thing.a", "T.save", "T.touch")) assertEquals(listOf("Thing", "Thing.ofThing"), chosen(link), link)
        assertEquals(listOf("Order"), chosen("T.find"))

        val dossier = docs.dossier(input("Thing"))
        // The validator wants the rules on an aggregate; the link is right.
        assertEquals(listOf("m.zdl: line 7:15: Thing is not an aggregate"), messages(dossier))
        assertContains(dossier.content, "- **Model:** [`Thing`](#entity-thing), in [m.zdl](#mzdl)")
        assertContains(dossier.content, "Left out: `save`, `touch`, `find`, `Order`, `Part`.")
        val thing = section(dossier.content, "#### Entity `Thing`")
        assertContains(thing, "On its own.\n\nSource: [`m.zdl:4`](m.zdl#L4).\n\n<details>\n<summary>Fields of Thing (2)</summary>")
        assertContains(thing, "`Part`\n\n| Field |")
        // With its own entry it is a link.
        val both = docs.dossier(input("T").full("m.zdl", true)).content
        assertContains(section(both, "#### Entity `Thing`"), "| `part` | [`Part`](#entity-part) |  |  |")
        assertEquals(1, both.lines().count { it.startsWith("| `b` ") })
        assertContains(section(both, "##### `save`"), "- Output: [`Thing`](#entity-thing)")
        assertFalse(nodes(architects(alpha)).any { it.id.endsWith("#entities") })
    }

    @Test
    fun aRelationshipHasItsDescription() {
        val model = zdl(
            "m.zdl",
            """
            @aggregate entity Order { code String }
            entity Item { sku String }
            entity Note { text String }
            relationship OneToMany {
                /** What was
                 * bought. */
                Order{items required} to
                /** Where it is. */
                Item{order}
                /** Of the client. */
                Order to Note{of}
            }
            """,
        )
        val page = docs.dossier(architects(model)).content
        assertContains(page, "| `items` | `Item[]` | yes | What was bought. |")
        assertContains(page, "| `order` | [`Order`](#aggregate-order) |  | Where it is. |")
        assertContains(page, "| `of` | [`Order`](#aggregate-order) |  | Of the client. |")
    }

    // ---- use cases, dos-r2 -------------------------------------------------------------------

    @Test
    fun repeatedLinesAndNumberedEndsAreKept() {
        val text = "# T\n- **Actor:** Ann\n- **Actor:** Bob\n- **Goal:** g\n- **Outcomes:**\n  1. one\n  2. two\n- **Model:** [a](a.zdl#S.run)\n- **Model:** [b](a.zdl#S.notify)\n"
        val dossier = docs.dossier(architects(DocsSource(SourceKind.USE_CASE, "u.md", text), alpha))
        assertEquals(emptyList(), messages(dossier))
        assertContains(dossier.content, "- **Actor:** Ann, Bob\n- **Goal:** g\n- **Outcomes:**\n  - one\n  - two\n- **Model:** [`run`](#run), in [S - Alpha](#s---alpha-1), [`notify`](#notify), in ")
    }

    @Test
    fun theSpacesAroundALinkStay() {
        val page = docs.previewZdl("/** see [the docs](https://a.test/x) for *more* [b](https://b.test), end */\n@aggregate entity O { a String }")
        assertContains(page, "see [the docs](https://a.test/x) for *more* [b](https://b.test), end")
    }

    // ---- glossary, dos-r12 -------------------------------------------------------------------

    private fun terms(input: DossierInput) = nodes(input).filter { it.kind == DossierNodeKind.TERM && it.checked }.map { it.title }

    @Test
    fun theGlossaryFollowsWhatIsInTheDocument() {
        val input = architects(useCase("u.md", "[a](a.zdl#S.run)"), alpha, zdl("p.zdl", "@aggregate entity Pay { a String }\nservice P for (Pay) { pay() }"))
        assertEquals(listOf("Order"), terms(input))
        assertEquals(listOf("Order", "Pay"), terms(input.full("p.zdl", true)))
        assertEquals(emptyList(), terms(input.check("a.zdl#aggregates.Order", false)))
        assertEquals(emptyList(), terms(input.check("a.zdl", false)))
        assertEquals(listOf("Order"), terms(input.check("a.zdl#aggregates.Order", false).check("a.zdl#aggregates.Order", true)))
        // A term set by hand stays as it was set.
        val byHand = input.check("term:p.zdl#aggregates.Pay", true)
        assertEquals(listOf("Order", "Pay"), terms(byHand.check("a.zdl#events.Done", false)))
        val without = input.check("term:a.zdl#aggregates.Order", false)
        assertEquals(emptyList(), terms(without.check("a.zdl#events.Done", false)))
    }

    @Test
    fun aTermIsTheOneOfItsElementOrItsWord() {
        fun glossary(rows: String) = DocsSource(SourceKind.GLOSSARY, "GLOSSARY.md", "## Alpha\n| Identifier | Term | Definition |\n|--|--|--|\n$rows")
        val none = architects(useCase("u.md", "[a](a.zdl#S.run)"), alpha).saved()
        val first = none.copy(sources = none.sources + glossary("| Order | Pedido | def |\n| (not modeled) | Cart | c |\n"))
        // Defining a term of the document later, or renaming it, keeps it; a new word is in, as in the preset.
        assertEquals(listOf("Cart", "Order"), terms(first).sorted())
        val renamed = first.saved().with("GLOSSARY.md", glossary("| Order | Encargo | def |\n| (not modeled) | Basket | c |\n").content)
        assertEquals(listOf("Basket", "Order"), terms(renamed).sorted())
        assertContains(docs.dossier(renamed).content, "Encargo")
        assertFalse(messages(docs.dossier(renamed)).any { "Pedido" in it || "Order" in it })
    }

    // ---- the saved selection, dos-r18 --------------------------------------------------------

    @Test
    fun whatABrokenOrAbsentSourceHadComesBack() {
        val saved = architects(useCase("u.md", "[a](a.zdl#S.run)"), useCase("v.md", "[b](b.zdl)"), alpha, beta).saved()
        val broken = saved.with("a.zdl", "config { title \"S - Alpha\" } @aggr")
        val absent = saved.copy(sources = saved.sources.filter { it.path != "a.zdl" })
        for (bad in listOf(broken, absent)) {
            assertTrue(messages(docs.dossier(bad)).any { "a.zdl" in it && "no longer exists" in it })
            val after = listOf(bad.check("b.zdl#events.Told", false), bad.full("b.zdl", true).full("b.zdl", false).check("b.zdl#events.Told", false))
            for (selection in after) {
                val back = saved.copy(selection = selection.selection)
                fun kept(input: DossierInput) = nodes(input).filter { "a.zdl" in it.id }.map { it.id to it.checked }
                assertEquals(kept(saved), kept(back))
                assertEquals(nodes(saved).map { it.id }, nodes(back).map { it.id })
                assertTrue(messages(docs.dossier(selection)).any { "a.zdl" in it && "no longer exists" in it }, "the warning stays")
            }
        }
    }

    @Test
    fun fullBlueprintOffKeepsTheChecksAndStopsFollowingTheModel() {
        val full = architects(useCase("u.md", "[a](a.zdl#S.run)"), alpha).full("a.zdl", true)
        val off = full.full("a.zdl", false)
        assertEquals(nodes(full).map { it.id to it.checked }, nodes(off).map { it.id to it.checked })
        val later = alpha.content + "\nevent Later { a String }"
        assertTrue(node(full.with("a.zdl", later), "a.zdl#events.Later").checked)
        assertFalse(node(off.with("a.zdl", later), "a.zdl#events.Later").checked)
    }

    @Test
    fun aUseCaseLeavesAFullBlueprintAlone() {
        val full = architects(useCase("u.md", "[a](a.zdl#S.run)"), alpha).full("a.zdl", true)
        val without = full.check("u.md", false)
        assertEquals(nodes(full).filter { it.id.startsWith("a.zdl") && it.checked }.map { it.id }, nodes(without).filter { it.id.startsWith("a.zdl") && it.checked }.map { it.id })
    }

    @Test
    fun checkingABranchWithNothingInsideFillsIt() {
        val input = architects(useCase("u.md", "[a](a.zdl#S.run)"), alpha, beta)
        val filled = input.check("b.zdl", true)
        assertTrue(nodes(filled).filter { it.id.startsWith("b.zdl") }.all { it.checked })
        // One with something checked keeps what it has.
        assertFalse(node(input.check("a.zdl", false).check("a.zdl", true), "a.zdl#commands.S.notify").checked)
    }

    @Test
    fun aNewBlueprintKeepsTheChecksOfThePresetInside() {
        val saved = architects(useCase("u.md", "[a](a.zdl#S.run)"), alpha).saved()
        val more = saved.copy(sources = saved.sources + useCase("v.md", "[b](b.zdl#S.run)") + beta)
        assertFalse(node(more, "b.zdl").checked)
        assertTrue(node(more, "b.zdl").new)
        assertTrue(node(more, "b.zdl#commands.S.run").checked)
        assertFalse(node(more, "b.zdl#commands.S.notify").checked)
    }

    @Test
    fun everyElementSaysWhichUseCasesReachIt() {
        val input = architects(useCase("u.md", "[a](a.zdl#S.run)"), useCase("v.md", "[b](a.zdl#Order)"), alpha)
        assertEquals(listOf("u.md"), node(input, "a.zdl#commands.S.run").usedBy)
        assertEquals(listOf("u.md", "v.md"), node(input, "a.zdl#aggregates.Order").usedBy)
        assertEquals(emptyList(), node(input, "a.zdl#events.Told").usedBy)
        assertEquals(listOf("u.md", "v.md"), node(input, "a.zdl").usedBy)
    }

    @Test
    fun whatIsWrongInTheSourcesIsAWarning() {
        val flow = """
            systems { @zdl("a.zdl") Alpha { service S { commands: nope } } Gamma { service T { commands: other } } }
            flow F { start Go { a String } when Go do nope { service Alpha.S emits Done } end { ok: Done } }
            flow G { start Go { a String } when Go do nope { service Alpha.S emits Done } end { ok: Done } }
        """
        val found = messages(docs.dossier(architects(useCase("u.md", "[g](f.zfl#G)"), zfl("f.zfl", flow), alpha, alpha)))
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
        fun reached(vararg commands: String) = nodes(architects(useCase("u.md", commands.joinToString(", ") { "[x](m.zdl#$it)" }), model))
            .filter { it.checked && !it.id.startsWith("lifecycle:") && it.kind in setOf(DossierNodeKind.AGGREGATE, DossierNodeKind.RULE) }.map { it.title }
        val order = listOf("Order", "Order.ofOrder")
        val invoice = listOf("Invoice", "Invoice.ofInvoice")
        val both = listOf("Order", "Invoice", "Order.ofOrder", "Invoice.ofInvoice")
        for (command in listOf("S.one", "S.many", "S.payOrder")) assertEquals(order, reached(command), command)
        for (command in listOf("S.union", "S.takes", "Bills.bill")) assertEquals(invoice, reached(command), command)
        // The model does not say. A `@transition` belongs to an aggregate by the same rule, so alone it does not say either.
        for (command in listOf("S.silent", "S.pay")) assertEquals(both, reached(command), command)
        // It changes its Invoice and returns an Order.
        assertEquals(both.toSet(), reached("Bills.fromOrder").toSet())
        assertEquals(both, reached("S.one", "S.takes"))
        assertEquals(listOf("Basket"), reached("Basket.fill"))
    }

    // ---- the saved selection as JSON and the presets, dos-r8, dos-r17 ------------------------

    @Test
    fun theItemsComeFromTheJsonOfTheOutline() {
        val input = architects(useCase("u.md", "[a](a.zdl#S.run)"), alpha, beta).full("b.zdl", true)
        val outline = Json.encodeToJsonElement(DossierOutline.serializer(), docs.dossierOutline(input)).jsonObject
        fun items(nodes: JsonElement?): JsonElement = JsonArray(
            nodes?.jsonArray.orEmpty().map { it.jsonObject }.map { node ->
                JsonObject(listOf("id", "checked", "full", "new", "byHand", "stale").mapNotNull { name -> node[name]?.let { name to it } }.toMap() + ("items" to items(node["children"])))
            },
        )
        val file = JsonObject(mapOf("version" to JsonPrimitive(1), "preset" to JsonPrimitive("architects"), "items" to items(outline["parts"])))
        assertEquals(input.selection, DossierSelection.fromJson(file.toString()))
    }

    @Test
    fun theVersionOfAFileIsReadBeforeTheRest() {
        for (text in listOf("""{"version":2,"preset":"auditors"}""", """{"items":{"a":1},"version":2}""")) {
            assertContains(assertFailsWith<IllegalArgumentException> { DossierSelection.fromJson(text) }.message.orEmpty(), "a dossier file of version 2")
        }
        for (text in listOf("[]", "null", """{"version":"x"}""", """{"version":[]}""")) assertFailsWith<IllegalArgumentException>(text) { DossierSelection.fromJson(text) }
    }

    @Test
    fun anotherPresetKeepsWhatWasSetByHand() {
        fun DossierInput.preset(preset: DossierPreset) = copy(selection = docs.dossierPreset(this, preset))
        fun state(input: DossierInput) = nodes(input).map { it.id to it.checked }
        val architects = architects(useCase("u.md", "[a](a.zdl#S.run)"), useCase("v.md", "[b](b.zdl)"), alpha, beta).saved()
        val stakeholders = architects.copy(selection = DossierSelection(DossierPreset.STAKEHOLDERS)).saved()
        assertEquals(state(stakeholders), state(architects.preset(DossierPreset.STAKEHOLDERS)))
        assertEquals(state(architects), state(stakeholders.preset(DossierPreset.ARCHITECTS)))

        val byHand = architects.check("v.md", false).check("a.zdl#events.Told", true).check("a.zdl#commands.S.run", false)
        val changed = byHand.preset(DossierPreset.STAKEHOLDERS)
        assertEquals(DossierPreset.STAKEHOLDERS, changed.selection.preset)
        assertEquals(listOf("useCases", "glossary", "flows", "lifecycles", "blueprints", "adrs"), docs.dossierOutline(changed).parts.map { it.id })
        assertFalse(node(changed, "v.md").checked)
        assertFalse(node(changed, "a.zdl").checked)
        assertTrue(node(changed, "a.zdl#events.Told").checked)
        assertFalse(node(changed, "a.zdl#commands.S.run").checked)
        assertEquals(state(byHand), state(changed.preset(DossierPreset.ARCHITECTS)))
        // A full blueprint stays, and so does what a broken source had.
        assertTrue(node(architects.full("a.zdl", true).preset(DossierPreset.STAKEHOLDERS), "a.zdl").let { it.full && it.checked })
        val broken = architects.with("a.zdl", "@aggr").preset(DossierPreset.STAKEHOLDERS)
        assertTrue(node(broken.with("a.zdl", alpha.content), "a.zdl#commands.S.run").checked)
    }

    @Test
    fun aProblemSaysWhatItIsAndWhereItIs() {
        val saved = architects(useCase("u.md", "[a](a.zdl#S.nope)"), alpha).saved()
        val problems = docs.dossier(saved.with("a.zdl", "config { title \"S - Alpha\" } @aggr")).problems
        assertTrue(problems.any { it.severity == DossierSeverity.ERROR && it.kind == DossierProblemKind.MODEL && it.source == "a.zdl" })
        assertTrue(DossierProblem(DossierSeverity.WARNING, DossierProblemKind.LINK, "the link a.zdl#S.nope finds nothing", "u.md") in problems)
        val without = docs.dossier(architects(useCase("u.md", "[a](a.zdl)"), alpha).saved().with("a.zdl", "")).problems
        assertTrue(DossierProblem(DossierSeverity.WARNING, DossierProblemKind.VANISHED, "it was in the dossier and no longer exists", item = "a.zdl#events.Done") in without)
    }

    // ---- small things ------------------------------------------------------------------------

    @Test
    fun theTitleOfADecisionIsNotInItsFrontMatterNorInACodeBlock() {
        val adr = DocsSource(SourceKind.ADR, "1.md", "---\n# comment\nstatus: accepted\n---\n```\n# code\n```\n# Real title\n")
        assertContains(docs.dossier(architects(adr)).content, "- Real title: [`1.md`](1.md)")
    }

    @Test
    fun aHeadingInsideAListInsideAListIsText() {
        val page = docs.previewZdl("/**\n * - - # Title\n * - 1. > quote\n */\n@aggregate entity O { a String }")
        assertContains(page, "- - \\# Title")
        assertFalse("- - # Title" in page)
    }

    @Test
    fun aDossierOfOneModelHasItsTitle() {
        assertTrue(docs.dossier(architects(shop)).content.startsWith("# Orders\n"))
    }

    @Test
    fun manyAggregatesThatShareTheirTypesAreWrittenOnce() {
        val n = 120
        val model = (0 until n).joinToString("\n") { "@aggregate entity E$it { n N$it }\nentity N$it { x N${(it + 1) % n} s String }\nservice S$it for (E$it) { c$it(id) E$it }" }
        val content = docs.dossier(architects(DocsSource(SourceKind.ZDL, "m.zdl", model))).content
        assertTrue(content.length < 200_000, "${content.length} characters")
    }
}
