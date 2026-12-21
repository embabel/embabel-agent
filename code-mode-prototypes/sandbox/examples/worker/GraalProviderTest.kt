package com.embabel.agent.codemode.prototype.sandbox.worker

import com.embabel.agent.api.codemode.DenialPhase
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.Control
import com.embabel.agent.codemode.prototype.sandbox.spi.Attempt
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptEnd
import com.embabel.agent.codemode.prototype.sandbox.spi.HostPort
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.services.scenarios.SupportTeam
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir

@Timeout(15)
@EnabledIfEnvironmentVariable(named = "CODE_MODE_GRAAL_HOME", matches = ".+")
class GraalProviderTest {
    private val provider = GraalProvider()
    private val noCalls = HostPort { _, _ -> error("Unexpected call") }

    private fun attempt(body: String, budget: Duration = Duration.ofSeconds(5)) =
        Attempt("function main(input, host) { $body }", "{}", budget)

    private fun run(body: String) = provider.start(attempt(body), noCalls).use { it.await() }

    @Test
    fun onlyTheJsonBridgeIsVisible() {
        val body = """
            return [typeof Java, typeof process, typeof Polyglot, typeof load,
                    typeof host.getClass, typeof host.call.getClass, Object.keys(host)];
        """
        assertEquals(AttemptEnd.Returned("""["undefined","undefined","undefined","undefined","undefined","undefined",["call"]]"""),
            run(body))
        assertEquals(AttemptEnd.Failed("JavaScript evaluation failed"), run("throw Error('sensitive')"))
        assertEquals(AttemptEnd.Failed("JavaScript evaluation failed"), run("return Promise.resolve(42)"))
    }

    @Test
    fun noFallbackWhenTheNativeImageIsAbsent(@TempDir temp: Path) {
        val modules = Files.readString(Path.of("providers/javascript-isolate/target/runtime-path.txt"))
            .split(File.pathSeparator).filterNot { Path.of(it).fileName.toString().startsWith("js-isolate-") }
        val stripped = Files.writeString(temp.resolve("runtime-path.txt"), modules.joinToString(File.pathSeparator))
        val result = GraalProvider(stripped).start(attempt("return 42"), noCalls).use { it.await() }
        assertEquals(AttemptEnd.Failed("Worker unavailable"), result)
    }

    @Test
    fun serializingAResultCannotInitiateAnotherCall() {
        val body = """return {toJSON() { return host.call("late", {}); }}"""
        assertEquals(AttemptEnd.Failed("JavaScript evaluation failed"), run(body))
    }

    @Test
    fun workerLimitsAndHostDeadlineAreIndependent() {
        assertEquals(AttemptEnd.Failed("Guest resource limit exceeded"), run("while (true) {}"))
        assertEquals(AttemptEnd.Failed("Message exceeds frame limit"), run("return '€'.repeat(30000)"))
        val short = attempt("return 42", Duration.ofNanos(1))
        assertEquals(AttemptEnd.TimedOut, provider.start(short, noCalls).use { it.await() })
        assertEquals(AttemptEnd.Returned("42"), run("return 42"))
    }

    @Test
    fun cancellationWhileAwaitingAReply() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        provider.start(attempt("return host.call('lookup', {})")) { _, _ ->
            entered.countDown()
            release.await()
            "null"
        }.use { handle ->
            try {
                assertTrue(entered.await(4, TimeUnit.SECONDS))
                handle.requestStop()
                assertEquals(AttemptEnd.Cancelled, handle.await())
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun replayChecksTheCurrentGrantEvenIfTheProgramCatchesDenial() {
        val env = ServiceEnvironment(ServiceCatalog.of(SupportTeam()), String::class.java, String::class.java)
        val program = env.program("""
            function main(id) {
              try { return supportTeam.owner(id); } catch (ignored) { return "fallback"; }
            }
        """.trimIndent())
        val sandbox = ServiceSandbox(provider)
        val first = sandbox.run(env, program, "C17")
        assertEquals(Status.ACCEPTED, first.status)
        assertEquals("team-violet", first.value)
        val denied = sandbox.run(env.withAccess { _, _ -> false }, program, "C17")
        assertEquals(Status.AUTHORIZATION_DENIED, denied.status)
        assertEquals(DenialPhase.BEFORE_INVOCATION, denied.receipts.single().denialPhase)
        assertNull(denied.value)
        val refused = ServiceSandbox(provider, Control.NO_NETWORK).run(env, program, "C17")
        assertEquals(Status.REFUSED, refused.status)
        assertTrue(refused.receipts.isEmpty())
    }
}
