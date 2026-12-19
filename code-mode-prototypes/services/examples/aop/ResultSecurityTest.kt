package com.embabel.agent.codemode.prototype.services.aop

import com.embabel.agent.api.codemode.DenialPhase
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.spi.Attempt
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptEnd
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptHandle
import com.embabel.agent.codemode.prototype.sandbox.spi.HostPort
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.CodeModeRead
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.services.spring.CodeModeMethodSecurity
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.aop.support.AopUtils
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.access.prepost.PostAuthorize
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import java.util.concurrent.CopyOnWriteArrayList

class ResultSecurityTest {
    @Test
    fun `a denied statement never reaches the local worker even if the guest catches the error`() =
        compare(RhinoProvider())

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    fun `a denied statement never reaches the remote worker even if the guest catches the error`() =
        compare(RemoteProvider())

    private fun compare(provider: SandboxProvider) {
        AnnotationConfigApplicationContext(StatementSecurity::class.java).use { context ->
            val service = context.getBean(StatementService::class.java)
            assertTrue(AopUtils.isCglibProxy(service))
            val reads = context.getBean(StatementReads::class.java)
            val env = ServiceEnvironment(ServiceCatalog.of(service), String::class.java, String::class.java)
            val program = env.program("""
                function main(input) {
                  try { return statementService.read(input).detail; }
                  catch (error) { return "caught:" + error.message; }
                }
            """.trimIndent())
            val wire = StatementWire(provider)
            val sandbox = ServiceSandbox(wire)

            fun exercise(principal: String, id: String, expected: String?) {
                val token = UsernamePasswordAuthenticationToken.authenticated(principal, null, emptyList())
                val previous = SecurityContextHolder.getContext()
                try {
                    SecurityContextHolder.setContext(SecurityContextHolder.createEmptyContext().apply { authentication = token })
                    reads.calls.clear()
                    if (expected == null) {
                        assertThrows(AccessDeniedException::class.java) { service.read(id) }
                    } else {
                        assertEquals(Statement(principal, expected), service.read(id))
                    }
                    assertEquals(listOf(principal to id), reads.calls)

                    val result = sandbox.run(env, program, id)
                    // Post-authorization suppresses the return value but cannot prevent the body from running.
                    assertEquals(listOf(principal to id, principal to id), reads.calls)
                    assertSame(token, SecurityContextHolder.getContext().authentication)
                    assertSame(program, result.program)
                    val receipt = result.receipts.single()
                    assertEquals("statementService.read", receipt.operation)
                    assertFalse(result.writeMayHaveRun)
                    if (expected == null) {
                        assertEquals("""{"kind":"denied"}""", wire.replies.last())
                        assertEquals(AttemptEnd.Returned(""""caught:denied""""), wire.ends.last())
                        assertEquals(DenialPhase.AFTER_INVOCATION, receipt.denialPhase)
                        assertEquals(Disposition.DENIED, receipt.disposition)
                        assertEquals(Status.AUTHORIZATION_DENIED, result.status)
                        assertEquals(listOf("Authorization denied"), result.gaps)
                        assertNull(result.value)
                    } else {
                        assertNull(receipt.denialPhase)
                        assertEquals(Disposition.RELEASED, receipt.disposition)
                        assertEquals(Status.ACCEPTED, result.status)
                        assertEquals(expected, result.value)
                    }
                } finally {
                    SecurityContextHolder.setContext(previous)
                }
            }

            exercise("alice", "S1", "alice-detail")
            exercise("alice", "S2", null)
            exercise("bob", "S2", "bob-detail")
            assertEquals(3, wire.replies.size)
            assertEquals(3, wire.ends.size)
            if (provider is RemoteProvider) {
                assertEquals(3, provider.sessions.map { it.worker }.distinct().size)
                assertEquals(1, provider.sessions.map { it.sha256 }.distinct().size)
                provider.sessions.forEach { assertEquals(listOf("statementService.read"), it.operations) }
            }
        }
    }
}

/** Capture the actual host response and the guest's return before sandbox result assessment. */
private class StatementWire(private val delegate: SandboxProvider) : SandboxProvider by delegate {
    val replies = CopyOnWriteArrayList<String>()
    val ends = CopyOnWriteArrayList<AttemptEnd>()

    override fun start(attempt: Attempt, port: HostPort): AttemptHandle {
        val handle = delegate.start(attempt, HostPort { operation, args ->
            port.call(operation, args).also(replies::add)
        })
        return object : AttemptHandle by handle {
            override fun await() = handle.await().also(ends::add)
        }
    }
}

data class Statement(val owner: String, val detail: String)

class StatementReads {
    val calls = mutableListOf<Pair<String, String>>()
}

@Service
class StatementService(private val reads: StatementReads) {
    @CodeModeRead("One statement, subject to the returned owner's access policy", maxCalls = 1)
    @PostAuthorize("returnObject.owner == authentication.name")
    fun read(id: String): Statement {
        reads.calls.add(SecurityContextHolder.getContext().authentication!!.name to id)
        return when (id) {
            "S1" -> Statement("alice", "alice-detail")
            "S2" -> Statement("bob", "bob-detail")
            else -> error("Unknown statement")
        }
    }
}

@Configuration(proxyBeanMethods = false)
@EnableMethodSecurity(proxyTargetClass = true)
@Import(CodeModeMethodSecurity::class, StatementService::class, StatementReads::class)
class StatementSecurity
