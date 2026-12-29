package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.eventmodeling.navigation.EventModelFile
import io.zenwave360.language.eventmodeling.navigation.NavigationEdgeKind
import io.zenwave360.language.eventmodeling.navigation.NavigationGraph
import io.zenwave360.language.eventmodeling.navigation.NavigationMaps
import io.zenwave360.language.eventmodeling.navigation.NavigationViewKind
import kotlin.test.Test
import kotlin.test.assertEquals

/** A person, a command, what comes back and a screen, without events, in the lane of an aggregate (spec:flows/event-modeling#em-r20, em-r21, spec:flows/navigation-map#nav-r18). */
class ResponsesTest {
    private val shop = """
        config { id "urn:acme:shop" }
        @aggregate entity Customer { name String required, email String required }
        @aggregate entity Coupon { code String }
        input ChangeEmail { email String required }
        output CustomerOutput { name String, email String }
        output NotAllowed { reason String }
        service CustomerService for (Customer) {
            getCustomer(id) Customer?
            listCustomers() Customer[]
            changeEmail(id, ChangeEmail) CustomerOutput | NotAllowed
            renameAll(ChangeEmail) CustomerOutput[]
            renameCustomer(id, ChangeEmail) Customer withEvents CustomerRenamed
            removeCustomer(id)
        }
        service CouponService for (Coupon) { getCoupon(id) Coupon }
        event CustomerRenamed { name String }
    """
    private val zdls = listOf(ZdlFile("models/shop.zdl", shop))

    private fun lint(text: String, zdls: List<ZdlFile> = this.zdls, file: String = "flows/a.mmd") =
        check(text, zdls, file = file).filter { it.ruleId != "em.input-not-shown" }.map { "${it.ruleId} ${it.sourceRef.line} ${it.message}" }

    private fun frames(vararg frames: String) = "eventmodeling\n" + frames.withIndex().joinToString("\n") { (at, frame) -> "tf 0${at + 1} $frame" }

    private fun map(text: String, zdls: List<ZdlFile> = this.zdls, file: String = "flows/a.mmd"): NavigationGraph =
        NavigationMaps().read(listOf(EventModelFile(file, text)), zdls).graph

    private fun NavigationGraph.results() = actions.flatMap { action -> action.results.map { "${action.name}: ${it.kind} ${it.name} ${it.arrival} ${it.to}" } }

    private val page = arrayOf("ui Clerk.CustomerPage", "cmd Customer.changeEmail { id: String, email: String }")

    @Test
    fun aCommandNeedsNoEventAndItsLaneMayBeTheAggregate() {
        assertEquals(emptyList(), lint(frames(*page, "rmo Customer.CustomerOutput", "ui Clerk.CustomerPage")))
        assertEquals(emptyList(), lint(frames(*page, "rmo Customer.getCustomer", "ui Clerk.CustomerPage")))
        assertEquals(emptyList(), lint(frames("ui Clerk.CustomerPage", "cmd Shop.changeEmail", "rmo Shop.CustomerOutput")))
        assertEquals(emptyList(), lint(frames("ui Clerk.CustomerPage", "cmd Shop_Customer.changeEmail", "rmo Customer.CustomerService.getCustomer")))
    }

    @Test
    fun whatAnAggregateDoesNotHaveIsMissing() = assertEquals(
        listOf(
            "em.command-missing 3 Command 'getCoupon' is not in any service of Customer.",
            "em.view-missing 4 'Nothing' is neither a query nor a type of Customer.",
            "em.module-missing 5 No ZDL has an id that ends in 'Basket', nor an aggregate with that name.",
        ),
        lint(frames("ui Clerk.CustomerPage", "cmd Customer.getCoupon", "rmo Customer.Nothing", "rmo Basket.getBasket")),
    )

    @Test
    fun theTypeIsTheOneThatTheCommandReturns() {
        val screen = "ui Clerk.CustomerPage"
        assertEquals(listOf("em.response-type 4 Command 'renameCustomer' returns Customer, not 'CustomerOutput'."), lint(frames(screen, "cmd Customer.renameCustomer", "rmo Customer.CustomerOutput")))
        assertEquals(listOf("em.response-type 4 Command 'removeCustomer' returns nothing, so 'Customer' does not come back from it. Write a query."), lint(frames(screen, "cmd Customer.removeCustomer", "rmo Customer.Customer")))
        assertEquals(listOf("em.response-type 3 'Customer' is a type, which is what a command returns, and no command goes to it. Write the query that shows it."), lint(frames(screen, "rmo Customer.Customer")))
        // one of the result union, with its event in between, and after a command that is wrong itself
        assertEquals(emptyList(), lint(frames(screen, "cmd Customer.changeEmail", "rmo Customer.NotAllowed")))
        assertEquals(emptyList(), lint(frames(screen, "cmd Customer.renameCustomer", "evt Customer.CustomerRenamed ->> 02", "rmo Customer.Customer")))
        assertEquals(listOf("em.command-missing 3 Command 'rename' is not in any service of Customer."), lint(frames(screen, "cmd Customer.rename", "rmo Customer.CustomerOutput")))
    }

