package com.embabel.agent.codemode.prototype.services.environment

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.CodeModeParam
import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeScope
import com.embabel.agent.api.annotation.CodeModeService
import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.annotation.LlmTool
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.services.spring.EnableCodeModeServices
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.spi.codemode.CodeModeProvider
import com.embabel.agent.spi.codemode.CodeModeRequest
import com.embabel.agent.test.integration.IntegrationTestUtils
import org.aopalliance.intercept.MethodInterceptor
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.aop.framework.ProxyFactory
import org.springframework.aop.scope.ScopedProxyUtils
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Lazy
import org.springframework.context.annotation.Scope
import org.springframework.context.annotation.ScopedProxyMode
import org.springframework.context.support.SimpleThreadScope
import org.springframework.stereotype.Service

class ServiceScanTest {

    @Configuration(proxyBeanMethods = false)
    @EnableCodeModeServices
    class ScanConfig {
        @Bean fun sandbox() = ServiceSandbox(RhinoProvider())
        @Bean @Lazy fun unrelated(): String = error("Unrelated bean initialized")
    }

    @Configuration(proxyBeanMethods = false)
    class PlainConfig {
        @Bean fun sandbox() = ServiceSandbox(RhinoProvider())
    }

    @Service
    @CodeModeService(description = "Customer account ledger")
    class AccountLedger {
        var closed = 0

        @CodeModeRead("Look up the tier of a customer", returns = "tier name such as gold")
        fun tier(@CodeModeParam(description = "Customer identifier") customerId: String) =
            if (customerId == "C7") "gold" else "bronze"

        fun audit(customerId: String) = "audit-$customerId"

        @LlmTool(description = "Tool-only ledger lookup")
        fun lookup(customerId: String) = "lookup-$customerId"

        @CodeModeWrite("Close an account")
        fun close(customerId: String): Int = ++closed
    }

    @Service
    class ProductCatalog {
        @CodeModeRead("Current list price of a product")
        fun price(sku: String) = if (sku == "tea") 12 else 0
    }

    data class ScanReport(val tier: String, val price: Int, val visible: List<String>)
    data class Visibility(val tier: String, val visible: List<String>)

