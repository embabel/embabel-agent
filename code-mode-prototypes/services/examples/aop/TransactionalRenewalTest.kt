package com.embabel.agent.codemode.prototype.services.aop

import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.*
import com.embabel.agent.codemode.prototype.sandbox.live.LiveAuthor
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.services.spring.TransactionalServiceSandbox
import com.embabel.agent.codemode.prototype.usecases.FlowLog
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.test.integration.IntegrationTestUtils
import com.embabel.agent.test.integration.ScriptedLlmOperations
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.springframework.aop.support.AopUtils
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import org.springframework.transaction.TransactionExecution
import org.springframework.transaction.TransactionExecutionListener
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronizationManager as Transactions
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import com.embabel.agent.core.Agent as CoreAgent

private const val DISCOUNT = "securedPricing.applyDiscount"
private const val POST = "renewalLedger.post"
private const val TASK = "Call securedPricing.applyDiscount once for input.customerId. " +
    "Pass the same customer ID and the returned cents to renewalLedger.post once. " +
    "Return the integer returned by post. No other calls."
private val supplied = Draft("""
    function main(input) {
      var cents = securedPricing.applyDiscount(input.customerId);
      return renewalLedger.post(input.customerId, cents);
    }
""".trimIndent())

@Service
class RenewalLedger(private val jdbc: JdbcTemplate, private val trace: CallTrace) {
    var failAfterInsert = false

    @CodeModeRead("Number of journal entries for this customer")
    fun entries(customerId: String) =
        jdbc.queryForObject("select count(*) from renewal_ledger where customer_id=?", Int::class.javaObjectType, customerId)!!

    @CodeModeWrite("Record the discount in the renewal ledger and return the posted cents")
    @PreAuthorize("hasAuthority('renewal:post')")
    @Transactional
    fun post(customerId: String, cents: Int): Int {
        check(cents == jdbc.queryForObject("select cents from discount where customer_id=?", Int::class.javaObjectType, customerId))
        check(jdbc.update("insert into renewal_ledger values (?, ?)", customerId, cents) == 1)
        trace.record("ledger-insert")
        check(!failAfterInsert) { "Synthetic failure after the second SQL insert" }
        return cents
    }
}

private enum class Scenario(val expected: Status, val atomic: Boolean = true, val killAfter: String? = null) {
    SUCCESS(Status.ACCEPTED),
    SECOND_FAILS(Status.FAILED),
    CONTROL_SECOND_FAILS(Status.FAILED, atomic = false),
    KILL_AFTER_FIRST(Status.INDETERMINATE, killAfter = DISCOUNT),
    CONTROL_KILL_AFTER_FIRST(Status.INDETERMINATE, atomic = false, killAfter = DISCOUNT),
    KILL_AFTER_SECOND(Status.INDETERMINATE, killAfter = POST),
    REJECT_RESULT(Status.REJECTED),
    PARTIAL_RESULT(Status.REJECTED),
    DEADLINE(Status.TIMED_OUT),
}

class TransactionalRenewalTest {
    @Test fun local() = compare(remote = false, author = null)

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    fun remote(@TempDir dir: Path) {
        val author = System.getenv("CODE_MODE_TX_AUTHOR")?.takeIf { it.isNotBlank() }?.let {
            LiveAuthor(Path.of(it), dir, Path.of("target", "live-transactions"))
        }
        compare(remote = true, author)
    }

    private fun compare(remote: Boolean, author: LiveAuthor?) {
        val label = if (!remote) "local" else if (author == null) "remote" else "remote-live"
        val log = FlowLog("transactions/$label")
        val previous = SecurityContextHolder.getContext()
        try {
            SecurityContextHolder.setContext(SecurityContextHolder.createEmptyContext().apply {
                authentication = TestingAuthenticationToken("agent-alex", null, "renewal:apply", "renewal:post")
            })
            AnnotationConfigApplicationContext(PricingConfig::class.java, RenewalLedger::class.java).use { spring ->
                val fixture = PostingFixture(spring, log)
                val program = fixture.author(author)
                val cases = Scenario.entries.filter { remote || it.killAfter == null }
                for (case in cases) fixture.run(case, program, remote)
                if (remote) {
                    assertEquals(cases.size, fixture.workers.size)
                    assertEquals(1, fixture.hashes.size)
                    log.existing("Remote", "${fixture.workers.size} distinct workers, one linked SHA-256 ${fixture.hashes.single()}")
                }
                if (author != null) assertEquals(1, author.requests)
                log.publish()
            }
        } finally {
            SecurityContextHolder.setContext(previous)
        }
    }
}

