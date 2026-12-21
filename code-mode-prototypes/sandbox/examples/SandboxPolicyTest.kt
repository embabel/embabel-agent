package com.embabel.agent.codemode.prototype.sandbox

import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Receipt
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.*
import com.embabel.agent.codemode.prototype.sandbox.api.CodeMode
import com.embabel.agent.codemode.prototype.sandbox.spi.*
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.services.api.ServiceFunction
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.services.spi.JavaScript
import com.embabel.agent.codemode.prototype.services.spi.ServiceLanguage
import com.embabel.agent.test.unit.FakeOperationContext
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.time.Duration

/** A scripted transport isolates policy decisions from guest syntax and transport limits. */
class SandboxPolicyTest {
    private val controls = mutableSetOf(Control.SEPARATE_PROCESS, Control.WORKER_TIMEOUT, Control.HOST_CALLS_ONLY)
    private var starts = 0
    private var effects = 0
    private var judgments = 0
    private var work: (HostPort) -> AttemptEnd = { AttemptEnd.Returned("1") }
    private var cleanup: (HostPort) -> Unit = {}
    private val stopRequested = CountDownLatch(1)
    private val provider = object : SandboxProvider {
        override val profile = Profile("scripted", controls)
        override fun start(attempt: Attempt, port: HostPort): AttemptHandle {
            starts++
            return object : AttemptHandle {
                override fun await() = work(port)
                override fun requestStop() = stopRequested.countDown()
                override fun close() = cleanup(port)
            }
        }
    }

    private var onWrite: () -> Unit = {}
    private val contract = ProgramContract<String, Int>(
        "1", "string", "integer", listOf(Operation("issue", "{} -> int", 2, true)),
        { request -> object : Scope<Int> {
            override val input = request
            override fun write(operation: String, args: JsonNode): Reply {
                effects++
                onWrite()
                return Reply.Released(1)
            }
            override fun judge(result: JsonNode): Assessment<Int> {
                judgments++
                return Assessment.Supported(1)
            }
        } },
    )

    private fun execute(policy: SandboxPolicy = SandboxPolicy(), input: String = "x", source: String = "draft") =
        Sandbox(provider, policy = policy).run(contract, Program.supplied(contract, source), input)

    @Test fun `policy can withhold the prompt and separately refuse an already retained program`() {
        val context = FakeOperationContext.create()
        val policy = SandboxPolicy { false }
        val author = CodeMode(context, Sandbox(provider, policy = policy))
        assertEquals(Status.REFUSED, author.generateAndRun(contract, "issue", "x").status)
        assertTrue(context.llmInvocations.isEmpty())
        assertEquals(Status.REFUSED, execute(policy).status)
        assertEquals(Status.REFUSED, execute(SandboxPolicy { error("policy unavailable") }).status)
        assertEquals(0, starts)
    }

    @Test fun `check actual UTF8 source projected input and linked source before launch`() {
        assertEquals(Status.REFUSED, execute(SandboxPolicy(maxSourceBytes = 3), source = "éé").status)
        assertEquals(Status.REFUSED, execute(SandboxPolicy(maxValueBytes = 4), input = "éé").status)
        val larger = object : ServiceLanguage by JavaScript {
            override fun link(source: String, functions: List<ServiceFunction>, input: String, result: String) = source.repeat(10)
        }
        val env = ServiceEnvironment(ServiceCatalog.of(), Unit::class.java, Int::class.java).withLanguage(larger)
        val sandbox = ServiceSandbox(provider, SandboxPolicy(maxSourceBytes = 8))
        assertEquals(Status.REFUSED, sandbox.run(env, env.program("ok"), Unit).status)
        assertEquals(0, starts)
    }

    @Test fun `malformed or oversized data cannot enter dispatch or assessment`() {
        for (args in listOf("", "null", "[]", "{} {}", """{"x":1,"x":2}""", " ".repeat(64) + "{}")) {
            work = { it.call("issue", args); AttemptEnd.Returned("1") }
            assertEquals(Status.REJECTED, execute(SandboxPolicy(maxValueBytes = 64)).status)
        }
        for (raw in listOf("", "1 2", """{"x":1,"x":1}""", " ".repeat(64) + "1")) {
            work = { AttemptEnd.Returned(raw) }
            assertEquals(Status.REJECTED, execute(SandboxPolicy(maxValueBytes = 64)).status)
        }
        assertEquals(0, judgments)
        assertEquals(0, effects)
    }

