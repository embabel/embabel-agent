package com.embabel.agent.codemode.prototype.g.aop

import com.embabel.agent.codemode.prototype.f.api.Assessment
import com.embabel.agent.codemode.prototype.f.api.Draft
import com.embabel.agent.codemode.prototype.f.api.Status
import com.embabel.agent.codemode.prototype.f.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.g.api.CodeMode
import com.embabel.agent.codemode.prototype.g.api.ServiceAssessment
import com.embabel.agent.codemode.prototype.g.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.g.spring.TransactionalServiceSandbox
import com.embabel.agent.test.unit.FakeOperationContext
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.transaction.support.TransactionTemplate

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

    private fun invoke(tail: String, assess: ServiceAssessment<Unit, Int>) =
        FakeOperationContext.create().let { context ->
            SecurityContextHolder.setContext(SecurityContextHolder.createEmptyContext().apply {
                authentication = TestingAuthenticationToken("agent-alex", null, "renewal:apply")
            })
            context.expectResponse(Draft("function main(input) { var amount = securedPricing.applyDiscount('C41'); $tail }"))
            CodeMode.using(context, sandbox)
                .withServices(spring.getBean(SecuredPricing::class.java))
                .allowWrite("securedPricing.applyDiscount") { it.path("customerId").asString() == "C41" }
                .run<Int>("Apply the approved discount", assess)
        }

    @Test fun `a JS exception returned as a failed outcome rolls back the host write`() {
        val result = invoke("throw new Error('no report');") { _, _, _ -> error("No assessment expected") }
        assertEquals(Status.FAILED, result.status)
        assertEquals(1, trace.events.count { it.phase == "insert" })
        assertEquals(0, rows())
    }

    @Test fun `an assessment exception propagates after rollback`() {
        val failure = IllegalStateException("Host assessment unavailable")
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            invoke(success) { _, _, _ ->
                assertEquals(1, rows())
                throw failure
            }
        })
        assertEquals(0, rows())
    }

    @Test fun `an existing transaction owns the final commit`() {
        TransactionTemplate(manager).executeWithoutResult { outer ->
            val result = invoke(success) { _, amount, calls ->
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
}