private class PostingFixture(spring: AnnotationConfigApplicationContext, private val log: FlowLog) {
    private val pricing = spring.getBean(SecuredPricing::class.java)
    private val ledger = spring.getBean(RenewalLedger::class.java)
    private val trace = spring.getBean(CallTrace::class.java)
    private val jdbc = spring.getBean(JdbcTemplate::class.java)
    private val manager = spring.getBean(JdbcTransactionManager::class.java)
    private val request = Renewal("C41")
    private val catalog = ServiceCatalog.of(pricing, ledger)
        .allowWrite(SecuredPricing::applyDiscount) { it.path("customerId").asString() == request.customerId }
        .allowWrite(RenewalLedger::post) { it.path("customerId").asString() == request.customerId && it.path("cents").asInt() == 1_000 }
    private val environment = ServiceEnvironment(catalog, Renewal::class.java, Int::class.javaObjectType)
    val workers = mutableSetOf<String>()
    val hashes = mutableSetOf<String>()

    init {
        assertTrue(AopUtils.isCglibProxy(pricing) && AopUtils.isCglibProxy(ledger))
        jdbc.execute("create table renewal_ledger(customer_id varchar primary key, cents int not null)")
        manager.addListener(object : TransactionExecutionListener {
            override fun beforeBegin(transaction: TransactionExecution) = trace.record("begin")
        })
    }

    fun author(live: LiveAuthor?): Program {
        val env = environment.withAssessment { _, _, _ -> error("Authoring cannot execute the draft") }
        val agent = AgentMetadataReader().createAgentMetadata(RenewalAuthor(env)) as CoreAgent
        val model = live ?: ScriptedLlmOperations().returnObject(supplied)
        assertFalse(Transactions.isActualTransactionActive())
        val process = IntegrationTestUtils.dummyAgentPlatform(model)
            .createAgentProcess(agent, ProcessOptions.DEFAULT, mapOf("task" to UserInput(TASK)))
        val draft = process.run().resultOfType(Program::class.java)
        assertFalse(Transactions.isActualTransactionActive())
        assertTrue(trace.events.isEmpty(), "No transaction or service invocation during authoring")
        if (live != null) {
            assertEquals(1, live.requests)
            assertEquals(live.source, draft.source)
            val prompt = Files.readString(Path.of("target", "live-transactions", "prompt.txt"))
            assertTrue("WRITE $DISCOUNT" in prompt && "WRITE $POST" in prompt)
            assertFalse(request.customerId in prompt || "agent-alex" in prompt)
        }
        log.existing("Author", "${if (live == null) "scripted" else "1 model request"}, transaction begins=0, " +
            "source SHA-256 ${RemoteProvider.sha256(draft.source)}")
        return draft
    }