    @Test fun `a release refusal or exhausted aggregate budget closes access for subsequent writes`() {
        fun twice(port: HostPort): AttemptEnd {
            port.call("issue", "{}")
            assertEquals("""{"kind":"denied"}""", port.call("issue", "{}"))
            return AttemptEnd.Returned("1")
        }
        work = ::twice
        for (policy in listOf(SandboxPolicy(maxCalls = 1), SandboxPolicy(maxValueBytes = 8),
            SandboxPolicy { it != Boundary.RELEASE })) {
            val before = effects
            val outcome = execute(policy)
            assertEquals(before + 1, effects)
            assertTrue(outcome.receipts.single().isWrite)
            assertEquals(Status.REJECTED, outcome.status)
            assertNull(outcome.value)
        }
        val refused = execute(SandboxPolicy { it != Boundary.CALL })
        assertEquals(Status.REJECTED, refused.status)
        assertFalse(refused.writeMayHaveRun)
        assertEquals(3, effects)
        assertEquals(0, judgments)
    }

    @Test fun `no callback is accepted in cleanup after return or after a transport failure`() {
        lateinit var retained: HostPort
        cleanup = { port ->
            retained = port
            assertEquals("""{"kind":"denied"}""", port.call("issue", "{}"))
        }
        assertEquals(Status.ACCEPTED, execute().status)
        assertEquals("""{"kind":"denied"}""", retained.call("issue", "{}"))
        assertEquals(0, effects)
        work = { it.call("issue", "{}"); error("transport lost after dispatch") }
        val lost = execute()
        assertEquals(Status.INDETERMINATE, lost.status)
        assertEquals(1, effects)
        assertTrue(lost.receipts.single().isWrite)
        assertTrue(lost.writeMayHaveRun)
        assertNull(lost.value)
    }

    @Test fun `overlap and a terminal result during a pending write cannot publish or hide that write`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        lateinit var pending: java.util.concurrent.CompletableFuture<String>
        onWrite = { entered.countDown(); check(release.await(5, TimeUnit.SECONDS)) }
        work = { port ->
            pending = java.util.concurrent.CompletableFuture.supplyAsync { port.call("issue", "{}") }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertEquals("""{"kind":"denied"}""", port.call("issue", "{}"))
            AttemptEnd.Returned("1")
        }
        val outcome = try { execute() } finally { release.countDown() }
        assertEquals("""{"kind":"denied"}""", pending.get(3, TimeUnit.SECONDS))
        assertEquals(Status.INDETERMINATE, outcome.status)
        assertEquals(1, effects)
        assertEquals(listOf(Receipt("issue", Disposition.IN_FLIGHT, true)), outcome.receipts)
        assertTrue(outcome.writeMayHaveRun)
        assertEquals(0, judgments)
    }

    @Test fun `profile controls are a snapshot`() {
        controls.clear()
        assertEquals(Status.ACCEPTED, execute().status)
        assertEquals(3, provider.profile.controls.size)
    }

    @Test fun `the host deadline stops a provider that has not reported its own timeout`() {
        val closed = CountDownLatch(1)
        work = { port ->
            check(stopRequested.await(3, TimeUnit.SECONDS))
            assertEquals("""{"kind":"denied"}""", port.call("issue", "{}"))
            AttemptEnd.Returned("1")
        }
        cleanup = { closed.countDown() }
        val short = ProgramContract("limited", contract.entry, contract.result, contract.operations,
            contract.bind, deadline = Duration.ofMillis(300))
        val outcome = Sandbox(provider).run(short, Program.supplied(short, "test"), "x")
        assertEquals(Status.TIMED_OUT, outcome.status)
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        assertEquals(0, stopRequested.count)
        assertEquals(0, effects)
        assertEquals(0, judgments)
    }
}
