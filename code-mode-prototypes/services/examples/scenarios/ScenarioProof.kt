package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.api.Outcome
import com.embabel.agent.codemode.prototype.sandbox.api.Program
import com.embabel.agent.codemode.prototype.sandbox.live.LiveAuthor
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.CodeModeRead
import com.embabel.agent.codemode.prototype.services.api.CodeModeWrite
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.usecases.FlowLog
import com.embabel.agent.core.Agent
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.test.integration.IntegrationTestUtils
import com.embabel.agent.test.integration.ScriptedLlmOperations
import org.aopalliance.intercept.MethodInterceptor
import org.junit.jupiter.api.Assertions.*
import org.springframework.aop.framework.ProxyFactory
import org.springframework.aop.support.AopUtils
import org.springframework.context.ApplicationContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/** The live test asks for exactly one draft. Offline tests exercise the saved response. */
internal class ScenarioProof(name: String, directory: Path?, replayRemote: Boolean = false) {
    private val artifacts = Path.of("target", "live-$name")
    private val live = directory?.let { LiveAuthor(Path.of(System.getenv("CODE_MODE_SCENARIO_AUTHOR")), it, artifacts) }
    private val remote = if (directory != null || replayRemote) RemoteProvider() else null
    private val author = live ?: ScriptedLlmOperations().returnObject(
        Draft(Files.readString(Path.of("services", "flows", "$name.js")))
    )
    val provider = remote ?: RhinoProvider()
    val sandbox = ServiceSandbox(provider)
    val log = FlowLog("$name/" + when {
        live != null -> "remote-live"
        remote != null -> "recorded-remote"
        else -> "recorded-local"
    })
    private val advised = CopyOnWriteArrayList<String>()
    private var attempts = 0

    fun <T : Any> proxy(service: T): T {
        val factory = ProxyFactory(service)
        factory.isProxyTargetClass = true
        factory.addAdvice(MethodInterceptor { call ->
            val method = call.method
            if (method.isAnnotationPresent(CodeModeRead::class.java) || method.isAnnotationPresent(CodeModeWrite::class.java)) {
                advised.add(service.javaClass.simpleName.replaceFirstChar { it.lowercase() } + "." + method.name)
            }
            call.proceed()
        })
        return service.javaClass.cast(factory.proxy).also { assertTrue(AopUtils.isCglibProxy(it)) }
    }

    fun <R : Any> action(instance: Any, request: Any, result: Class<R>, spring: ApplicationContext? = null): R {
        val agent = AgentMetadataReader().createAgentMetadata(instance) as Agent
        val platform = if (spring == null) IntegrationTestUtils.dummyAgentPlatform(author)
            else IntegrationTestUtils.dummyAgentPlatform(author, spring)
        val process = platform.createAgentProcess(agent, ProcessOptions.DEFAULT, mapOf("request" to request))
        val output = process.run().resultOfType(result)
        assertEquals(1, process.history.size)
        return output
    }

    fun record(label: String, outcome: Outcome<*>, saved: Program) {
        assertSame(saved, outcome.program)
        val operations = outcome.receipts.map { it.operation }
        assertEquals(operations, advised.toList())
        advised.clear()
        if (attempts++ == 0) log.proposed("Program", "source SHA-256 ${RemoteProvider.sha256(saved.source)}, digest ${saved.digest}")
        if (remote != null) {
            val session = remote.sessions.last()
            assertEquals(attempts, remote.sessions.size)
            assertTrue(session.source.contains(saved.source))
            assertEquals(session.operations, operations)
            log.existing("Remote worker", "${session.worker} ${session.runtime}, linked SHA-256 ${session.sha256}")
        }
        log.existing("Spring proxy calls", operations.joinToString())
        log.proposed(label, "${outcome.status} value=${outcome.value} gaps=${outcome.gaps} " +
            outcome.receipts.joinToString { it.disposition.name })
    }

    fun verifySingleRead(operation: String, hiddenId: String) {
        assertEquals(listOf(operation), advised.toList())
        if (live != null) {
            assertEquals(1, live.requests)
            assertFalse(hiddenId in Files.readString(artifacts.resolve("prompt.txt")))
            val session = checkNotNull(remote).sessions.single()
            assertTrue(session.source.contains(live.source))
            assertEquals(advised.toList(), session.operations)
            log.existing("Remote worker", "$operation on ${session.worker}, linked SHA-256 ${session.sha256}")
            log.publish()
        }
    }

    fun finish(saved: Program, hiddenId: String) {
        if (live != null) {
            assertEquals(1, live.requests)
            assertEquals(live.source, saved.source)
            assertFalse(hiddenId in Files.readString(artifacts.resolve("prompt.txt")))
        }
        if (remote != null) {
            assertEquals(attempts, remote.sessions.map { it.worker }.distinct().size)
            assertEquals(1, remote.sessions.map { it.sha256 }.distinct().size)
            log.existing("Author", "${live?.requests ?: 0} model request(s) for $attempts fresh containers")
        }
        log.publish()
    }
}
