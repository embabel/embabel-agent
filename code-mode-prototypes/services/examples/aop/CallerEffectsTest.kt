package com.embabel.agent.codemode.prototype.services.aop

import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Receipt
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.*
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.usecases.FlowLog
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.TimeUnit

/** A successful host call and an unsuccessful program can coexist. All drafts here are supplied. */
class CallerEffectsTest {
    @Test fun local() = exercise(RhinoProvider())

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    fun remote() = exercise(RemoteProvider())

    private fun exercise(provider: SandboxProvider) {
        val log = FlowLog("effects/${provider.profile.name}")
        val previous = SecurityContextHolder.getContext()
        try {
            SecurityContextHolder.setContext(SecurityContextHolder.createEmptyContext().apply {
                authentication = TestingAuthenticationToken("agent-alex", null, "renewal:apply")
            })
            AnnotationConfigApplicationContext(PricingConfig::class.java).use { spring ->
                val service = spring.getBean(SecuredPricing::class.java)
                val trace = spring.getBean(CallTrace::class.java)
                val jdbc = spring.getBean(JdbcTemplate::class.java)
                val outer = TransactionTemplate(spring.getBean(JdbcTransactionManager::class.java))
                val operation = "securedPricing.applyDiscount"
                val catalog = ServiceCatalog.of(service).allowWrite(SecuredPricing::applyDiscount) { it.path("customerId").asString() == "C41" }
                val env = ServiceEnvironment(catalog, Renewal::class.java, Int::class.javaObjectType)
                    .withAssessment { _, _, _ -> error("No guest here should return a result") }
                val failure = env.program("""
                    function main(input) {
                      securedPricing.applyDiscount(input.customerId);
                      throw new Error('Guest stopped after write');
                    }
                """.trimIndent())
                val discount = env.program("function main(input) { return securedPricing.applyDiscount(input.customerId); }")
                fun rows() = jdbc.queryForObject("select count(*) from discount", Int::class.javaObjectType)
                val owner = Thread.currentThread()
                fun attempt(label: String, draft: Program, expected: Status, transport: SandboxProvider = provider) {
                    trace.events.clear()
                    val start = System.nanoTime()
                    val result = ServiceSandbox(transport, CallbackThread.CALLER).run(env, draft, Renewal("C41"))
                    val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
                    assertEquals(expected, result.status)
                    assertNull(result.value)
                    val release = if (expected == Status.TIMED_OUT) Disposition.WITHHELD else Disposition.RELEASED
                    assertEquals(listOf(Receipt(operation, release, true)), result.receipts)
                    assertSame(owner, trace.events.single { it.phase == "body" }.thread)
                    assertTrue(trace.events.any { it.phase == "aspect-out" })
                    assertFalse(owner.isInterrupted)
                    assertEquals(1, rows())
                    val session = (transport as? RemoteProvider)?.sessions?.last()
                    if (session != null) assertEquals(listOf(operation), session.operations)
                    log.existing(label, "worker=${session?.worker ?: "child JVM"} ${result.status} ${elapsed}ms " +
                        "rowsAtReturn=${rows()} ${result.receipts.single()}")
                }
                for (rollback in listOf(false, true)) {
                    outer.executeWithoutResult { tx ->
                        attempt("JS exception", failure, Status.FAILED)
                        assertFalse(tx.isRollbackOnly)
                        if (rollback) tx.setRollbackOnly()
                    }
                    assertEquals(if (rollback) 0 else 1, rows())
                    log.existing("Caller decision", "rollbackOnlyAfterGuestFailure=false explicitRollback=$rollback committedRows=${rows()}")
                    jdbc.update("delete from discount")
                }
                if (provider is RemoteProvider) {
                    outer.executeWithoutResult { tx ->
                        attempt("Lost reply", discount, Status.INDETERMINATE, RemoteProvider(crashAfter = operation))
                        assertFalse(tx.isRollbackOnly)
                        tx.setRollbackOnly()
                    }
                    assertEquals(0, rows())
                    log.existing("Caller decision", "explicit rollback after simulated worker exit, committedRows=${rows()}")
                }
                // Real worker deadline. No outer transaction and no interception of InterruptedException.
                trace.afterInsert = { Thread.sleep(5_400) }
                attempt("Deadline during SQL write", discount, Status.TIMED_OUT)
                assertEquals(1, trace.events.count { it.phase == "commit" })
                assertEquals(1, rows())
                log.existing("Before run returned", "commit observed, interrupted=${owner.isInterrupted}, committedRows=${rows()}")
            }
            log.publish()
        } finally {
            SecurityContextHolder.setContext(previous)
        }
    }
}
