package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.live.LiveAuthor
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.live.*
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.services.remote.RemoteWorker
import com.embabel.agent.codemode.prototype.services.spi.JavaScript
import com.embabel.agent.codemode.prototype.services.spi.ServiceLanguage
import com.embabel.agent.codemode.prototype.services.writes.DiscountStore
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.test.integration.IntegrationTestUtils
import org.aopalliance.intercept.MethodInterceptor
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.springframework.aop.framework.ProxyFactory
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import com.embabel.agent.core.Agent as CoreAgent

/** This calling convention deliberately supports only the renewal fixture. */
internal abstract class RenewalLanguage : ServiceLanguage {
    final override fun validate(schema: ServiceSchema) {
        require(schema.input == "{}" && schema.result == "{customerIds: string[]}" && schema.functions.none { it.isWrite })
        val signatures = schema.functions.associate { f ->
            f.operation to (f.parameters.map { it.name to it.type } to f.returns)
        }
        require(signatures == mapOf(
            "customerService.renewing" to (emptyList<Pair<String, String>>() to "string[]"),
            "orderService.completed" to (listOf("customerId" to "string") to "integer"),
            "pricingService.eligible" to (listOf("completedOrders" to "integer") to "boolean"),
        )) { "This worker requires the three renewal reads" }
    }

    final override fun link(source: String, schema: ServiceSchema) = source
}

/** No business algorithm or expected IDs are supplied to the author. */
@Agent(description = "Review renewing customers", actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
class RenewalReview(
    private val customers: CustomerService,
    private val orders: OrderService,
    private val pricing: PricingService,
) {
    @Action
    @AchievesGoal(description = "Produce a renewal report")
    fun review(request: UserInput, context: OperationContext): RenewalReport =
        context.codeMode().withServices(customers, orders, pricing).createObject<RenewalReport>(request.content)
}

internal abstract class RenewalComparison(
    private val language: ServiceLanguage,
    private val extension: String,
    private val worker: RemoteWorker?,
    private val series: String = extension,
) {
    @TempDir lateinit var scratch: Path

    @Test fun eligible() = compare("eligible", "Identify customers eligible for a renewal discount", listOf("C41", "C73"))

    @Test fun top() = compare("top", "Of the customers who qualify for a renewal discount, return only the one " +
        "with the most completed orders. Break ties in report order.", listOf("C73"))

    @Test fun median() = compare("median", "Return renewing customers whose completed order count is strictly " +
        "below the median of all renewing customers' counts. Preserve report order. Ignore discount eligibility.", listOf("C25"))

    private fun compare(name: String, task: String, expected: List<String>) {
        val output = Files.createDirectories(Path.of("target", "renewals", series, name))
        Files.deleteIfExists(output.resolve("trace.txt"))
        val author = LiveAuthor(Path.of(System.getenv("CODE_MODE_RENEWAL_AUTHOR")), Files.createDirectory(scratch.resolve("author")),
            output, extension)
        val remote = RemoteProvider(worker = worker)
        assertEquals(language.id, remote.profile.languageId)
        val calls = CopyOnWriteArrayList<String>()
        AnnotationConfigApplicationContext().use { spring ->
            fun register(key: String, service: Any) {
                val proxy = ProxyFactory(service).apply {
                    isProxyTargetClass = true
                    addAdvice(MethodInterceptor { invocation ->
                        if (invocation.method.declaringClass == service.javaClass) calls.add("$key.${invocation.method.name}")
                        invocation.proceed()
                    })
                }.proxy
                spring.beanFactory.registerSingleton(key, proxy)
            }
            val orders = OrderService()
            register("customerService", CustomerService())
            register("orderService", orders)
            register("pricingService", PricingService(orders, DiscountStore(scratch)))
            val env = ProgrammingEnvironment(ServiceSandbox(remote), language) {
                ServiceCatalog.of(spring.getBean(CustomerService::class.java), spring.getBean(OrderService::class.java),
                    spring.getBean(PricingService::class.java))
            }
            spring.beanFactory.registerSingleton("environment", env)
            spring.register(RenewalReview::class.java)
            spring.refresh()
            val agent = AgentMetadataReader().createAgentMetadata(spring.getBean(RenewalReview::class.java)) as CoreAgent
            val process = IntegrationTestUtils.dummyAgentPlatform(author, spring)
                .createAgentProcess(agent, ProcessOptions.DEFAULT, mapOf("request" to UserInput(task)))
            val run = runCatching { process.run().resultOfType(RenewalReport::class.java) }
            val session = remote.sessions.singleOrNull()
            val trace = listOf(
                "Task: $task",
                "Language: ${language.id}",
                "Author requests: ${author.requests}",
                "Worker: ${session?.worker} ${session?.runtime}",
                "Draft SHA-256: ${RemoteProvider.sha256(author.source)}",
                "Linked SHA-256: ${session?.sha256}",
                "Callbacks: ${session?.operations?.joinToString()}",
                "Spring advice: ${calls.joinToString()}",
                "Worker diagnostic: ${session?.diagnostic ?: "none"}",
                "Returned: ${run.getOrNull()}",
                "Expected: $expected",
            ).joinToString("\n")
            Files.writeString(output.resolve("trace.txt"), trace + "\n")
            println(trace)
            assertEquals(1, author.requests)
            val executed = requireNotNull(session) { "Worker did not acknowledge this draft" }
            assertEquals(RemoteProvider.sha256(executed.source), executed.sha256)
            if (language === JavaScript) assertTrue(executed.source.contains(author.source))
            else assertEquals(author.source, executed.source)
            assertEquals(calls, executed.operations)
            assertTrue(calls.isNotEmpty())
            assertTrue(calls.all { it in setOf("customerService.renewing", "orderService.completed", "pricingService.eligible") })
            val prompt = Files.readString(output.resolve("prompt.txt"))
            assertTrue("Task: $task" in prompt)
            val catalog = ServiceCatalog.of(spring.getBean(CustomerService::class.java),
                spring.getBean(OrderService::class.java), spring.getBean(PricingService::class.java))
            val services = ServiceEnvironment(catalog, Unit::class.java, RenewalReport::class.java)
                .withLanguage(language).languageServices
            assertTrue(services.instructions in prompt)
            for (hidden in listOf("C41", "C25", "C73", "internalNotes", "applyDiscount", "payments")) {
                assertFalse(hidden in prompt || hidden in executed.source)
            }
            assertEquals(RenewalReport(expected), run.getOrThrow())
            assertEquals(1, process.history.size)
        }
    }
}

@EnabledIfEnvironmentVariable(named = "CODE_MODE_RENEWAL_AUTHOR", matches = ".+")
@EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
internal class JavaScriptRenewalTest : RenewalComparison(JavaScript, "js", null)
