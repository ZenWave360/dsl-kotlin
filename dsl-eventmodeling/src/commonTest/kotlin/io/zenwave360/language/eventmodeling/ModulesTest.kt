package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.lint.ZdlFile
import io.zenwave360.language.zdl.ZdlParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** spec:flows/event-modeling#em-r6 */
class ModulesTest {

    private fun zdl(path: String, id: String?, event: String = "Done") =
        ZdlFile(path, (if (id == null) "" else "config { id \"$id\" }\n") + "event $event { a String }")

    private fun find(name: String, vararg zdls: ZdlFile, file: String = "/work/app/docs/a.em.yaml") =
        check("slices:\n  A:\n    - e: $name/Done\n    - e: $name/Other\n", zdls.toList(), file = file).map { it.ruleId to it.message }

    private val right = listOf("em.event-missing" to "Event 'Other' is not in ")

    private fun assertFound(name: String, vararg zdls: ZdlFile, file: String = "/work/app/docs/a.em.yaml") =
        assertEquals(right.map { (id, message) -> id to "$message$name." }, find(name, *zdls, file = file))

    private val checkout = zdl("/work/app/checkout/domain-model.zdl", "urn:com.arcadiaeditions:orders:checkout")

    @Test
    fun theLastPartsOfTheIdAreTheName() {
        val bookings = zdl("/work/x.zdl", "urn:io.zenwave360.examples.sportslot:bookings")
        listOf("Bookings", "bookings", "BOOK-ings").forEach { assertFound(it, bookings, checkout) }
        listOf("Checkout", "OrdersCheckout", "orders-checkout", "Orders Checkout", "orders_checkout").forEach { assertFound(it, bookings, checkout) }
    }

    @Test
    fun aNameThatIsNotAtTheEndIsMissingAndIsReportedOnce() {
        assertEquals(listOf("em.module-missing" to "No ZDL has an id that ends in 'Orders', nor an aggregate with that name."), find("Orders", checkout))
        val finding = check("slices:\n  A:\n    - e: Orders/Done\n    - c: orders/X.y\n", listOf(checkout)).single()
        assertEquals("ERROR em.module-missing emlang a.em.yaml:3:10-21", finding.at)
    }

    @Test
    fun twoIdsWithTheNameAreAmbiguousAndTheLongerOneIsNot() {
        val legacy = zdl("/work/app/legacy/domain-model.zdl", "urn:com.arcadiaeditions:legacy:checkout")
        assertEquals(
            listOf("em.module-ambiguous" to "'Checkout' may be urn:com.arcadiaeditions:orders:checkout or urn:com.arcadiaeditions:legacy:checkout: write the longer name."),
            find("Checkout", checkout, legacy),
        )
        assertFound("OrdersCheckout", checkout, legacy)
        assertEquals("ERROR em.module-ambiguous emlang a.em.yaml:3:10-23", check("slices:\n  A:\n    - e: Checkout/Done\n", listOf(checkout, legacy)).single().at)
    }

    @Test
    fun ofSeveralCopiesTheClosestWins() {
        val copy = zdl("/work/copy/docs/shop.zdl", "acme:shop", event = "Old")
        val own = zdl("/work/app/models/shop.zdl", "acme:shop")
        assertFound("Shop", copy, own)
        assertFound("Shop", own, copy)
    }

    @Test
    fun severalCopiesAtTheSameDistanceAreAmbiguous() {
        val found = find("Shop", zdl("/work/one/shop.zdl", "acme:shop"), zdl("/work/two/shop.zdl", "acme:shop"))
        assertEquals(listOf("em.module-ambiguous" to "'Shop' is acme:shop, which several files have: /work/one/shop.zdl, /work/two/shop.zdl."), found)
    }

    /** spec:flows/project-spec#ps-r5 */
    @Test
    fun ofSeveralCopiesTheOneOfTheProjectWins() {
        fun own(path: String, event: String = "Done") = ZdlFile(path, "config { id \"acme:shop\" }\nevent $event { a String }", isOfProject = true)
        val copy = zdl("/work/app/docs/shop.zdl", "acme:shop", event = "Old")
        assertFound("Shop", copy, own("/work/modulith/shop.zdl"))
        assertFound("Shop", own("/work/modulith/shop.zdl"), copy)
        assertEquals("em.module-ambiguous", find("Shop", copy, own("/work/one/shop.zdl"), own("/work/two/shop.zdl")).single().first)
    }

