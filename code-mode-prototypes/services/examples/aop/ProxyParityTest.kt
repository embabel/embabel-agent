package com.embabel.agent.codemode.prototype.services.aop

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.DenialPhase
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.api.*
import com.embabel.agent.codemode.prototype.sandbox.live.LiveAuthor
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.ServicePrograms
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.usecases.FlowLog
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.test.integration.IntegrationTestUtils
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.slf4j.MDC
import org.springframework.aop.support.AopUtils
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.transaction.UnexpectedRollbackException
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import com.embabel.agent.core.Agent as CoreAgent

private const val APPLY = "securedPricing.applyDiscount"
private val request = Renewal("C41")

@Agent(description = "Draft the renewal operation once")
internal class RenewalAuthor(private val environment: ServiceEnvironment<Renewal, Int>) {
    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Produce the program for the selected services")
    fun draft(task: UserInput, context: OperationContext) = ServicePrograms(context).write(environment, task.content)
}

class ProxyParityTest {
    @Test
    fun `same proxy and real JDBC across direct and local callbacks`() = compare(RhinoProvider(), null)

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    fun `same proxy and real JDBC across direct and remote callbacks`(@TempDir scratch: Path) {
        val author = System.getenv("CODE_MODE_AOP_AUTHOR")?.takeIf { it.isNotBlank() }?.let {
            LiveAuthor(Path.of(it), scratch, Path.of("target", "live-aop"))
        }
        compare(RemoteProvider(), author)
    }

    private fun compare(provider: SandboxProvider, author: LiveAuthor?) {
        AnnotationConfigApplicationContext(PricingConfig::class.java).use { spring ->
            val service = spring.getBean(SecuredPricing::class.java)
            assertTrue(AopUtils.isCglibProxy(service))
            val trace = spring.getBean(CallTrace::class.java)
            val jdbc = spring.getBean(JdbcTemplate::class.java)
            val outer = TransactionTemplate(spring.getBean(JdbcTransactionManager::class.java)).apply { name = "caller" }
            val catalog = ServiceCatalog.of(service).allowWrite(SecuredPricing::applyDiscount) { it.path("customerId").asString() == request.customerId }
            val env = ServiceEnvironment(catalog, Renewal::class.java, Int::class.javaObjectType)
                .withAssessment { input, amount, calls ->
                    val write = calls.singleOrNull()
                    if (write?.operation == APPLY && write.isWrite && write.arguments.path("customerId").asString() == input.customerId &&
                        write.value.asInt() == amount && amount == 1_000) Assessment.Supported(amount)
                    else Assessment.Rejected("Expected a single matching discount")
                }
            val program = if (author == null) env.program(
                "function main(input) { return securedPricing.applyDiscount(input.customerId); }"
            ) else draft(author, env)
            assertTrue(trace.events.isEmpty())
            val remote = provider as? RemoteProvider
            val label = if (remote == null) "local" else if (author == null) "remote" else "remote-live"
            val log = FlowLog("aop/$label")
            log.existing("Spring proxy", "${service.javaClass.name} #${System.identityHashCode(service)}")
            log.existing("Caller", "agent-alex has renewal:apply, agent-sam has renewal:view. Both start with MDC testTenant=tenant-blue.")
            log.proposed("Program", "source SHA-256 ${RemoteProvider.sha256(program.source)}, digest ${program.digest}")
            val fixture = Matrix(service, trace, jdbc, outer, env, program, provider, log)
            for (path in Pathway.entries) {
                fun exercise() {
                    fixture.check(path, Case.AUTHORIZED_CALLER)
                    if (path != Pathway.PROVIDER) {
                        fixture.check(path, Case.WRONG_AUTHORITY)
                        fixture.check(path, Case.FAIL_AFTER_INSERT)
                        fixture.check(path, Case.OUTER_ROLLBACK)
                        fixture.check(path, Case.OUTER_FAILURE)
                    }
                }
                if (path == Pathway.VIRTUAL) {
                    // Establish the caller's scopes on this thread before entering Sandbox.run.
                    val task = FutureTask<Unit> { exercise() }
                    Thread.ofVirtual().name("virtual-caller").inheritInheritableThreadLocals(false).start(task)
                    task.get(60, TimeUnit.SECONDS)
                } else exercise()
            }
            if (remote != null) {
                assertEquals(16, remote.sessions.size)
                assertEquals(16, remote.sessions.map { it.worker }.distinct().size)
                assertEquals(1, remote.sessions.map { it.sha256 }.distinct().size)
                remote.sessions.forEach {
                    assertEquals(listOf(APPLY), it.operations)
                    assertTrue(it.source.contains(program.source))
                    assertFalse(listOf("agent-alex", "agent-sam", "tenant-blue").any(it.source::contains))
                }
                log.existing("Workers", "${remote.sessions.first().runtime}, linked SHA-256 ${remote.sessions.first().sha256}")
            }
            if (author != null) {
                assertEquals(1, author.requests)
                assertEquals(author.source, program.source)
                log.existing("Author", "1 model request for all ${requireNotNull(remote).sessions.size} remote runs")
            }
            log.publish()
        }
    }

