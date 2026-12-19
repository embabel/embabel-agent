package com.embabel.agent.codemode.prototype.services.writes

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.ServiceCall
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.api.Outcome
import com.embabel.agent.codemode.prototype.sandbox.live.LiveAuthor
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.live.CustomerService
import com.embabel.agent.codemode.prototype.services.live.OrderService
import com.embabel.agent.codemode.prototype.services.live.PricingService
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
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
import org.springframework.aop.support.AopUtils
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import tools.jackson.databind.JsonNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import com.embabel.agent.core.Agent as CoreAgent

private const val APPLY = "pricingService.applyDiscount"
private const val TASK = "Apply the renewal discount to every eligible customer in renewal order. " +
    "Check each customer's completed orders against pricing eligibility first. " +
    "Return the exact discount receipts in that order."

data class AppliedDiscounts(val receipts: List<DiscountReceipt>)
internal data class DiscountAttempt(val outcome: Outcome<AppliedDiscounts>)

/** A trusted approval for this fixture's tenant, renewal period and campaign. */
internal class Approval(private val store: DiscountStore, private val approved: List<String>) {
    fun allows(args: JsonNode) = args.path("customerId").asString() in approved

    fun confirm(report: AppliedDiscounts, calls: List<ServiceCall>): Assessment<AppliedDiscounts> {
        val durable = approved.map { store.find(it) ?: return Assessment.Rejected("Missing discount for $it") }
        val writes = calls.filter { it.isWrite }
        if (writes.map { it.arguments.path("customerId").asString() } != approved ||
            writes.map { it.value.path("receiptId").asString() } != durable.map { it.receiptId } ||
            report.receipts != durable) return Assessment.Rejected("Report does not match committed discounts")
        return Assessment.Supported(report)
    }
}

@Agent(description = "Apply authorized renewal discounts")
internal class ApplyDiscountAgent(
    private val customers: CustomerService,
    private val orders: OrderService,
    private val pricing: PricingService,
    private val approval: Approval,
    private val sandbox: ServiceSandbox,
) {
    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Record the outcome of one attempt")
    fun apply(request: UserInput, context: OperationContext): DiscountAttempt {
        val outcome = ServicePrograms.using(context, sandbox)
            .withServices(customers, orders, pricing)
            .allowWrite(PricingService::applyDiscount, approval::allows)
            .run(request.content, AppliedDiscounts::class.java, approval::confirm)
        return DiscountAttempt(outcome)
    }
}

class RenewalWriteTest {
    @TempDir lateinit var directory: Path
    private val approved = listOf("C41", "C73")

    @Test
    fun `an approved call still has to pass the pricing rule`() {
        Host(directory).use { host ->
            val env = host.environment(listOf("C25"))
            val program = env.program("function main(input) { return {receipts: [pricingService.applyDiscount('C25')]}; }")
            val outcome = ServiceSandbox(RhinoProvider()).run(env, program, Unit)
            assertEquals(Disposition.FAILED, outcome.receipts.single().disposition)
            assertNull(host.store.find("C25"))
            assertEquals(10_000, host.store.balance("C25"))
        }
    }

    @Test
    fun `an invalid report cannot undo a commit and a revoked grant cannot retrieve its receipt`() {
        Host(directory).use { host ->
            val env = host.environment(approved)
            val program = env.program("""
                function main(input) {
                  pricingService.applyDiscount('C41');
                  return {receipts: []};
                }
            """.trimIndent())
            val sandbox = ServiceSandbox(RhinoProvider())
            assertEquals(Status.REJECTED, sandbox.run(env, program, Unit).status)
            val committed = requireNotNull(host.store.find("C41"))
            val denied = sandbox.run(host.environment(emptyList()), program, Unit)
            assertEquals(Disposition.DENIED, denied.receipts.single().disposition)
            assertNull(denied.value)
            assertEquals(listOf(committed), host.proxyReplies.toList())
            assertEquals(9_000, host.store.balance("C41"))
        }
    }