    @Test
    fun theFieldsOfAResponseAreThoseOfItsType() = assertEquals(
        listOf("em.output-type 4 'name' of 'CustomerOutput' is String, not Integer.", "em.output-unknown 4 'CustomerOutput' does not have 'age'."),
        lint(frames(*page, "rmo Customer.CustomerOutput { name: Integer, age: Integer }")),
    )

    @Test
    fun anAggregateOfTwoModulesNeedsItsModule() {
        val other = ZdlFile("models/crm.zdl", shop.replace("acme:shop", "acme:crm"))
        val far = ZdlFile("other/system/crm.zdl", shop.replace("acme:shop", "other:crm"))
        assertEquals(
            listOf("em.module-ambiguous 3 'Customer' is an aggregate of urn:acme:shop and of urn:acme:crm: write the module before it, as in Module_Customer."),
            lint(frames(*page, "rmo Customer.CustomerOutput"), zdls + other),
        )
        assertEquals(emptyList(), lint(frames("ui Clerk.CustomerPage", "cmd Crm_Customer.changeEmail", "rmo Crm_Customer.CustomerOutput"), zdls + other))
        assertEquals(emptyList(), lint(frames(*page, "rmo Customer.CustomerOutput"), zdls + far, "models/a.mmd"))
        // a module goes first
        assertEquals(emptyList(), lint(frames("ui Clerk.CustomerPage", "cmd Customer.getCoupon"), listOf(ZdlFile("a.zdl", shop.replace("acme:shop", "acme:customer")))))
    }

    @Test
    fun anAggregateMayBeInAZdlWithErrors() = assertEquals(
        listOf("em.zdl-invalid 3 The ZDL that may have 'Customer' has syntax errors: models/shop.zdl."),
        lint(frames(*page, "rmo Customer.CustomerOutput"), listOf(ZdlFile("models/shop.zdl", "$shop entity {{"))),
    )

    @Test
    fun theOrderIsEnoughAndGivesTheSameAsTheArrow() {
        fun flows(vararg frames: String) = EventModeling().read("a.mmd", frames(*frames)).model!!.flows.map { "${it.from}>${it.to}" }
        assertEquals(listOf("0>1", "1>2", "2>3"), flows(*page, "rmo Customer.CustomerOutput", "ui Clerk.CustomerPage"))
        assertEquals(listOf("0>1", "1>2", "2>3"), flows(*page, "rmo Customer.CustomerOutput ->> 02", "ui Clerk.CustomerPage"))
        // in a row, in another lane too, and a command that the person asks for after seeing it
        assertEquals(listOf("0>1", "1>2", "1>3", "0>4"), flows(*page, "rmo Customer.CustomerOutput", "rmo Coupon.getCoupon", "cmd Other.go"))
        // what a screen shows, and what an event changes, stay as they were
        assertEquals(listOf("1>0", "0>2"), flows("ui Clerk.CustomerPage", "rmo Customer.getCustomer", "cmd Customer.changeEmail"))
        assertEquals(listOf("0>1", "1>2", "2>3"), flows(*page, "evt Customer.CustomerRenamed ->> 02", "rmo Customer.getCustomer"))
        // what is between them is wrong
        assertEquals(listOf("0>1", "2>0"), flows(*page, "evt", "rmo Customer.getCustomer").sorted())
    }

    @Test
    fun theMapSaysWhetherItIsAResponseOrARedirect() {
        val response = map(frames(*page, "rmo Customer.CustomerOutput", "ui Clerk.Done"))
        assertEquals(listOf("changeEmail: VIEW CustomerOutput RESPONSE Clerk.Done", "changeEmail: ERROR NotAllowed null null"), response.results())
        assertEquals(listOf("CustomerPage []", "Done [Shop.CustomerOutput]"), response.screens.map { "${it.id.substringAfter('.')} ${it.views}" })
        assertEquals(listOf("Customer"), response.actions.map { it.aggregate })
        val view = response.views.single()
        assertEquals(listOf("Shop", NavigationViewKind.DETAIL, "CustomerOutput", listOf("name", "email"), 6), listOf(view.module, view.kind, view.type, view.output.map { it.name }, view.zdl?.line))
        assertEquals(emptyList(), response.findings.map { it.ruleId } - "nav.input-missing")

        val redirect = map(frames(*page, "rmo Customer.getCustomer", "ui Clerk.Done"))
        assertEquals("changeEmail: VIEW getCustomer REDIRECT Clerk.Done", redirect.results().first())
        assertEquals("changeEmail: VIEW CustomerOutput RESPONSE Clerk.Done", map(frames("ui Clerk.CustomerPage", "cmd Shop.changeEmail", "rmo Shop.CustomerOutput", "ui Clerk.Done")).results().first())
        assertEquals(NavigationViewKind.LIST, map(frames("ui Clerk.CustomerPage", "cmd Customer.renameAll", "rmo Customer.CustomerOutput", "ui Clerk.Done")).views.single().kind)
    }

