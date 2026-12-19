package com.embabel.agent.codemode.prototype.services.examples

import com.embabel.agent.api.annotation.CodeModeParam
import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeService
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.CallbackThread
import com.embabel.agent.codemode.prototype.sandbox.api.Reply
import com.embabel.agent.codemode.prototype.sandbox.api.SandboxPolicy
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import org.aopalliance.intercept.MethodInterceptor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.aop.framework.ProxyFactory
import org.springframework.aop.support.AopUtils
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Lazy
import tools.jackson.module.kotlin.jacksonObjectMapper

class ServiceCatalogTest {
    private val json = jacksonObjectMapper()

    @CodeModeService(name = "stock", description = "Shop inventory")
    interface Stock {
        @CodeModeRead("Available units", maxCalls = 3)
        fun count(@CodeModeParam(name = "sku", description = "Product code") code: String): Int

        fun clear()
    }

    @CodeModeService(name = "audit", description = "Inventory history")
    interface Audit {
        @CodeModeRead("Last count")
        fun last(): Int
    }

    open class Inventory : Stock, Audit {
        override fun count(code: String) = code.length
        override fun clear() = error("Not a script operation")
        override fun last() = 3
    }

    @Configuration(proxyBeanMethods = false)
    class Beans {
        @Bean fun inventory() = Inventory()
        @Bean fun prices() = Prices()
    }

    @Configuration(proxyBeanMethods = false)
    class DiscoveryBeans {
        @Bean fun prices() = Prices()
        @Bean @Lazy fun unrelated(): String = error("Discovery initialized an unrelated bean")
    }

    @Test
    fun `discovery finds annotated views on both proxy types without initializing unrelated beans`() {
        for (classProxy in listOf(false, true)) {
            var calls = 0
            val proxy = ProxyFactory(Inventory()).apply {
                isProxyTargetClass = classProxy
                addAdvice(MethodInterceptor { calls++; it.proceed() })
            }.proxy
            assertTrue(if (classProxy) AopUtils.isCglibProxy(proxy) else AopUtils.isJdkDynamicProxy(proxy))
            AnnotationConfigApplicationContext().use { context ->
                context.register(DiscoveryBeans::class.java)
                context.beanFactory.registerSingleton("inventory", proxy)
                context.refresh()
                val catalog = ServiceCatalog.discover(context)
                assertEquals(listOf("audit.last", "prices.quote", "stock.count"), catalog.functions.map { it.operation })
                assertEquals(Reply.Denied, catalog.invoke("stock.clear", json.readTree("{}")))
                assertEquals(0, calls)
                val reply = catalog.invoke("stock.count", json.readTree("""{"sku":"ABC"}"""))
                assertEquals(Reply.Released(json.readTree("3")), reply)
                assertEquals(1, calls)
            }
        }
    }

    @Test
    fun `plain objects and Spring services use caller dispatch unless explicitly overridden`() {
        AnnotationConfigApplicationContext(Beans::class.java).use { context ->
            val inventory = context.getBean(Inventory::class.java)
            val plain = ServiceCatalog.of(Inventory())
            val spring = ServiceCatalog.from(context, Stock::class.java)
            val prices = Prices()
            val mixed = ServiceCatalog.combine(listOf(spring, ServiceCatalog.of(prices)))
            val provider = RhinoProvider()
            val defaultSandbox = ServiceSandbox(provider)
            val caller = Thread.currentThread()
            fun checkThread(
                catalog: ServiceCatalog,
                expression: String = "stock.count(sku)",
                sandbox: ServiceSandbox = defaultSandbox,
                onCaller: Boolean = true,
            ) {
                val env = ServiceEnvironment(catalog, String::class.java, Int::class.javaObjectType)
                    .withAccess { _, _ -> (Thread.currentThread() === caller) == onCaller }
                val result = sandbox.run(env, env.program("function main(sku) { return $expression; }"), "ABC")
                assertEquals(Status.ACCEPTED, result.status)
                assertEquals(3, result.value)
            }
            checkThread(plain)
            checkThread(spring)
            checkThread(mixed, "prices.quote(sku, 1)")
            checkThread(mixed.select(arrayOf(inventory)))
            checkThread(mixed.select(arrayOf(prices)), "prices.quote(sku, 1)", ServiceSandbox(provider, SandboxPolicy()))
            val detached = ServiceSandbox(provider, CallbackThread.PROVIDER)
            checkThread(mixed, sandbox = detached, onCaller = false)
            checkThread(mixed, "prices.quote(sku, 1)", detached, onCaller = false)
        }
    }

