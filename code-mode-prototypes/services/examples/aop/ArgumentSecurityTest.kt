package com.embabel.agent.codemode.prototype.services.aop

import com.embabel.agent.api.codemode.DenialPhase
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.CallbackThread
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.CodeModeRead
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.services.spring.CodeModeMethodSecurity
import org.aopalliance.intercept.MethodInterceptor
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.aop.framework.Advised
import org.springframework.aop.support.AopUtils
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Service
import java.util.concurrent.CopyOnWriteArrayList

class ArgumentSecurityTest {
    @Test
    fun `Spring checks authority and owner for direct and local reads`() = exercise(RhinoProvider())

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    fun `Spring checks authority and owner for direct and remote reads`() = exercise(RemoteProvider())

    private fun exercise(provider: SandboxProvider) {
        AnnotationConfigApplicationContext(StatementConfig::class.java).use { spring ->
            val service = spring.getBean(PersonalStatements::class.java)
            val trace = spring.getBean(StatementTrace::class.java)
            assertTrue(AopUtils.isCglibProxy(service))
            // Observe entry before Spring Security so a denied proxy call is distinct from no dispatch.
            (service as Advised).addAdvice(0, MethodInterceptor { call ->
                if (call.method.name != "read") return@MethodInterceptor call.proceed()
                trace.owners.add(call.arguments.single() as String)
                trace.thread = Thread.currentThread()
                trace.principal = SecurityContextHolder.getContext().authentication?.name
                try {
                    call.proceed()
                } catch (error: Exception) {
                    trace.failure = error
                    throw error
                }
            })
            val env = ServiceEnvironment(ServiceCatalog.of(service), String::class.java, String::class.java)
            val saved = env.program("""
                function main(input) {
                  try { return personalStatements.read(input); }
                  catch (e) { return "fallback"; }
                }
            """.trimIndent())
            val caller = ServiceSandbox(provider)
            val previous = SecurityContextHolder.getContext()
            try {
                fun checkRead(user: String?, authority: String, owner: String, denied: Class<out Exception>? = null) {
                    val context = SecurityContextHolder.createEmptyContext()
                    if (user != null) context.authentication = UsernamePasswordAuthenticationToken.authenticated(
                        user, null, listOf(SimpleGrantedAuthority(authority))
                    )
                    SecurityContextHolder.setContext(context)
                    val expected = if (denied == null) "statement:$owner" else null
                    if (denied == null) assertEquals(expected, service.read(owner))
                    else assertThrows(denied) { service.read(owner) }
                    trace.verify(user, owner, denied)

                    fun callback(sandbox: ServiceSandbox, providerThread: Boolean = false) {
                        val error = if (providerThread) AuthenticationCredentialsNotFoundException::class.java else denied
                        val result = sandbox.run(env, saved, owner)
                        val receipt = result.receipts.single()
                        assertSame(saved, result.program)
                        assertEquals("personalStatements.read", receipt.operation)
                        assertFalse(receipt.isWrite)
                        assertFalse(result.writeMayHaveRun)
                        if (error == null) {
                            assertNull(receipt.denialPhase)
                            assertEquals(Disposition.RELEASED, receipt.disposition)
                            assertEquals(Status.ACCEPTED, result.status)
                            assertEquals(expected, result.value)
                        } else {
                            // The guest caught the exception. Its well-typed fallback must still be discarded.
                            val phase = if (error == AuthenticationCredentialsNotFoundException::class.java)
                                DenialPhase.UNKNOWN else DenialPhase.BEFORE_INVOCATION
                            assertEquals(phase, receipt.denialPhase)
                            assertEquals(Disposition.DENIED, receipt.disposition)
                            assertEquals(Status.AUTHORIZATION_DENIED, result.status)
                            assertEquals(listOf("Authorization denied"), result.gaps)
                            assertNull(result.value)
                        }
                        trace.verify(if (providerThread) null else user, owner, error, providerThread)
                        assertSame(context, SecurityContextHolder.getContext())
                    }

                    callback(caller)
                    if (user == "alex" && denied == null) {
                        callback(ServiceSandbox(provider, CallbackThread.PROVIDER), providerThread = true)
                    }
                }

                checkRead("alex", "statement:read", "alex")
                checkRead("alex", "statement:view", "alex", AccessDeniedException::class.java)
                checkRead("alex", "statement:read", "sam", AccessDeniedException::class.java)
                checkRead(null, "", "sam", AuthenticationCredentialsNotFoundException::class.java)
                checkRead("sam", "statement:read", "sam")
            } finally {
                SecurityContextHolder.setContext(previous)
            }
            if (provider is RemoteProvider) {
                assertEquals(6, provider.sessions.map { it.worker }.distinct().size)
                assertEquals(1, provider.sessions.map { it.sha256 }.distinct().size)
                provider.sessions.forEach { session ->
                    assertEquals(listOf("personalStatements.read"), session.operations)
                    assertTrue(session.source.contains(saved.source))
                }
            }
        }
    }
}

@Service
class PersonalStatements(private val trace: StatementTrace) {
    @CodeModeRead("Read the statement belonging to the authenticated owner", maxCalls = 1)
    @PreAuthorize("hasAuthority('statement:read') and #p0 == authentication.name")
    fun read(owner: String): String {
        trace.bodies.add(owner)
        return "statement:$owner"
    }
}

class StatementTrace {
    val owners = CopyOnWriteArrayList<String>()
    val bodies = CopyOnWriteArrayList<String>()
    @Volatile var principal: String? = null
    @Volatile var thread: Thread? = null
    @Volatile var failure: Exception? = null

    fun verify(user: String?, owner: String, error: Class<out Exception>?, providerThread: Boolean = false) {
        assertEquals(listOf(owner), owners)
        assertEquals(user, principal)
        assertEquals(!providerThread, thread === Thread.currentThread())
        if (error == null) assertNull(failure) else assertInstanceOf(error, failure)
        assertEquals(if (error == null) listOf(owner) else emptyList<String>(), bodies)
        owners.clear()
        bodies.clear()
        failure = null
        principal = null
        thread = null
    }
}

@Configuration(proxyBeanMethods = false)
@EnableMethodSecurity(proxyTargetClass = true)
@Import(CodeModeMethodSecurity::class, PersonalStatements::class, StatementTrace::class)
class StatementConfig