    @Test
    fun theSameFileOfferedTwiceIsOne() = assertFound("Shop", zdl("/work/one/shop.zdl", "acme:shop"), zdl("/work/one/../one/shop.zdl", "acme:shop"))

    @Test
    fun windowsPathsAreComparedByFoldersToo() {
        val own = zdl("C:\\work\\app\\models\\shop.zdl", "acme:shop")
        assertFound("Shop", zdl("C:\\work\\copy\\shop.zdl", "acme:shop", "Old"), own, file = "c:\\work\\app\\docs\\a.em.yaml")
    }

    @Test
    fun withoutAnIdTheNameOfTheFileIsUsed() {
        assertFound("Bookings", zdl("models/bookings-domain-model.zdl", null))
        assertFound("OrdersCheckout", zdl("models\\orders-checkout.zdl", null))
        assertFound("Bookings", ZdlFile("bookings.zdl", ZdlParser().parseModel("event Done { a String }")))
        assertEquals("em.module-missing", find("DomainModel", zdl("models/domain-model.zdl", null)).single().first)
    }

    @Test
    fun aZdlWithSyntaxErrorsIsReportedOnceAndNothingElseOfIt() {
        val broken = ZdlFile("/work/app/shop.zdl", "config { id \"acme:shop\" } event Done {{{")
        val finding = check("slices:\n  A:\n    - e: Shop/Done\n    - e: Shop/Nothing\n", listOf(broken)).single()
        assertEquals("ERROR em.zdl-invalid emlang a.em.yaml:3:10-19", finding.at)
        assertEquals("The ZDL of 'Shop' has syntax errors: /work/app/shop.zdl.", finding.message)
    }

    @Test
    fun onlyTheZdlsOfTheModelAreParsedAndEachTextIsReadOnce() {
        var reads = 0
        val shop = ZdlFile.lazily("shop.zdl") { reads++; "config { id \"acme:shop\" }\nevent Done { a String }" }
        repeat(2) { check("slices:\n  A:\n    - e: Shop/Done\n", listOf(shop)) }
        assertEquals(1, reads)
    }

    @Test
    fun hiddenAndGeneratedFoldersAreNotOfferedUnlessTheModelIsInThem() {
        val model = "/work/app/docs/a.em.yaml"
        fun offered(path: String, from: String = model) = EventModeling().isOffered(path, from)
        listOf("/work/app/models/a.zdl", "/work/target-shop/a.zdl", "/work/app/docs/a.zfl", "../models/a.zdl").forEach { assertTrue(offered(it), it) }
        listOf("/work/app/.claude/worktrees/x/a.zdl", "C:\\work\\app\\target\\a.zdl", "/work/app/build/a.zdl", "/work/app/node_modules/x/a.zdl", "/work/app/build", "/work/app/.git")
            .forEach { assertFalse(offered(it), it) }
        assertTrue(offered("/work/app/.claude/worktrees/x/models/a.zdl", "/work/app/.claude/worktrees/x/docs/a.em.yaml"))
        assertFalse(offered("/work/app/.claude/worktrees/x/target/a.zdl", "/work/app/.claude/worktrees/x/docs/a.em.yaml"))
    }

    @Test
    fun theWholeNameWinsOverTheEndOfAnother() {
        assertFound("Checkout", checkout, zdl("/work/app/checkout.zdl", null))
        assertFound("Checkout", checkout, zdl("/work/app/other.zdl", "checkout"))
        assertFound("acme:shop", zdl("/work/a.zdl", "urn:acme:shop"), zdl("/work/b.zdl", "acme:shop"))
    }

    @Test
    fun aModuleWrittenWithTwoNamesIsReportedOnce() {
        fun places(vararg zdls: ZdlFile) =
            check("slices:\n  A:\n    - e: Checkout/Done\n    - e: OrdersCheckout/Done\n    - e: Resales/Done\n    - e: Sales/Done\n", zdls.toList()).map { "${it.ruleId} ${it.sourceRef.line}" }
        assertEquals(listOf("em.module-missing 3", "em.module-missing 5", "em.module-missing 6"), places())
        assertEquals(listOf("em.zdl-invalid 3", "em.module-missing 5", "em.module-missing 6"), places(ZdlFile("a.zdl", "config { id \"urn:orders:checkout\" } event Done {{{")))
        val tied = arrayOf(zdl("/one/a.zdl", "urn:orders:checkout"), zdl("/two/a.zdl", "urn:orders:checkout"))
        assertEquals(listOf("em.module-ambiguous 3", "em.module-missing 5", "em.module-missing 6"), places(*tied))
    }
}
