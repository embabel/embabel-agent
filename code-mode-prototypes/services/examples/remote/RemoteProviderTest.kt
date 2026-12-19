package com.embabel.agent.codemode.prototype.services.remote

import com.embabel.agent.api.codemode.DenialPhase
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Receipt
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.services.live.Incidents
import com.embabel.agent.codemode.prototype.services.live.Policy
import com.embabel.agent.codemode.prototype.services.live.RenewalServices
import com.embabel.agent.codemode.prototype.services.live.Watchlist
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import java.nio.file.Files
import java.nio.file.Path

@EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
class RemoteProviderTest {
    private val provider = RemoteProvider()
    private val sandbox = ServiceSandbox(provider)

    @Test
    fun `one saved program works unchanged with either provider without a model`() {
        AnnotationConfigApplicationContext(RenewalServices::class.java).use { spring ->
            val env = ServiceEnvironment(ServiceCatalog.discover(spring), Policy::class.java, Watchlist::class.java)
            val program = env.program(Files.readString(Path.of("services/flows/renewals.js")))
            val input = Policy(20)
            val local = ServiceSandbox(RhinoProvider()).run(env, program, input)
            val remote = sandbox.run(env, program, input)
            assertEquals(Status.ACCEPTED, local.status)
            assertEquals(Status.ACCEPTED, remote.status)
            assertSame(program, local.program)
            assertSame(program, remote.program)
            assertEquals(Watchlist(listOf("R1", "R2")), remote.value)
            assertEquals(local.value, remote.value)
            assertEquals(local.receipts, remote.receipts)
            assertEquals(remote.receipts.map { it.operation }, provider.sessions.single().operations)
        }
    }

    @Test
    fun `a caught denial cannot grant a remote program a result`() = withService { env, services ->
        val program = env.program("""
            function main(ref) {
              try { return incidents.open(ref); } catch (ignored) { return 1; }
            }
        """.trimIndent())
        val result = sandbox.run(env.withAccess { _, _ -> false }, program, "R1")
        assertEquals(Status.AUTHORIZATION_DENIED, result.status)
        assertEquals(listOf(Receipt("incidents.open", Disposition.DENIED, denialPhase = DenialPhase.BEFORE_INVOCATION)), result.receipts)
        assertTrue(services.reads.isEmpty())
        assertNull(result.value)
    }

    @Test
    fun `transport loss after Spring read leaves the receipt without retrying`() = withService { env, services ->
        val program = env.program("function main(ref) { return incidents.open(ref); }")
        lateinit var connection: Process
        val interrupted = RemoteProvider { connection = it }
        val disconnect = env.withAccess { _, _ ->
            if (services.reads.isNotEmpty()) connection.destroyForcibly()
            true
        }
        val result = ServiceSandbox(interrupted).run(disconnect, program, "R1")
        assertEquals(Status.INDETERMINATE, result.status)
        assertNull(result.value)
        assertEquals(listOf(Receipt("incidents.open", Disposition.RELEASED)), result.receipts)
        assertEquals(listOf("incidents.open"), services.reads.toList())
        assertEquals(1, interrupted.sessions.size)
    }

    @Test
    fun `the deadline includes a remote program that never calls back`() = withService { env, services ->
        val result = sandbox.run(env, env.program("function main(ref) { while (true) {} }"), "R1")
        assertEquals(1, provider.sessions.size, "Worker must have acknowledged the source")
        assertEquals(Status.TIMED_OUT, result.status)
        assertNull(result.value)
        assertTrue(result.receipts.isEmpty())
        assertTrue(services.reads.isEmpty())
    }

    private fun withService(test: (ServiceEnvironment<String, Int>, RenewalServices) -> Unit) =
        AnnotationConfigApplicationContext(RenewalServices::class.java).use { spring ->
            val catalog = ServiceCatalog.from(spring, Incidents::class.java)
            val env = ServiceEnvironment(catalog, String::class.java, Int::class.java)
            test(env, spring.getBean(RenewalServices::class.java))
        }
}
