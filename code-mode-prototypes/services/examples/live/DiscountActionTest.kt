package com.embabel.agent.codemode.prototype.services.live

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeService
import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.live.LiveAuthor
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.services.writes.DiscountReceipt
import com.embabel.agent.codemode.prototype.services.writes.DiscountStore
import com.embabel.agent.codemode.prototype.usecases.FlowLog
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.core.internal.LlmOperations
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.test.integration.IntegrationTestUtils
import com.embabel.agent.test.integration.ScriptedLlmOperations
import org.aopalliance.intercept.MethodInterceptor
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.springframework.aop.framework.ProxyFactory
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.stereotype.Service
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import com.embabel.agent.core.Agent as CoreAgent

data class RenewalReport(val customerIds: List<String>)

@Agent(description = "Review customer renewal discounts")
class DiscountAgent(
    private val customerService: CustomerService,
    private val orderService: OrderService,
    private val pricingService: PricingService,
) {
    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Identify customers eligible for a renewal discount")
    fun review(request: UserInput, context: OperationContext): RenewalReport =
        context.codeMode()
            .withServices(customerService, orderService, pricingService)
            .createObject<RenewalReport>(request.content)
}

@Service
class CustomerService {
    @CodeModeRead("All customer IDs up for renewal, in report order", maxCalls = 1)
    fun renewing() = listOf("C41", "C25", "C73")

    fun internalNotes(): String = error("Private to the application")
}

@Service
class OrderService {
    @CodeModeRead("Number of completed orders for this customer")
    fun completed(customerId: String) = mapOf("C41" to 4, "C25" to 1, "C73" to 6).getValue(customerId)
}

@Service
class PricingService(private val orders: OrderService, private val discounts: DiscountStore) {
    @CodeModeRead("Whether this completed order count qualifies for a renewal discount")
    fun eligible(completedOrders: Int) = completedOrders >= 3

    @CodeModeWrite("Apply the fixed renewal discount to one eligible customer and return the receipt", maxCalls = 2)
    fun applyDiscount(customerId: String): DiscountReceipt {
        require(eligible(orders.completed(customerId))) { "Ineligible renewal" }
        return discounts.apply(customerId, amountCents = 1_000)
    }
}

@CodeModeService(name = "payments", description = "Customer payments")
class PaymentService {
    @CodeModeRead("Payment history")
    fun history(): String = error("This service does not participate in the Action")
}

class DiscountActionTest {
    @TempDir lateinit var database: Path
    @Test
    fun `the Action exposes only the three selected reads`() {
        val draft = Draft("""
            function main(input) {
              if (typeof payments !== 'undefined' || typeof customerService.internalNotes !== 'undefined'
                  || typeof pricingService.applyDiscount !== 'undefined') throw new Error('Unexpected method');
              return {customerIds: customerService.renewing().filter(function(id) {
                return pricingService.eligible(orderService.completed(id));
              })};
            }
        """.trimIndent())
        val author = ScriptedLlmOperations().returnObject(draft)
        exercise(author, RhinoProvider())
        assertEquals(1, author.promptsReceived.size)
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SERVICES_AUTHOR", matches = ".+")
    fun `live author chooses calls from just the selected services and runs on a second machine`(@TempDir dir: Path) {
        val artifacts = Path.of("target", "live-discount")
        val author = LiveAuthor(Path.of(System.getenv("CODE_MODE_SERVICES_AUTHOR")), dir, artifacts)
        val remote = RemoteProvider()
        val (report, reads) = exercise(author, remote)
        val prompt = Files.readString(artifacts.resolve("prompt.txt"))
        val worker = remote.sessions.single()
        assertEquals(1, author.requests)
        assertTrue(worker.source.contains(author.source))
        assertEquals(reads, worker.operations)
        for (method in reads.distinct()) assertTrue("$method(" in prompt)
        for (hidden in listOf("internalNotes", "applyDiscount", "payments", "C41", "C25", "C73")) {
            assertFalse(hidden in prompt || hidden in worker.source, hidden)
        }
        FlowLog("withServices/remote-live").apply {
            existing("PromptRunner.createObject", "${author.requests} request, ${reads.distinct().size} available methods, no customer rows")
            existing("Draft SHA-256", RemoteProvider.sha256(author.source))
            existing("Docker over SSH", "${worker.runtime}, container ${worker.worker}")
            existing("Linked JS SHA-256", worker.sha256)
            existing("Callback requests", worker.operations.joinToString())
            existing("Spring advice", reads.joinToString())
            proposed("createObject", report.toString())
            publish()
        }
    }

    private fun exercise(author: LlmOperations, provider: SandboxProvider): Pair<RenewalReport, List<String>> =
        AnnotationConfigApplicationContext().use { spring ->
            val calls = CopyOnWriteArrayList<String>()
            fun register(name: String, service: Any) {
                val proxy = ProxyFactory(service).apply {
                    isProxyTargetClass = true
                    addAdvice(MethodInterceptor { invocation ->
                        if (invocation.method.declaringClass == service.javaClass) calls.add("$name.${invocation.method.name}")
                        invocation.proceed()
                    })
                }.proxy
                spring.beanFactory.registerSingleton(name, proxy)
            }
            register("customerService", CustomerService())
            val orders = OrderService()
            register("orderService", orders)
            register("pricingService", PricingService(orders, DiscountStore(database)))
            val environment = ProgrammingEnvironment(ServiceSandbox(provider)) {
                ServiceCatalog.of(spring.getBean(CustomerService::class.java), spring.getBean(OrderService::class.java),
                    spring.getBean(PricingService::class.java), spring.getBean(PaymentService::class.java))
            }
            spring.beanFactory.registerSingleton("environment", environment)
            spring.register(PaymentService::class.java, DiscountAgent::class.java)
            spring.refresh()
            val action = spring.getBean(DiscountAgent::class.java)
            val agent = AgentMetadataReader().createAgentMetadata(action) as CoreAgent
            val platform = IntegrationTestUtils.dummyAgentPlatform(author, spring)
            val request = UserInput("Identify customers eligible for a renewal discount")
            val process = platform.createAgentProcess(agent, ProcessOptions.DEFAULT, mapOf("request" to request))
            val report = process.run().resultOfType(RenewalReport::class.java)
            assertEquals(1, process.history.size)
            assertEquals(RenewalReport(listOf("C41", "C73")), report)
            assertEquals(setOf("customerService.renewing", "orderService.completed", "pricingService.eligible"),
                calls.toSet())
            report to calls.toList()
        }
}
