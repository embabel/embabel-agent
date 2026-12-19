package com.embabel.agent.codemode.prototype.services.aop

import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.DenialPhase
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.services.spring.CodeModeMethodSecurity
import com.embabel.agent.codemode.prototype.services.spring.TransactionalServiceSandbox
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.aop.support.AopUtils
import org.springframework.context.annotation.*
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.access.prepost.PostAuthorize
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.springframework.transaction.annotation.Transactional
import javax.sql.DataSource

class WriteAuthorizationTest {
    @Test
    fun `local write denial distinguishes method entry from commit`() = exercise(RhinoProvider())

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    fun `remote write denial distinguishes method entry from commit`() = exercise(RemoteProvider())

    private fun exercise(provider: SandboxProvider) {
        AnnotationConfigApplicationContext(WriteSecurityConfig::class.java).use { spring ->
            val discounts = spring.getBean(AuthorizedDiscounts::class.java)
            val approval = spring.getBean(DiscountApproval::class.java)
            val trace = spring.getBean(CallTrace::class.java)
            val jdbc = spring.getBean(JdbcTemplate::class.java)
            assertTrue(AopUtils.isCglibProxy(discounts))
            assertTrue(AopUtils.isCglibProxy(approval))
            val operation = "authorizedDiscounts.applyDiscount"
            val catalog = ServiceCatalog.of(discounts).allowWrite(AuthorizedDiscounts::applyDiscount) { it.path("customerId").asString() == "C41" }
            val env = ServiceEnvironment(catalog, String::class.java, Int::class.javaObjectType)
                .withAssessment { _, amount, calls ->
                    if (calls.singleOrNull()?.value?.asInt() == amount && amount == 1000) Assessment.Supported(amount)
                    else Assessment.Rejected("Missing discount")
                }
            val program = env.program("""
                function main(id) {
                  try { return authorizedDiscounts.applyDiscount(id); }
                  catch (e) { return 1000; }
                }
            """.trimIndent())
            val plain = ServiceSandbox(provider)
            val atomic = TransactionalServiceSandbox(provider, spring.getBean(JdbcTransactionManager::class.java))
            val viewer = TestingAuthenticationToken("alex", null, "renewal:view")
            val writer = TestingAuthenticationToken("alex", null, "renewal:apply")
            val both = TestingAuthenticationToken("alex", null, "renewal:apply", "renewal:view")

            fun run(
                principal: TestingAuthenticationToken,
                phase: DenialPhase?,
                committed: Boolean,
                sandbox: ServiceSandbox = plain,
                afterInsert: () -> Unit = {},
            ) {
                jdbc.update("delete from discount")
                trace.events.clear()
                trace.afterInsert = afterInsert
                val previous = SecurityContextHolder.getContext()
                val result = try {
                    SecurityContextHolder.setContext(SecurityContextHolder.createEmptyContext().apply { authentication = principal })
                    sandbox.run(env, program, "C41")
                } finally {
                    SecurityContextHolder.setContext(previous)
                }
                assertSame(program, result.program)
                val receipt = result.receipts.single()
                assertEquals(operation, receipt.operation)
                assertTrue(receipt.isWrite)
                assertEquals(phase, receipt.denialPhase)
                val entered = phase != DenialPhase.BEFORE_INVOCATION
                assertEquals(entered, receipt.writeMayHaveRun)
                assertEquals(entered, result.writeMayHaveRun)
                assertEquals(if (entered) listOf("body", "insert") else emptyList(), trace.events.map { it.phase })
                trace.events.forEach {
                    assertSame(Thread.currentThread(), it.thread)
                    assertSame(principal, it.authentication)
                    assertNotNull(it.transaction)
                }
                assertEquals(if (committed) listOf(1000) else emptyList(),
                    jdbc.queryForList("select cents from discount", Int::class.javaObjectType))
                if (phase == null) {
                    assertEquals(Disposition.RELEASED, receipt.disposition)
                    assertEquals(Status.ACCEPTED, result.status)
                    assertEquals(1000, result.value)
                } else {
                    assertEquals(Disposition.DENIED, receipt.disposition)
                    assertEquals(Status.AUTHORIZATION_DENIED, result.status)
                    assertNull(result.value)
                }
            }

            run(viewer, DenialPhase.BEFORE_INVOCATION, committed = false)
            run(both, null, committed = true)
            // The service transaction finishes before Spring's post-check unless an outer transaction owns the commit.
            run(writer, DenialPhase.AFTER_INVOCATION, committed = true)
            run(writer, DenialPhase.AFTER_INVOCATION, committed = false, sandbox = atomic)
            run(both, DenialPhase.UNKNOWN, committed = false) { throw AccessDeniedException("Internal decision") }
            // A pre-check on a different bean says nothing about entry into the outer write.
            run(both, DenialPhase.UNKNOWN, committed = false) { approval.confirm() }

            if (provider is RemoteProvider) {
                assertEquals(6, provider.sessions.map { it.worker }.distinct().size)
                assertEquals(1, provider.sessions.map { it.sha256 }.distinct().size)
                provider.sessions.forEach { assertEquals(listOf(operation), it.operations) }
            }
        }
    }
}

@Service
class AuthorizedDiscounts(private val jdbc: JdbcTemplate, private val trace: CallTrace) {
    @CodeModeWrite
    @PreAuthorize("hasAuthority('renewal:apply')")
    @PostAuthorize("hasAuthority('renewal:view') and returnObject == 1000")
    @Transactional
    fun applyDiscount(customerId: String): Int {
        trace.record("body")
        check(jdbc.update("insert into discount(customer_id, cents) values (?, ?)", customerId, 1000) == 1)
        trace.record("insert")
        trace.afterInsert()
        return 1000
    }
}

@Service
class DiscountApproval {
    @PreAuthorize("hasAuthority('renewal:approve')")
    fun confirm() {
        error("Approval should have been denied")
    }
}

@Configuration(proxyBeanMethods = false)
@EnableMethodSecurity(proxyTargetClass = true)
@EnableTransactionManagement(proxyTargetClass = true)
@Import(CodeModeMethodSecurity::class, AuthorizedDiscounts::class, DiscountApproval::class, CallTrace::class)
class WriteSecurityConfig {
    @Bean(destroyMethod = "shutdown")
    fun dataSource() = EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build()

    @Bean fun transactions(dataSource: DataSource) = JdbcTransactionManager(dataSource)

    @Bean fun jdbc(dataSource: DataSource) = JdbcTemplate(dataSource).apply {
        execute("create table discount(customer_id varchar primary key, cents int not null)")
    }
}