    @Test
    fun aResponseWithoutAScreenStaysOnTheOneOfItsCommand() {
        val graph = map(frames(*page, "rmo Customer.CustomerOutput"))
        assertEquals(listOf("Clerk.CustomerPage"), graph.screens.map { it.id })
        assertEquals("changeEmail: VIEW CustomerOutput RESPONSE Clerk.CustomerPage", graph.results().first())
        assertEquals(1, graph.edges.count { it.kind == NavigationEdgeKind.SUCCESS && it.to == "Clerk.CustomerPage" })
    }

    @Test
    fun aResponseIsNotDrawnBesideTheQueryOfItsType() {
        val text = frames("ui Clerk.CustomerPage", "rmo Customer.getCustomer", "cmd Customer.renameCustomer", "rmo Customer.Customer")
        val graph = map(text)
        assertEquals(listOf(listOf("Shop.CustomerService.getCustomer")), graph.screens.map { it.views })
        assertEquals("renameCustomer: VIEW Customer RESPONSE Clerk.CustomerPage", graph.results().first())
    }

    @Test
    fun anEventBeforeTheResponseIsTheResult() = assertEquals(
        listOf("renameCustomer: EVENT CustomerRenamed RESPONSE Clerk.Done"),
        map(frames("ui Clerk.CustomerPage", "cmd Customer.renameCustomer", "evt Customer.CustomerRenamed ->> 02", "rmo Customer.Customer", "ui Clerk.Done")).results(),
    )

    @Test
    fun theEventsOfACommandMayBeBetweenItAndWhatComesBack() {
        val rename = arrayOf("ui Clerk.CustomerPage", "cmd Customer.renameCustomer", "evt Customer.CustomerRenamed ->> 02")
        assertEquals(emptyList(), lint(frames(*rename, "rmo Customer.getCustomer ->> 02", "ui Clerk.Done")))
        assertEquals(listOf("em.response-type 5 Command 'renameCustomer' returns Customer, not 'CustomerOutput'."), lint(frames(*rename, "rmo Customer.CustomerOutput ->> 02", "ui Clerk.Done")))
        // the event is no result of its own: nothing comes out of it
        val result = "renameCustomer: VIEW getCustomer REDIRECT Clerk.Done"
        val graph = map(frames(*rename, "rmo Customer.getCustomer ->> 02", "ui Clerk.Done"))
        assertEquals(listOf(result), graph.results())
        assertEquals(1, graph.edges.count { it.kind == NavigationEdgeKind.SUCCESS && it.to == "Clerk.Done" })
        assertEquals(emptyList(), graph.findings.map { it.ruleId } - "nav.input-missing")
        assertEquals("renameCustomer: VIEW Customer RESPONSE Clerk.Done", map(frames(*rename, "rmo Customer.Customer ->> 02", "ui Clerk.Done")).results().single())
        // the event at the end, as before, or one that comes later
        val last = arrayOf("ui Clerk.CustomerPage", "cmd Customer.renameCustomer", "rmo Customer.getCustomer", "ui Clerk.Done", "evt Customer.CustomerRenamed ->> 02")
        assertEquals(emptyList(), lint(frames(*last)))
        assertEquals(listOf(result), map(frames(*last)).results())
        // an event with its own view keeps its result, and so does the only one there is
        assertEquals(listOf("renameCustomer: EVENT CustomerRenamed REDIRECT Clerk.Done"), map(frames(*rename, "rmo Customer.getCustomer ->> 03", "ui Clerk.Done")).results())
        assertEquals(listOf("renameCustomer: EVENT CustomerRenamed null null"), map(frames(*rename)).results())
    }

    @Test
    fun withoutAZdlItsNameSaysIt() {
        assertEquals("changeEmail: VIEW CustomerOutput RESPONSE Clerk.Done", map(frames(*page, "rmo Customer.CustomerOutput", "ui Clerk.Done"), emptyList()).results().single())
        assertEquals("changeEmail: VIEW getCustomer REDIRECT Clerk.Done", map(frames(*page, "rmo Customer.getCustomer", "ui Clerk.Done"), emptyList()).results().single())
        assertEquals(listOf(null), map(frames(*page, "rmo Customer.getCustomer"), emptyList()).actions.map { it.aggregate })
    }

    @Test
    fun emlangSaysTheSame() {
        val text = "slices:\n  Change:\n    - t: Clerk/CustomerPage\n    - c: Customer/changeEmail\n    - v: Customer/CustomerOutput\n    - t: Clerk/Done\n"
        assertEquals(emptyList(), lint(text, file = "flows/a.em.yaml"))
        assertEquals("changeEmail: VIEW CustomerOutput RESPONSE Clerk.Done", map(text, file = "flows/a.em.yaml").results().first())
    }
}