    @Test
    fun `Spring selection limits discovery even when a bean has two annotated views`() {
        AnnotationConfigApplicationContext(Beans::class.java).use { context ->
            val catalog = ServiceCatalog.from(context, Stock::class.java)
            val function = catalog.functions.single()
            assertEquals("stock.count", function.operation)
            assertEquals("Shop inventory", function.serviceDescription)
            assertEquals("Available units", function.description)
            assertEquals(3, function.maxCalls)
            assertEquals("sku", function.parameters.single().name)
            assertEquals("Product code", function.parameters.single().description)
            assertEquals(Reply.Denied, catalog.invoke("audit.last", json.readTree("{}")))
            assertEquals(Reply.Denied, catalog.invoke("stock.clear", json.readTree("{}")))
            assertThrows(UnsupportedOperationException::class.java) { (catalog.functions as MutableList<*>).clear() }
            assertThrows(UnsupportedOperationException::class.java) { (function.parameters as MutableList<*>).clear() }
        }
    }

    @Test
    fun `both proxy styles execute the annotated interface once and reject invalid calls before advice`() {
        for (classProxy in listOf(false, true)) {
            var calls = 0
            val proxy = ProxyFactory(Inventory()).apply {
                isProxyTargetClass = classProxy
                addAdvice(MethodInterceptor { calls++; it.proceed() })
            }.proxy
            val catalog = ServiceCatalog.of(proxy)
            assertEquals(listOf("audit.last", "stock.count"), catalog.functions.map { it.operation })
            for (bad in listOf("null", "[]", "{}", """{"code":"ABC"}""", """{"sku":2}""",
                """{"sku":null}""", """{"sku":"ABC","shop":"B"}""")) {
                assertEquals(Reply.Denied, catalog.invoke("stock.count", json.readTree(bad)), bad)
            }
            assertEquals(0, calls)
            val reply = catalog.invoke("stock.count", json.readTree("""{"sku":"ABCD"}"""))
            assertEquals(Reply.Released(json.readTree("4")), reply)
            assertEquals(1, calls)
        }
    }

    @CodeModeService(name = "prices", description = "Retail prices")
    open class Prices {
        @CodeModeRead("Price in cents")
        open fun quote(sku: String, quantity: Int) = sku.length * quantity
    }

    @Test
    fun `class annotations survive CGLIB and Kotlin parameter names bind regardless of order`() {
        var calls = 0
        val proxy = ProxyFactory(Prices()).apply {
            isProxyTargetClass = true
            addAdvice(MethodInterceptor { calls++; it.proceed() })
        }.proxy
        val catalog = ServiceCatalog.of(proxy)
        val function = catalog.functions.single()
        assertEquals(8, function.maxCalls)
        assertEquals(listOf("sku", "quantity"), function.parameters.map { it.name })
        val reply = catalog.invoke("prices.quote", json.readTree("""{"quantity":2,"sku":"ABC"}"""))
        assertEquals(Reply.Released(json.readTree("6")), reply)
        assertEquals(1, calls)
    }

    @CodeModeService(name = "stock", description = "Conflicting service")
    class Duplicate { @CodeModeRead("Other count") fun other() = 1 }

    @CodeModeService(name = "JSON", description = "Reserved service")
    class Reserved { @CodeModeRead("Count") fun count() = 1 }

    @CodeModeService(name = "bad-name", description = "Invalid identifier")
    class Invalid { @CodeModeRead("Count") fun count() = 1 }

    @CodeModeService(name = "data", description = "Hidden alongside valid method")
    class Hidden {
        @CodeModeRead("Count") fun count() = 1
        @CodeModeRead("Private") private fun secret() = 2
    }

    @CodeModeService(name = "data", description = "Overloads")
    class Overloaded {
        @CodeModeRead("Count") fun count() = 1
        @CodeModeRead("Count by code") fun count(code: String) = code.length
    }

    @CodeModeService(name = "data", description = "Unsupported return")
    class Nullable { @CodeModeRead("Count") fun count(): Int? = null }

    @CodeModeService(name = "data", description = "Duplicate fields")
    class DuplicateFields {
        @CodeModeRead("Sum") fun sum(a: Int, @CodeModeParam(name = "a") b: Int) = a + b
    }

    @Test
    fun `invalid declarations fail before a program is generated`() {
        for (bean in listOf(Any(), Reserved(), Invalid(), Hidden(), Overloaded(), Nullable(), DuplicateFields())) {
            assertThrows(IllegalArgumentException::class.java, { ServiceCatalog.of(bean) }, bean.javaClass.name)
        }
        assertThrows(IllegalArgumentException::class.java) { ServiceCatalog.of(Inventory(), Duplicate()) }
        assertThrows(IllegalArgumentException::class.java) { ServiceCatalog.of(Prices(), Prices()) }
    }
}
