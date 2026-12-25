package io.zenwave360.language.eventmodeling

import io.zenwave360.language.eventmodeling.lint.ZdlFile
import kotlin.test.Test
import kotlin.test.assertEquals

/** Reads nothing from a filesystem, so it runs on Node and in a headless browser. */
class JsBrowserSmokeTest {

    @Test
    fun checksAnInlineModel() {
        val zdl = ZdlFile("orders.zdl", "config { id \"acme:orders\" } entity Order { name String } service OrderService for (Order) { getOrder(id) Order }")
        val result = EventModeling().check("a.em.yaml", "slices:\n  A:\n    - v: Orders/OrderService.getOrders\n", listOf(zdl))
        assertEquals(listOf("em.view-missing"), result.findings.map { it.ruleId })
        val markdown = "# Orders\n\n```mermaid\neventmodeling\ntf 01 rmo Orders.getOrders\n```\n"
        assertEquals(listOf("em.view-missing"), EventModeling().check("a.md", markdown, listOf(zdl)).findings.map { it.ruleId })
    }
}