    // A raw connection to the embedded data source bypasses Spring's thread-bound connection.
    private fun committed(): List<Int> = requireNotNull(jdbc.dataSource).connection.use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("select (select count(*) from discount), (select count(*) from renewal_ledger)").use {
                check(it.next())
                listOf(it.getInt(1), it.getInt(2))
            }
        }
    }

    fun run(case: Scenario, program: Program, remote: Boolean) {
        jdbc.update("delete from renewal_ledger")
        jdbc.update("delete from discount")
        assertEquals(listOf(0, 0), committed())
        trace.events.clear()
        val secondFails = case == Scenario.SECOND_FAILS || case == Scenario.CONTROL_SECOND_FAILS
        ledger.failAfterInsert = secondFails
        val owner = Thread.currentThread()
        var during: List<Int>? = null
        trace.afterInsert = {
            assertSame(owner, Thread.currentThread())
            assertEquals(1, jdbc.queryForObject("select count(*) from discount", Int::class.javaObjectType))
            during = committed()
            assertEquals(listOf(0, 0), during)
            if (case == Scenario.DEADLINE) Thread.sleep(5_400)
        }
        val env = environment.withAssessment { input, value, calls ->
            trace.record("assessment")
            assertEquals(listOf(DISCOUNT, POST), calls.map { it.operation })
            assertTrue(calls.all { it.isWrite && it.arguments.path("customerId").asString() == input.customerId &&
                it.value.asInt() == 1_000 })
            assertEquals(1_000, value)
            assertEquals(listOf(0, 0), committed())
            when (case) {
                Scenario.REJECT_RESULT -> Assessment.Rejected("Host rejected the report")
                Scenario.PARTIAL_RESULT -> Assessment.Supported(value, listOf("Missing reconciliation"))
                else -> Assessment.Supported(value)
            }
        }
        lateinit var client: Process
        val transport = if (remote) RemoteProvider(killAfter = case.killAfter) { client = it } else null
        val provider = transport ?: RhinoProvider()
        val sandbox = if (case.atomic) TransactionalServiceSandbox(provider, manager)
            else ServiceSandbox(provider, CallbackThread.CALLER)
        val outcome = sandbox.run(env, program, request)
        val after = committed()
        val events = trace.events.toList()
        val phases = events.map { it.phase }
        val session = transport?.sessions?.single()
        val sessionId = session?.worker ?: "child JVM"
        log.existing(case.name, "worker=$sessionId atomic=${case.atomic} ${outcome.status} " +
            "receipts=${outcome.receipts.map { it.disposition }} committedBefore=[0, 0] duringFirst=$during after=$after")
        log.existing("Host", phases.joinToString(" -> "))
        assertFalse(Transactions.isActualTransactionActive())
        assertSame(program, outcome.program)
        assertEquals(case.expected, outcome.status, outcome.gaps.toString())
        assertEquals(if (case == Scenario.SUCCESS) 1_000 else null, outcome.value)
        val onlyFirst = case.killAfter == DISCOUNT || case == Scenario.DEADLINE
        val calls = if (onlyFirst) listOf(DISCOUNT) else listOf(DISCOUNT, POST)
        assertEquals(calls, outcome.receipts.map { it.operation })
        assertTrue(outcome.receipts.all { it.isWrite })
        val release = if (case == Scenario.DEADLINE) Disposition.WITHHELD else Disposition.RELEASED
        assertEquals(release, outcome.receipts.first().disposition)
        if (!onlyFirst) assertEquals(if (secondFails) Disposition.FAILED else Disposition.RELEASED,
            outcome.receipts.last().disposition)
        assertEquals(if (case.atomic || onlyFirst) 1 else 2, phases.count { it == "begin" })
        val first = events.single { it.phase == "insert" }
        assertSame(owner, first.thread)
        assertNotNull(first.resource)
        assertEquals("agent-alex", first.principal)
        assertEquals(case.atomic, first.transaction == "code-mode")
        assertSame(pricing, events.single { it.phase == "aspect-in" }.proxy)
        assertTrue("aspect-out" in phases)
        assertEquals(!onlyFirst, "ledger-insert" in phases)
        if (!onlyFirst) {
            val second = events.single { it.phase == "ledger-insert" }
            assertEquals(case.atomic, first.resource === second.resource)
            assertSame(owner, second.thread)
            assertSame(first.authentication, second.authentication)
        }
        val assessed = case in setOf(Scenario.SUCCESS, Scenario.REJECT_RESULT, Scenario.PARTIAL_RESULT)
        assertEquals(assessed, "assessment" in phases)
        if (assessed) assertSame(first.resource, events.single { it.phase == "assessment" }.resource)
        val commitFirst = case == Scenario.SUCCESS || !case.atomic
        assertEquals(listOf(if (commitFirst) "commit" else "rollback"), phases.filter { it in listOf("commit", "rollback") })
        assertEquals(listOf(if (commitFirst) 1 else 0, if (case == Scenario.SUCCESS) 1 else 0), after)
        if (session != null) {
            assertEquals(calls, session.operations)
            assertTrue(session.source.contains(program.source))
            workers.add(session.worker)
            hashes.add(session.sha256)
            assertEquals(case.killAfter != null, session.killed)
            if (case.killAfter != null) {
                assertTrue(client.waitFor(3, TimeUnit.SECONDS))
                assertEquals(137, client.exitValue())
                log.existing("Docker", "SIGKILL after ${case.killAfter} before reply, EOF and exit ${client.exitValue()}")
            }
        }
    }
}