    @Agent(description = "Summarize an account with every scanned service", actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    class ScanSummarizer {
        @Action
        @AchievesGoal(description = "Summarize an account")
        fun summarize(request: UserRequest, context: OperationContext): ScanReport =
            context.codeMode().createObject<ScanReport>(request.text)
    }

    @Agent(description = "Read only the ledger by declared ceiling", actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @CodeModeScope(AccountLedger::class)
    class LedgerCeiling {
        @Action
        @AchievesGoal(description = "Report the ledger view")
        fun report(request: UserRequest, context: OperationContext): Visibility =
            context.codeMode().createObject<Visibility>(request.text)
    }

    @Agent(description = "Read only the injected ledger", actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    class InjectedLedger(private val ledger: AccountLedger) {
        @Action
        @AchievesGoal(description = "Report the ledger view")
        fun report(request: UserRequest, context: OperationContext): Visibility =
            context.codeMode().withServices(ledger).createObject<Visibility>(request.text)
    }

    private val probe = """
        var names = {accountLedger: typeof accountLedger, productCatalog: typeof productCatalog,
          audit: typeof accountLedger.audit, lookup: typeof accountLedger.lookup, close: typeof accountLedger.close};
        var visible = [];
        for (var k in names) if (names[k] !== 'undefined') visible.push(k);
    """.trimIndent()

    private fun <T> run(model: EnvironmentModel, agentType: Class<*>, result: Class<T>): T =
        AnnotationConfigApplicationContext().use { spring ->
            spring.register(ScanConfig::class.java, AccountLedger::class.java, ProductCatalog::class.java, agentType)
            spring.refresh()
            assertEquals(1, spring.getBeansOfType(CodeModeProvider::class.java).size)
            val platform = IntegrationTestUtils.dummyAgentPlatform(model, spring)
            val process = platform.createAgentProcess(metadata(spring.getBean(agentType)), ProcessOptions.DEFAULT,
                mapOf("request" to UserRequest("Report the account tier for C7")))
            process.run().resultOfType(result).also {
                assertEquals(0, spring.getBean(AccountLedger::class.java).closed)
            }
        }

    @Test fun `enable imports one provider exposing every CodeModeRead on scanned beans`() {
        val model = EnvironmentModel("""
            function main(input) {
              $probe
              return {tier: accountLedger.tier("C7"), price: productCatalog.price("tea"), visible: visible};
            }
        """.trimIndent(), "service-scan", null)
        val report = run(model, ScanSummarizer::class.java, ScanReport::class.java)
        assertEquals(ScanReport("gold", 12, listOf("accountLedger", "productCatalog")), report)
        val prompt = model.prompts.single()
        assertTrue(listOf("accountLedger.tier", "Customer account ledger", "Look up the tier of a customer",
            "tier name such as gold", "customerId", "Customer identifier",
            "productCatalog.price", "Current list price of a product", "sku").all(prompt::contains), prompt)
        assertFalse(listOf("accountLedger.audit", "accountLedger.lookup", "Tool-only ledger lookup",
            "accountLedger.close", "Close an account").any(prompt::contains), prompt)
    }

    @Test fun `declared service ceiling or injected withServices hides the sibling from model and JS`() {
        for (agent in listOf(LedgerCeiling::class.java, InjectedLedger::class.java)) {
            val model = EnvironmentModel("""
                function main(input) {
                  $probe
                  return {tier: accountLedger.tier("C7"), visible: visible};
                }
            """.trimIndent(), "service-scan-narrow", null)
            val report = run(model, agent, Visibility::class.java)
            assertEquals(Visibility("gold", listOf("accountLedger")), report, agent.simpleName)
            val prompt = model.prompts.single()
            assertTrue("accountLedger.tier" in prompt && "Customer account ledger" in prompt, prompt)
            assertFalse(listOf("productCatalog", "ProductCatalog", "Current list price").any(prompt::contains), prompt)
        }
    }

    interface BalanceLookup {
        @CodeModeRead("Get the current balance")
        fun balance(): Int
    }

    @CodeModeService("Balances for the current account")
    open class Billing : BalanceLookup {
        override fun balance() = 42
    }

    @Test fun `a description on the implementation enriches the interface without replacing its proxy`() {
        for (classProxy in listOf(false, true)) {
            var calls = 0
            val proxy = ProxyFactory(Billing()).apply {
                isProxyTargetClass = classProxy
                addAdvice(MethodInterceptor { calls++; it.proceed() })
            }.proxy
            AnnotationConfigApplicationContext().use { spring ->
                spring.beanFactory.registerSingleton("billing", proxy)
                spring.register(ScanConfig::class.java)
                spring.refresh()
                val context = TestContexts.registered()
                val root = spring.getBean(CodeModeProvider::class.java).invocation(CodeModeRequest(context))
                assertThrows(IllegalArgumentException::class.java) { root.withViews(Billing::class.java) }
                context.expectResponse(Draft("function main(input) { return balanceLookup.balance(); }"))
                assertEquals(42, root.withServices(proxy).createObject<Int>("Balance"))
                assertTrue("Balances for the current account" in context.llmInvocations.single().prompt)
                assertEquals(1, calls)
            }
        }
    }

    @Service
    @Scope("caller", proxyMode = ScopedProxyMode.TARGET_CLASS)
    class CurrentBalance {
        var cents = 21
        @CodeModeRead fun balance() = cents
    }

    @Test fun `scan selects the scoped proxy and resolves the current receiver for each invocation`() {
        AnnotationConfigApplicationContext().use { spring ->
            val scope = SimpleThreadScope()
            spring.beanFactory.registerScope("caller", scope)
            spring.register(ScanConfig::class.java, CurrentBalance::class.java)
            spring.refresh()
            val provider = spring.getBean(CodeModeProvider::class.java)
            val proxy = spring.getBean(CurrentBalance::class.java)
            val name = spring.getBeanNamesForType(CurrentBalance::class.java).single { !ScopedProxyUtils.isScopedTarget(it) }
            val targetName = ScopedProxyUtils.getTargetBeanName(name)
            for (amount in listOf(42, 21)) {
                val context = TestContexts.registered()
                if (amount == 42) proxy.cents = amount
                val root = provider.invocation(CodeModeRequest(context))
                val target = spring.getBean(targetName)
                assertThrows(IllegalArgumentException::class.java) { root.withServices(target) }
                context.expectResponse(Draft("function main(input) { return currentBalance.balance(); }"))
                assertEquals(amount, root.withServices(proxy).createObject<Int>("Balance"))
                scope.remove(targetName)
            }
        }
    }

    class InvalidRead {
        @CodeModeRead fun find(id: String?): String = id.orEmpty()
    }

    @Scope("prototype")
    class PrototypeBalance {
        init { error("Raw service instantiated") }
        @CodeModeRead fun balance() = 1
    }

    @Scope("caller")
    class UnproxiedBalance {
        init { error("Raw service instantiated") }
        @CodeModeRead fun balance() = 1
    }

    @Test fun `refresh fails on an invalid read or a raw non-singleton service before creating it`() {
        for ((type, expected) in listOf(InvalidRead::class.java to "Nullable types",
            PrototypeBalance::class.java to "scoped proxy", UnproxiedBalance::class.java to "scoped proxy")) {
            AnnotationConfigApplicationContext().use { spring ->
                spring.beanFactory.registerScope("caller", SimpleThreadScope())
                spring.register(ScanConfig::class.java, type)
                val error = assertThrows(Exception::class.java) { spring.refresh() }
                val messages = generateSequence<Throwable>(error) { it.cause }.mapNotNull { it.message }.toList()
                assertTrue(messages.any { expected in it }, messages.toString())
                assertTrue(messages.none { "Raw service instantiated" in it }, messages.toString())
            }
        }
    }

    @Test fun `without EnableCodeModeServices no provider is imported`() {
        AnnotationConfigApplicationContext(PlainConfig::class.java, AccountLedger::class.java, ProductCatalog::class.java).use {
            assertTrue(it.getBeansOfType(CodeModeProvider::class.java).isEmpty())
        }
    }
}