    private fun draft(author: LiveAuthor, env: ServiceEnvironment<Renewal, Int>): Program {
        val agent = AgentMetadataReader().createAgentMetadata(RenewalAuthor(env)) as CoreAgent
        val task = UserInput("Apply the fixed renewal discount exactly once for the supplied customer. " +
            "Return the integer returned by the write. Do not make any other service calls.")
        val process = IntegrationTestUtils.dummyAgentPlatform(author)
            .createAgentProcess(agent, ProcessOptions.DEFAULT, mapOf("task" to task))
        val program = process.run().resultOfType(Program::class.java)
        val prompt = Files.readString(Path.of("target", "live-aop", "prompt.txt"))
        assertTrue("WRITE $APPLY" in prompt)
        assertFalse(listOf("agent-alex", "agent-sam", "tenant-blue", request.customerId).any(prompt::contains))
        return program
    }
}

private enum class Pathway { DIRECT, PROVIDER, IDENTITY, CALLER, VIRTUAL }
private enum class Case { AUTHORIZED_CALLER, WRONG_AUTHORITY, FAIL_AFTER_INSERT, OUTER_ROLLBACK, OUTER_FAILURE }

private class Matrix(
    private val service: SecuredPricing,
    private val trace: CallTrace,
    private val jdbc: JdbcTemplate,
    private val outer: TransactionTemplate,
    private val env: ServiceEnvironment<Renewal, Int>,
    private val program: Program,
    private val provider: SandboxProvider,
    private val log: FlowLog,
) {
    private val identity = CallerIdentityProvider(provider, trace)

    fun check(path: Pathway, case: Case) {
        // Each row starts from the same empty table, with the same proxy, code and business input.
        jdbc.update("delete from discount")
        jdbc.update("delete from caller_marker")
        trace.events.clear()
        trace.failAfterInsert = case == Case.FAIL_AFTER_INSERT || case == Case.OUTER_FAILURE
        val previous = SecurityContextHolder.getContext()
        val previousTenant = MDC.get("testTenant")
        val viewer = case == Case.WRONG_AUTHORITY
        val user = if (viewer) "agent-sam" else "agent-alex"
        val authority = SimpleGrantedAuthority(if (viewer) "renewal:view" else "renewal:apply")
        val token = UsernamePasswordAuthenticationToken.authenticated(user, null, listOf(authority))
        val context = SecurityContextHolder.createEmptyContext().apply { authentication = token }
        try {
            SecurityContextHolder.setContext(context)
            MDC.put("testTenant", "tenant-blue")
            val invoke = {
                trace.record("caller")
                if (path == Pathway.DIRECT) direct(case) else callback(path, case)
            }
            if (case == Case.OUTER_ROLLBACK || case == Case.OUTER_FAILURE) {
                // Independently prove the caller rolled back even if a different connection committed.
                fun markers() = jdbc.queryForObject("select count(*) from caller_marker", Int::class.javaObjectType)
                val marked = case == Case.OUTER_FAILURE && path != Pathway.IDENTITY
                fun transact() = outer.executeWithoutResult { tx ->
                    jdbc.update("insert into caller_marker(id) values (1)")
                    invoke()
                    assertEquals(1, markers())
                    assertEquals(marked, tx.isRollbackOnly)
                    if (case == Case.OUTER_ROLLBACK) tx.setRollbackOnly()
                }
                if (marked) assertThrows(UnexpectedRollbackException::class.java) { transact() } else transact()
                val remaining = markers()
                assertEquals(if (case == Case.OUTER_FAILURE && !marked) 1 else 0, remaining)
                log.existing("Caller transaction", "$path marker=1 -> $remaining rollbackOnlyAfterCall=$marked " +
                    "unexpectedRollback=$marked")
            } else invoke()
            assertSame(token, SecurityContextHolder.getContext().authentication)
            assertEquals("tenant-blue", MDC.get("testTenant"))
            verify(path, case, user)
        } finally {
            SecurityContextHolder.setContext(previous)
            if (previousTenant == null) MDC.remove("testTenant") else MDC.put("testTenant", previousTenant)
        }
    }

    private fun direct(case: Case) {
        when (case) {
            Case.WRONG_AUTHORITY -> assertThrows(AccessDeniedException::class.java) { service.applyDiscount(request.customerId) }
            Case.FAIL_AFTER_INSERT, Case.OUTER_FAILURE ->
                assertThrows(IllegalStateException::class.java) { service.applyDiscount(request.customerId) }
            else -> assertEquals(1_000, service.applyDiscount(request.customerId))
        }
    }

    private fun callback(path: Pathway, case: Case) {
        val sandbox = when (path) {
            Pathway.CALLER -> ServiceSandbox(provider)
            Pathway.VIRTUAL -> ServiceSandbox(provider, SandboxPolicy())
            Pathway.PROVIDER -> ServiceSandbox(provider, CallbackThread.PROVIDER)
            Pathway.IDENTITY -> ServiceSandbox(identity, CallbackThread.PROVIDER)
            Pathway.DIRECT -> error("Direct calls bypass the worker")
        }
        val outcome = sandbox.run(env, program, request)
        val receipt = outcome.receipts.single()
        val worker = (provider as? RemoteProvider)?.sessions?.last()?.worker ?: "child JVM"
        log.proposed("Callback", "$worker ${outcome.status} $receipt")
        assertSame(program, outcome.program)
        assertTrue(receipt.isWrite)
        assertEquals(APPLY, receipt.operation)
        val denial = when {
            path == Pathway.PROVIDER -> DenialPhase.UNKNOWN
            case == Case.WRONG_AUTHORITY -> DenialPhase.BEFORE_INVOCATION
            else -> null
        }
        assertEquals(denial, receipt.denialPhase)
        assertEquals(denial != DenialPhase.BEFORE_INVOCATION, receipt.writeMayHaveRun)
        assertEquals(receipt.writeMayHaveRun, outcome.writeMayHaveRun)
        when {
            denial != null -> {
                assertEquals(Status.AUTHORIZATION_DENIED, outcome.status)
                assertEquals(Disposition.DENIED, receipt.disposition)
                assertEquals(listOf("Authorization denied"), outcome.gaps)
                assertNull(outcome.value)
            }
            case == Case.FAIL_AFTER_INSERT || case == Case.OUTER_FAILURE -> {
                assertEquals(Status.FAILED, outcome.status)
                assertEquals(Disposition.FAILED, receipt.disposition)
                assertNull(outcome.value)
            }
            else -> {
                assertEquals(Status.ACCEPTED, outcome.status)
                assertEquals(Disposition.RELEASED, receipt.disposition)
                assertEquals(1_000, outcome.value)
            }
        }
    }

    private fun verify(path: Pathway, case: Case, callerName: String) {
        val events = trace.events.toList()
        val caller = events.single { it.phase == "caller" }
        val aspect = events.single { it.phase == "aspect-in" }
        val body = events.singleOrNull { it.phase == "body" }
        val error = events.singleOrNull { it.phase == "aspect-error" }?.error
        val rows = jdbc.queryForList("select cents from discount", Int::class.javaObjectType)
        val onCaller = path in setOf(Pathway.DIRECT, Pathway.CALLER, Pathway.VIRTUAL)
        val denied = path == Pathway.PROVIDER || case == Case.WRONG_AUTHORITY
        val hasOuter = case == Case.OUTER_ROLLBACK || case == Case.OUTER_FAILURE
        val joins = onCaller && hasOuter
        val rollback = joins || case == Case.FAIL_AFTER_INSERT || case == Case.OUTER_FAILURE
        val principal = if (path == Pathway.PROVIDER) null else callerName
        val tenant = if (onCaller) "tenant-blue" else null
        log.existing("$path $case", "thread=${aspect.thread.name}#${aspect.thread.threadId()} proxy=#${System.identityHashCode(aspect.proxy)} " +
            "principal=${aspect.principal} tenant=${aspect.tenant} tx=${body?.transaction} error=${error?.javaClass?.simpleName} cents=$rows")
        log.existing("Reference equality", "virtual=${caller.thread.isVirtual} thread=${caller.thread === aspect.thread} " +
            "security=${caller.security === aspect.security} token=${caller.authentication === aspect.authentication} " +
            "joinedJdbc=${body != null && body.resource === caller.resource}")
        log.existing("Observed order", events.joinToString(" -> ") { it.phase })
        assertSame(service, aspect.proxy)
        assertEquals(1, events.count { it.phase == if (error == null) "aspect-out" else "aspect-error" })
        assertEquals(callerName, caller.principal)
        assertEquals("tenant-blue", caller.tenant)
        assertEquals(path == Pathway.VIRTUAL, caller.thread.isVirtual)
        assertEquals(onCaller, caller.thread === aspect.thread)
        assertEquals(onCaller, caller.security === aspect.security)
        assertEquals(onCaller, caller.authentication === aspect.authentication)
        assertEquals(principal, aspect.principal)
        assertEquals(tenant, aspect.tenant)
        assertEquals(hasOuter, caller.resource != null)
        assertEquals(joins, aspect.resource != null)
        if (path == Pathway.IDENTITY) {
            for (phase in listOf("before-scope", "after-scope")) {
                val sample = events.single { it.phase == phase }
                assertSame(aspect.thread, sample.thread)
                assertNull(sample.principal)
                assertNull(sample.resource)
            }
            log.existing("Identity scope", "principal before=null, after=null on ${aspect.thread.name}#${aspect.thread.threadId()}")
        }
        when {
            path == Pathway.PROVIDER -> assertTrue(error is AuthenticationCredentialsNotFoundException)
            case == Case.WRONG_AUTHORITY -> assertTrue(error is AccessDeniedException)
            case == Case.FAIL_AFTER_INSERT || case == Case.OUTER_FAILURE -> assertTrue(error is IllegalStateException)
            else -> assertNull(error)
        }
        if (denied) {
            assertTrue(events.none { it.phase == "body" })
            assertFalse(events.any { it.phase in listOf("insert", "commit", "rollback") })
        } else {
            val entered = requireNotNull(body)
            assertSame(aspect.thread, entered.thread)
            assertSame(aspect.security, entered.security)
            assertSame(aspect.authentication, entered.authentication)
            assertEquals(principal, entered.principal)
            assertEquals(tenant, entered.tenant)
            assertNotNull(entered.resource)
            assertEquals(joins, entered.resource === caller.resource)
            assertEquals(if (joins) "caller" else SecuredPricing::class.java.name + ".applyDiscount", entered.transaction)
            assertEquals(1, events.count { it.phase == "insert" })
            assertEquals(listOf(if (rollback) "rollback" else "commit"),
                events.map { it.phase }.filter { it in listOf("commit", "rollback", "unknown") })
        }
        assertEquals(if (denied || rollback) emptyList<Int>() else listOf(1_000), rows)
    }
}
