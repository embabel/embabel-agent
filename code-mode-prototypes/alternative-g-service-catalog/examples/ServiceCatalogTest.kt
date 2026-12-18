package com.embabel.agent.codemode.prototype.g.examples

import com.embabel.agent.codemode.prototype.f.api.Reply
import com.embabel.agent.codemode.prototype.f.api.Status
import com.embabel.agent.codemode.prototype.f.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.g.api.ScriptParam
import com.embabel.agent.codemode.prototype.g.api.ScriptRead
import com.embabel.agent.codemode.prototype.g.api.ScriptService
import com.embabel.agent.codemode.prototype.g.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.g.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.g.api.ServiceSandbox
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

    @ScriptService("stock", "Shop inventory")
    interface Stock {
        @ScriptRead("Available units", maxCalls = 3)
        fun count(@ScriptParam("sku", "Product code") code: String): Int

        fun clear()
    }

    @ScriptService("audit", "Inventory history")
    interface Audit {
        @ScriptRead("Last count")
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
    fun `one sandbox chooses caller dispatch per selected Spring binding and keeps plain objects independent`() {
        AnnotationConfigApplicationContext(Beans::class.java).use { context ->
            val inventory = context.getBean(Inventory::class.java)
            val plain = ServiceCatalog.of(Inventory())
            val spring = ServiceCatalog.from(context, Stock::class.java)
            val prices = Prices()
            val mixed = ServiceCatalog.combine(listOf(spring, ServiceCatalog.of(prices)))
            val sandbox = ServiceSandbox(RhinoProvider())
            val caller = Thread.currentThread()
            fun checkThread(catalog: ServiceCatalog, onCaller: Boolean, expression: String = "stock.count(sku)") {
                val env = ServiceEnvironment(catalog, String::class.java, Int::class.javaObjectType)
                    .withAccess { _, _ -> (Thread.currentThread() === caller) == onCaller }
                val result = sandbox.run(env, env.program("function main(sku) { return $expression; }"), "ABC")
                assertEquals(Status.ACCEPTED, result.status)
                assertEquals(3, result.value)
            }
            checkThread(plain, false)
            checkThread(spring, true)
            checkThread(mixed, true, "prices.quote(sku, 1)")
            checkThread(mixed.select(arrayOf(inventory)), true)
            checkThread(mixed.select(arrayOf(prices)), false, "prices.quote(sku, 1)")
            checkThread(plain, false)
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

    @ScriptService("prices", "Retail prices")
    open class Prices {
        @ScriptRead("Price in cents")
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

    @ScriptService("stock", "Conflicting service")
    class Duplicate { @ScriptRead("Other count") fun other() = 1 }

    @ScriptService("JSON", "Reserved service")
    class Reserved { @ScriptRead("Count") fun count() = 1 }

    @ScriptService("bad-name", "Invalid identifier")
    class Invalid { @ScriptRead("Count") fun count() = 1 }

    @ScriptService("data", "Hidden alongside valid method")
    class Hidden {
        @ScriptRead("Count") fun count() = 1
        @ScriptRead("Private") private fun secret() = 2
    }

    @ScriptService("data", "Overloads")
    class Overloaded {
        @ScriptRead("Count") fun count() = 1
        @ScriptRead("Count by code") fun count(code: String) = code.length
    }

    @ScriptService("data", "Unsupported return")
    class Nullable { @ScriptRead("Count") fun count(): Int? = null }

    @ScriptService("data", "Duplicate fields")
    class DuplicateFields {
        @ScriptRead("Sum") fun sum(a: Int, @ScriptParam("a") b: Int) = a + b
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
