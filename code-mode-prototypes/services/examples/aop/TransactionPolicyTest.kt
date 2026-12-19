package com.embabel.agent.codemode.prototype.services.aop

import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.Boundary
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.api.SandboxPolicy
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.ServicePrograms
import com.embabel.agent.api.codemode.ResultAssessment
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.services.spring.SpringServiceSandbox
import com.embabel.agent.codemode.prototype.services.spring.TransactionalServiceSandbox
import com.embabel.agent.test.unit.FakeOperationContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

/** Scripted Action API controls. The remote proof separately authors a typed, reusable program. */
class TransactionPolicyTest {
    private val spring = AnnotationConfigApplicationContext(PricingConfig::class.java)
    private val manager = spring.getBean(JdbcTransactionManager::class.java)
    private val sandbox: ServiceSandbox = TransactionalServiceSandbox(RhinoProvider(), manager)
    private val trace = spring.getBean(CallTrace::class.java)
    private val previous = SecurityContextHolder.getContext()
    private val success = "return amount;"

    @AfterEach fun close() {
        SecurityContextHolder.setContext(previous)
        spring.close()
    }

    private fun rows() = spring.getBean(JdbcTemplate::class.java)
        .queryForObject("select count(*) from discount", Int::class.javaObjectType)

    private fun invoke(tail: String, runtime: ServiceSandbox = sandbox, assess: ResultAssessment<Int>) =
        FakeOperationContext.create().let { context ->
            SecurityContextHolder.setContext(SecurityContextHolder.createEmptyContext().apply {
                authentication = TestingAuthenticationToken("agent-alex", null, "renewal:apply")
            })
            context.expectResponse(Draft("function main(input) { var amount = securedPricing.applyDiscount('C41'); $tail }"))
            ServicePrograms.using(context, runtime)
                .withServices(spring.getBean(SecuredPricing::class.java))
                .allowWrite("securedPricing.applyDiscount") { it.path("customerId").asString() == "C41" }
                .transactional()
                .run<Int>("Apply the approved discount", assess)
        }

    @Test fun `a revoked final grant rolls back the local write`() = revokeDuringAssessment(RhinoProvider())

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    fun `a revoked final grant rolls back the remote write`() = revokeDuringAssessment(RemoteProvider())

    private fun revokeDuringAssessment(provider: SandboxProvider) {
        var current = true
        val checks = mutableListOf<Boundary>()
        val policy = SandboxPolicy { boundary ->
            checks += boundary
            current
        }
        val runtime = SpringServiceSandbox(provider, manager, policy)
        val outcome = invoke(success, runtime) { amount, _ ->
            assertEquals(1, rows())
            current = false
            Assessment.Supported(amount)
        }
        assertEquals(listOf(Boundary.AUTHOR, Boundary.START, Boundary.START, Boundary.CALL,
            Boundary.RELEASE, Boundary.ACCEPT), checks)
        assertEquals(Status.REJECTED, outcome.status)
        assertNull(outcome.value)
        assertTrue(outcome.receipts.single().isWrite)
        assertEquals(0, rows())
        assertEquals(1, trace.events.count { it.phase == "rollback" })
    }

    @Test fun `a JS exception returned as a failed outcome rolls back the host write`() {
        val result = invoke("throw new Error('no report');") { _, _ -> error("No assessment expected") }
        assertEquals(Status.FAILED, result.status)
        assertEquals(1, trace.events.count { it.phase == "insert" })
        assertEquals(0, rows())
    }

    @Test fun `an assessment exception retains receipts after rollback`() {
        val result = invoke(success) { _, _ ->
            assertEquals(1, rows())
            error("Host assessment unavailable")
        }
        assertEquals(Status.FAILED, result.status)
        assertTrue(result.writeMayHaveRun)
        assertEquals(1, result.receipts.size)
        assertNull(result.value)
        assertEquals(listOf("Assessment failed"), result.gaps)
        assertEquals(0, rows())
    }

    @Test fun `refusal before worker launch does not poison an existing transaction`() {
        val policy = SandboxPolicy { it != Boundary.START }
        val runtime = SpringServiceSandbox(RhinoProvider(), manager, policy)
        TransactionTemplate(manager).executeWithoutResult { outer ->
            val result = invoke(success, runtime) { _, _ -> error("Not reached") }
            assertEquals(Status.REFUSED, result.status)
            assertFalse(result.writeMayHaveRun)
            assertFalse(outer.isRollbackOnly)
        }
        assertEquals(0, rows())
    }

    @Test fun `an existing transaction owns the final commit`() {
        TransactionTemplate(manager).executeWithoutResult { outer ->
            val result = invoke(success) { amount, calls ->
                assertEquals(1, calls.size)
                Assessment.Supported(amount)
            }
            assertEquals(Status.ACCEPTED, result.status)
            assertEquals(1, rows())
            assertFalse(trace.events.any { it.phase == "commit" })
            outer.setRollbackOnly()
        }
        assertEquals(0, rows())
        assertEquals(1, trace.events.count { it.phase == "rollback" })
    }

    @Test fun `failure before commit retains evidence and no rows`() = completionFailure(afterCommit = false)

    @Test fun `failure after commit retains evidence and the committed row`() = completionFailure(afterCommit = true)

    private fun completionFailure(afterCommit: Boolean) {
        val outcome = invoke(success) { amount, _ ->
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun beforeCommit(readOnly: Boolean) {
                    if (!afterCommit) error("Synthetic failure before commit")
                }
                override fun afterCommit() {
                    if (afterCommit) error("Synthetic failure after commit")
                }
            })
            Assessment.Supported(amount)
        }
        assertEquals(Status.INDETERMINATE, outcome.status)
        assertNull(outcome.value)
        assertNotNull(outcome.program)
        assertTrue(outcome.writeMayHaveRun)
        assertEquals(1, outcome.receipts.size)
        assertEquals(listOf("Transaction completion failed"), outcome.gaps)
        assertEquals(if (afterCommit) 1 else 0, rows())
    }
}
