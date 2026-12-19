package com.embabel.agent.codemode.prototype.services.environment

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.CodeModeScope
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.aop.*
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.services.spring.SpringServiceSandbox
import com.embabel.agent.codemode.prototype.usecases.FlowLog
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.test.integration.IntegrationTestUtils
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.transaction.support.TransactionSynchronizationManager as Transactions
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Path

private const val APPLY = "securedPricing.applyDiscount"
private const val POST = "renewalLedger.post"
private const val TASK = "Apply the renewal discount to test customer C41 once. Post the returned cents " +
    "to the ledger for C41 once, then return the integer returned by post. No other calls."

data class Posting(val cents: Int)

@Agent(description = "Post a renewal", actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
class PostRenewal(
    private val pricingService: SecuredPricing,
    private val renewalLedger: RenewalLedger,
    private val trace: CallTrace,
) {
    @Action
    @CodeModeScope(SecuredPricing::class, RenewalLedger::class)
    @AchievesGoal(description = "Post the approved discount")
    fun post(request: UserRequest, context: OperationContext): Posting {
        trace.record("action")
        val result = context.codeMode()
            .withServices(pricingService, renewalLedger)
            .withOperations(SecuredPricing::applyDiscount, RenewalLedger::post)
            .transactional()
            .run<Int>(request.text) { amount, calls ->
                trace.record("assess")
                if (amount == 1_000 && calls.map { it.operation } == listOf(APPLY, POST) &&
                    calls.all { it.isWrite && it.value.asInt() == amount }) Assessment.Supported(amount)
                else Assessment.Rejected("Discount and ledger must agree")
            }
        trace.record("return")
        check(result.status == Status.ACCEPTED) { "Unexpected outcome ${result.status} ${result.gaps}" }
        return Posting(requireNotNull(result.value))
    }
}

class FluentTransactionTest {
    @Test fun local() = compare(null, ambient = true)
    @Test fun `without an ambient transaction the sandbox commits both writes`() = compare(null, ambient = false)

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    fun remote(@TempDir scratch: Path) = compare(scratch, ambient = true)

    private fun compare(scratch: Path?, ambient: Boolean) {
        val previous = SecurityContextHolder.getContext()
        try {
            SecurityContextHolder.setContext(SecurityContextHolder.createEmptyContext().apply {
                authentication = TestingAuthenticationToken("agent-alex", null, "renewal:apply", "renewal:post")
            })
            AnnotationConfigApplicationContext(PricingConfig::class.java, RenewalLedger::class.java).use { spring ->
                val pricing = spring.getBean(SecuredPricing::class.java)
                val ledger = spring.getBean(RenewalLedger::class.java)
                val trace = spring.getBean(CallTrace::class.java)
                val manager = spring.getBean(JdbcTransactionManager::class.java)
                val jdbc = spring.getBean(JdbcTemplate::class.java)
                jdbc.execute("create table renewal_ledger(customer_id varchar primary key, cents int not null)")
                val remote = scratch?.let { RemoteProvider() }
                val sandbox = SpringServiceSandbox(remote ?: RhinoProvider(), manager)
                val environment = ProgrammingEnvironment(sandbox) {
                    ServiceCatalog.of(pricing, ledger, Knowledge())
                        .allowWrite(SecuredPricing::applyDiscount) { it.path("customerId").asString() == "C41" }
                        .allowWrite(RenewalLedger::post) { it.path("customerId").asString() == "C41" && it.path("cents").asInt() == 1_000 }
                }
                val model = EnvironmentModel("""
                    function main(input) {
                      var cents = securedPricing.applyDiscount("C41");
                      return renewalLedger.post("C41", cents);
                    }
                """.trimIndent(), "fluent", scratch) {
                    trace.record("draft")
                    check(!Transactions.isActualTransactionActive())
                    check(!Transactions.hasResource(requireNotNull(jdbc.dataSource)))
                }
                spring.beanFactory.registerSingleton("codeModeEnvironment", environment)
                val agent = metadata(PostRenewal(pricing, ledger, trace))
                val process = IntegrationTestUtils.dummyAgentPlatform(model, spring)
                    .createAgentProcess(agent, ProcessOptions.DEFAULT, mapOf("request" to UserRequest(TASK)))
                fun rows() = listOf("discount", "renewal_ledger", "caller_marker").map {
                    jdbc.queryForObject("select count(*) from $it", Int::class.javaObjectType)
                }
                fun invoke() {
                    val report = process.run().resultOfType(Posting::class.java)
                    assertEquals(Posting(1_000), report)
                    assertEquals(listOf(1, 1, if (ambient) 1 else 0), rows())
                }
                if (ambient) {
                    TransactionTemplate(manager).apply { name = "caller" }.executeWithoutResult { tx ->
                        jdbc.update("insert into caller_marker values (1)")
                        trace.record("outer")
                        invoke()
                        trace.record("resumed")
                        tx.setRollbackOnly()
                    }
                } else invoke()
                val after = rows()
                assertEquals(if (ambient) listOf(0, 0, 0) else listOf(1, 1, 0), after)
                val prompt = model.prompts.single()
                assertTrue("WRITE $APPLY" in prompt && "WRITE $POST" in prompt)
                assertFalse(listOf("knowledge.", "securedPricing.amountCents", "renewalLedger.entries").any(prompt::contains))
                fun event(phase: String) = trace.events.single { it.phase == phase }
                val held = requireNotNull(event("insert").resource)
                assertTrue(trace.events.all { it.thread === event("action").thread })
                assertNull(event("draft").resource)
                assertNull(event("draft").transaction)
                for (phase in listOf("body", "ledger-insert", "assess")) assertSame(held, event(phase).resource)
                for (phase in listOf("action", "return")) assertEquals(ambient, event(phase).resource === held)
                if (ambient) {
                    assertSame(held, event("outer").resource)
                    assertSame(held, event("resumed").resource)
                }
                val log = FlowLog("fluent/${model.label}${if (ambient) "" else "-new"}")
                log.existing("Author", "one draft SHA-256 ${RemoteProvider.sha256(model.source)}, active=false JDBC=false")
                remote?.sessions?.single()?.let { session ->
                    assertEquals(listOf(APPLY, POST), session.operations)
                    assertTrue(session.source.contains(model.source))
                    log.existing("Worker", "${session.worker} ${session.runtime} ${session.operations}, linked SHA-256 ${session.sha256}")
                }
                for (event in trace.events) log.existing(event.phase, "thread=${event.thread.threadId()} " +
                    "tx=${event.transaction} sameJdbc=${event.resource === held}")
                log.existing("After completion", "discount, ledger, marker rows=$after")
                log.publish()
            }
        } finally {
            SecurityContextHolder.setContext(previous)
        }
    }
}