    @Test
    fun `the same Action applies two discounts with a local worker`() {
        val author = ScriptedLlmOperations().returnObject(Draft("""
            function main(input) {
              var receipts = [];
              customerService.renewing().forEach(function(id) {
                if (pricingService.eligible(orderService.completed(id))) {
                  receipts.push(pricingService.applyDiscount(id));
                }
              });
              return {receipts:receipts};
            }
        """.trimIndent()))
        Host(directory).use { host ->
            val outcome = host.attempt(author, ServiceSandbox(RhinoProvider()))
            assertEquals(Status.ACCEPTED, outcome.status)
            assertEquals(approved, outcome.value!!.receipts.map { it.customerId })
            assertEquals(approved, host.proxyReplies.map { it.customerId })
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_WRITE_AUTHOR", matches = ".+")
    fun `worker dies after commit and a fresh worker retries the original draft`(@TempDir authorDir: Path) {
        val artifacts = Path.of("target", "live-write")
        val author = LiveAuthor(Path.of(System.getenv("CODE_MODE_WRITE_AUTHOR")), authorDir, artifacts)
        val log = FlowLog("write/remote-retry")
        lateinit var client: Process
        val doomed = RemoteProvider(crashAfter = APPLY) { client = it }
        val (first, committed) = Host(directory).use { host ->
            val first = host.attempt(author, ServiceSandbox(doomed))
            assertEquals(Status.INDETERMINATE, first.status, first.gaps.toString())
            assertNull(first.value)
            assertTrue(client.waitFor(3, TimeUnit.SECONDS))
            assertEquals(86, client.exitValue())
            val session = doomed.sessions.single()
            assertEquals(APPLY, session.operations.last())
            assertEquals(session.operations, first.receipts.map { it.operation })
            assertEquals(Disposition.RELEASED, first.receipts.single { it.isWrite }.disposition)
            val receipt = host.proxyReplies.single()
            assertEquals("C41", receipt.customerId)
            assertEquals(1_000, receipt.amountCents)
            assertEquals(9_000, receipt.balanceCents)
            log.existing("PromptRunner.createObject", "one draft, source SHA-256 ${RemoteProvider.sha256(author.source)}")
            log.existing("First worker", "${session.worker} ${session.runtime}, linked SHA-256 ${session.sha256}")
            log.existing("Spring proxy returned", receipt.toString())
            log.existing("Remote process", "exit ${client.exitValue()} before the write reply, EOF")
            log.proposed("First attempt", "${first.status}, no report, ${first.receipts.last()}")
            first to receipt
        }
        val saved = requireNotNull(first.program)
        assertEquals(author.source, saved.source)
        val prompt = Files.readString(artifacts.resolve("prompt.txt"))
        assertTrue("WRITE $APPLY" in prompt)
        for (id in listOf("C41", "C25", "C73")) assertFalse(id in prompt)
        // Reopen the database and rebuild the Spring proxy before deciding whether to retry.
        Host(directory).use { host ->
            assertEquals(committed, host.store.find("C41"))
            assertEquals(9_000, host.store.balance("C41"))
            assertNull(host.store.find("C73"))
            assertEquals(10_000, host.store.balance("C73"))
            log.existing("Reopened store", "C41=${host.store.balance("C41")}, C73=${host.store.balance("C73")} cents")
            val fresh = RemoteProvider()
            val retry = ServiceSandbox(fresh).run(host.environment(approved), saved, Unit)
            assertEquals(Status.ACCEPTED, retry.status, retry.gaps.toString())
            assertSame(saved, retry.program)
            assertEquals(1, author.requests)
            val session = fresh.sessions.single()
            assertNotEquals(doomed.sessions.single().worker, session.worker)
            assertEquals(doomed.sessions.single().sha256, session.sha256)
            assertTrue(session.source.contains(saved.source))
            assertEquals(session.operations, retry.receipts.map { it.operation })
            assertEquals(2, retry.receipts.count { it.isWrite && it.disposition == Disposition.RELEASED })
            assertEquals(committed, host.proxyReplies.first())
            assertEquals(approved, host.proxyReplies.map { it.customerId })
            assertEquals(host.proxyReplies.toList(), retry.value!!.receipts)
            assertEquals(9_000, host.store.balance("C41"))
            assertEquals(9_000, host.store.balance("C73"))
            assertEquals(10_000, host.store.balance("C25"))
            assertNull(host.store.find("C25"))
            log.existing("Retry worker", "${session.worker} ${session.runtime}, linked SHA-256 ${session.sha256}")
            log.existing("Retry proxy replies", host.proxyReplies.joinToString())
            log.proposed("Retry attempt", "${retry.status}, same program ${saved.digest}, ${author.requests} model request total")
            log.existing("Final balances", listOf("C41", "C25", "C73").joinToString { "$it=${host.store.balance(it)} cents" })
            log.publish()
        }
    }

    private inner class Host(path: Path) : AutoCloseable {
        val store = DiscountStore(path)
        val proxyReplies = CopyOnWriteArrayList<DiscountReceipt>()
        private val spring = AnnotationConfigApplicationContext()
        private val customers = CustomerService()
        private val orders = OrderService()
        private val pricing: PricingService

        init {
            val factory = ProxyFactory(PricingService(orders, store))
            factory.isProxyTargetClass = true
            factory.addAdvice(MethodInterceptor { call ->
                call.proceed().also { if (call.method.name == "applyDiscount") proxyReplies.add(it as DiscountReceipt) }
            })
            spring.beanFactory.registerSingleton("customerService", customers)
            spring.beanFactory.registerSingleton("orderService", orders)
            spring.beanFactory.registerSingleton("pricingService", factory.proxy)
            spring.refresh()
            pricing = spring.getBean(PricingService::class.java)
            assertTrue(AopUtils.isCglibProxy(pricing))
        }

        fun environment(ids: List<String>): ServiceEnvironment<Unit, AppliedDiscounts> {
            val approval = Approval(store, ids)
            val catalog = ServiceCatalog.of(customers, orders, pricing).allowWrite(PricingService::applyDiscount, approval::allows)
            return ServiceEnvironment(catalog, Unit::class.java, AppliedDiscounts::class.java)
                .withAssessment { _, report, calls -> approval.confirm(report, calls) }
        }

        fun attempt(author: LlmOperations, sandbox: ServiceSandbox): Outcome<AppliedDiscounts> {
            val action = ApplyDiscountAgent(customers, orders, pricing, Approval(store, approved), sandbox)
            val agent = AgentMetadataReader().createAgentMetadata(action) as CoreAgent
            val platform = IntegrationTestUtils.dummyAgentPlatform(author)
            val process = platform.createAgentProcess(agent, ProcessOptions.DEFAULT, mapOf("request" to UserInput(TASK)))
            val result = process.run().resultOfType(DiscountAttempt::class.java)
            assertEquals(1, process.history.size)
            return result.outcome
        }

        override fun close() = spring.close()
    }
}
