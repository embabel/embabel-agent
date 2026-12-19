package com.embabel.agent.codemode.prototype.services.examples

import com.embabel.agent.api.annotation.LlmTool
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.codemode.prototype.sandbox.api.Reply
import com.embabel.agent.codemode.prototype.services.api.CodeModeRead
import com.embabel.agent.codemode.prototype.services.api.CodeModeWrite
import com.embabel.agent.codemode.prototype.services.api.ScriptService
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import org.aopalliance.intercept.MethodInterceptor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.aop.framework.ProxyFactory
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.stereotype.Service
import tools.jackson.module.kotlin.jacksonObjectMapper

class ServiceOptInTest {
    private val json = jacksonObjectMapper()

    class StockViews {
        @LlmTool(description = "Request the public catalog")
        fun browse() = 1

        @LlmTool(name = "lookup", description = "Get stock levels")
        @CodeModeRead("Units available")
        fun available() = 2

        @CodeModeRead("Reserved units")
        fun reserved() = 3
    }

    @Test
    fun `tool discovery and code mode opt in independently without duplicating a dual annotation`() {
        val stock = StockViews()
        assertEquals(listOf("browse", "lookup"), Tool.fromInstance(stock).map { it.definition.name }.sorted())
        val catalog = ServiceCatalog.of(stock)
        assertEquals(listOf("stockViews.available", "stockViews.reserved"), catalog.functions.map { it.operation })
        assertEquals(Reply.Denied, catalog.invoke("stockViews.browse", json.readTree("{}")))
        assertEquals(Reply.Denied, catalog.invoke("stockViews.lookup", json.readTree("{}")))
        assertEquals(Reply.Released(json.readTree("2")), catalog.invoke("stockViews.available", json.readTree("{}")))
    }

    interface Inventory {
        fun available(sku: String): Int
        fun reserve(sku: String): Int
        fun unitCost(sku: String): Int
    }

    @Service
    open class InventoryService : Inventory {
        @CodeModeRead
        override fun available(sku: String) = sku.length

        @CodeModeWrite
        override fun reserve(sku: String): Int = error("Must never reserve stock")

        override fun unitCost(sku: String): Int = error("Not offered to the program")
    }

    @Test
    fun `passing a service opts in just the annotated read on the original receiver`() {
        for (classProxy in listOf(null, false, true)) {
            val calls = mutableListOf<String>()
            val service = InventoryService()
            val bean = if (classProxy == null) service else ProxyFactory(service).apply {
                isProxyTargetClass = classProxy
                addAdvice(MethodInterceptor { calls.add(it.method.name); it.proceed() })
            }.proxy
            val catalog = ServiceCatalog.of(bean)
            val function = catalog.functions.single()
            assertEquals("inventoryService.available", function.operation)
            assertEquals("sku", function.parameters.single().name)
            assertTrue(function.description.isNotBlank())
            val args = json.readTree("""{"sku":"ABC"}""")
            assertEquals(Reply.Denied, catalog.invoke("inventoryService.reserve", args))
            assertEquals(Reply.Denied, catalog.invoke("inventoryService.unitCost", args))
            assertTrue(calls.isEmpty())
            assertEquals(Reply.Released(json.readTree("3")), catalog.invoke(function.operation, args))
            if (classProxy != null) assertEquals(listOf("available"), calls)
        }
    }

    @ScriptService("stock", "Inventory totals")
    class NamedService {
        @CodeModeRead("Count in stock", maxCalls = 2)
        fun count() = 5
    }

    @Test
    fun `method opt in on an ordinary service does not widen context discovery`() {
        AnnotationConfigApplicationContext(InventoryService::class.java, NamedService::class.java).use { spring ->
            val function = ServiceCatalog.discover(spring).functions.single()
            assertEquals("stock.count", function.operation)
            assertEquals("Count in stock", function.description)
            assertEquals(2, function.maxCalls)
        }
    }

    fun interface Totals {
        @CodeModeRead("Count in stock")
        fun count(): Int
    }

    class Conflict : Totals {
        @CodeModeWrite override fun count() = 2
    }

    interface Mutator {
        @CodeModeWrite fun update(): Int
    }

    class ConflictingImplementation : Mutator {
        @CodeModeRead override fun update() = 3
    }

    class DoubleGrant : Totals {
        @CodeModeRead(maxCalls = 1) override fun count() = 3
    }

    class OutsideProxy : Totals {
        override fun count() = 3
        @CodeModeRead fun hidden() = 9
    }

    class WriteOnly { @CodeModeWrite fun reserve() = 1 }

    @Test
    fun `a write-only service has no operations until explicitly granted`() {
        val empty = ServiceCatalog.of(WriteOnly())
        assertTrue(empty.functions.isEmpty())
        assertEquals(Reply.Denied, empty.invoke("writeOnly.reserve", json.createObjectNode(), true))
        val writable = empty.allowWrite("writeOnly.reserve") { true }
        assertTrue(writable.functions.single().isWrite)
        assertTrue(writable.readOnly().functions.isEmpty())
        assertEquals(Reply.Released(json.readTree("1")), writable.invoke("writeOnly.reserve", json.createObjectNode(), true))
    }

    class Ambiguous {
        @CodeModeRead fun count() = 1
        fun count(sku: String) = sku.length
    }

    @Test
    fun `unmarked classes fail closed on conflicting effects or inaccessible and ambiguous operations`() {
        val catalog = ServiceCatalog.of(Totals { 4 })
        assertEquals("totals.count", catalog.functions.single().operation)
        val invalid = listOf(
            Conflict(), ProxyFactory(Conflict()).proxy, ConflictingImplementation(), DoubleGrant(),
            ProxyFactory(OutsideProxy()).proxy, Ambiguous(),
        )
        for (bean in invalid) {
            assertThrows(IllegalArgumentException::class.java, { ServiceCatalog.of(bean) }, bean.javaClass.name)
        }
    }
}
