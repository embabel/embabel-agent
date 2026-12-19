package com.embabel.agent.codemode.prototype.services.live

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.CodeModeParam
import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeService
import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.ServiceCall
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.api.Outcome
import com.embabel.agent.codemode.prototype.sandbox.live.LiveAuthor
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.usecases.FlowLog
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.core.internal.LlmOperations
import com.embabel.agent.test.integration.IntegrationTestUtils
import com.embabel.agent.test.integration.ScriptedLlmOperations
import org.aopalliance.intercept.MethodInterceptor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.springframework.aop.framework.ProxyFactory
import org.springframework.aop.support.AopUtils
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import com.embabel.agent.core.Agent as CoreAgent

class ServiceCodeModeTest {
    @Test
    fun `one draft uses advised Spring services and runs again under a different policy`() {
        val author = ScriptedLlmOperations().returnObject(Draft(SCRIPT))
        assertEquals(SCRIPT, exercise(author))
        assertEquals(1, author.promptsReceived.size)
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_CATALOG_AUTHOR", matches = ".+")
    fun `a model chooses methods from the catalog and its exact draft runs twice`(@TempDir directory: Path) {
        val author = LiveAuthor(Path.of(System.getenv("CODE_MODE_CATALOG_AUTHOR")), directory, Path.of("target", "live-catalog"))
        val source = exercise(author)
        assertEquals(1, author.requests)
        assertEquals(author.source, source)
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_REMOTE_AUTHOR", matches = ".+")
    fun `live draft runs off machine with the original Action and current Spring data`(@TempDir directory: Path) {
        val author = LiveAuthor(Path.of(System.getenv("CODE_MODE_REMOTE_AUTHOR")), directory, Path.of("target", "live-catalog-remote"))
        val provider = RemoteProvider()
        val source = exercise(author, provider = provider)
        assertEquals(1, author.requests)
        assertEquals(author.source, source)
        assertEquals(3, provider.sessions.map { it.worker }.distinct().size)
        assertEquals(1, provider.sessions.map { it.sha256 }.distinct().size)
    }

    @Test
    fun `a plausible list without supporting service reads is rejected`() {
        val guess = """function main(input) { return {refs: ["R1", "R2"]}; }"""
        exercise(ScriptedLlmOperations().returnObject(Draft(guess)), expectRejection = true)
    }

    private fun exercise(
        author: LlmOperations,
        expectRejection: Boolean = false,
        provider: SandboxProvider = RhinoProvider(),
    ): String =
        AnnotationConfigApplicationContext(RenewalServices::class.java).use { spring ->
            val views = arrayOf(Renewals::class.java, Usage::class.java, Incidents::class.java)
            views.forEach { assertTrue(AopUtils.isAopProxy(spring.getBean(it))) }
            val catalog = ServiceCatalog.discover(spring)
            val remote = provider as? RemoteProvider
            val mode = when {
                remote != null -> "remote-live"
                author is LiveAuthor -> "live"
                else -> "scripted"
            }
            val log = FlowLog("service-catalog/$mode")
            log.proposed("ServiceCatalog.discover", catalog.functions.joinToString { it.operation })
            assertEquals(4, catalog.functions.size)
            val env = ServiceEnvironment(catalog, Policy::class.java, Watchlist::class.java)
                .withAssessment(::assess)
            val services = spring.getBean(RenewalServices::class.java)
            val reads = services.reads
            val sandbox = ServiceSandbox(provider)
            val action = ReviewAgent(env, sandbox, reads)
            val agent = AgentMetadataReader().createAgentMetadata(action) as CoreAgent
            val platform = IntegrationTestUtils.dummyAgentPlatform(author)
            val process = platform.createAgentProcess(agent, ProcessOptions.DEFAULT, mapOf("input" to Policy(20)))
            val first = process.run().resultOfType(Review::class.java).outcome
            val saved = requireNotNull(first.program)
            if (expectRejection) {
                assertEquals(Status.REJECTED, first.status)
                assertEquals(listOf("Missing renewal list"), first.gaps)
                assertTrue(reads.isEmpty())
                return@use saved.source
            }
            log.existing("PromptRunner.createObject", "one draft, no service invocations during authoring")
            log.proposed("ServicePrograms.write", saved.digest)
            if (remote != null) {
                log.existing("Host JVM", "${System.getProperty("os.name")}/${System.getProperty("os.arch")}, Java ${Runtime.version().feature()}")
                log.existing("Draft SHA-256", RemoteProvider.sha256(saved.source))
            }
            fun verify(outcome: Outcome<Watchlist>, expected: List<String>, threshold: Int) {
                assertEquals(Status.ACCEPTED, outcome.status, outcome.gaps.toString())
                assertEquals(Watchlist(expected), outcome.value)
                assertTrue(outcome.receipts.all { it.disposition == Disposition.RELEASED })
                assertEquals(outcome.receipts.map { it.operation }, reads.toList())
                assertEquals(setOf("renewals.due", "usage.change", "incidents.open"), reads.toSet())
                if (remote != null) {
                    val session = remote.sessions.last()
                    assertSame(saved, outcome.program)
                    assertTrue(session.source.contains(saved.source))
                    assertEquals(RemoteProvider.sha256(session.source), session.sha256)
                    assertEquals(reads.toList(), session.operations)
                    log.existing("Docker over SSH", "${session.runtime}, container ${session.worker}, threshold $threshold%")
                    log.existing("Linked JS SHA-256", session.sha256)
                    log.existing("Callback requests", session.operations.joinToString())
                    log.proposed("Host receipts", "${outcome.receipts.size} RELEASED in matching order")
                }
                log.proposed("ServiceSandbox.run", "${outcome.status} ${outcome.value}")
                log.existing("Spring advice", reads.joinToString())
                reads.clear()
            }
            verify(first, listOf("R1", "R2"), 20)
            val later = sandbox.run(env, saved, Policy(30))
            verify(later, listOf("R1"), 30)
            assertSame(saved, later.program)
            if (remote != null) {
                services.resolved.add("R1")
                log.existing("Host-only change", "R1 incident resolved. Reuse the original policy and program.")
                verify(sandbox.run(env, saved, Policy(20)), listOf("R2"), 20)
            }
            log.publish()
            saved.source
        }
}

data class Policy(val minimumDropPercent: Int)
data class Renewal(val ref: String)
data class Watchlist(val refs: List<String>)
internal data class Review(val outcome: Outcome<Watchlist>)

@Agent(description = "Check renewals against a risk policy")
internal class ReviewAgent(
    private val environment: ServiceEnvironment<Policy, Watchlist>,
    private val sandbox: ServiceSandbox,
    private val reads: List<String>,
) {
    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Assess which renewals need attention")
    fun review(policy: Policy, context: OperationContext): Review {
        val task = "Flag upcoming renewals whose usage fell by at least the policy's minimumDropPercent " +
            "and which have at least one unresolved incident. Return their references in due order."
        val program = ServicePrograms(context).write(environment, task)
        check(reads.isEmpty()) { "Authoring invoked a business service" }
        return Review(sandbox.run(environment, program, policy))
    }
}

@CodeModeService(name = "renewals", description = "Upcoming contracts")
fun interface Renewals {
    @CodeModeRead(description = "Upcoming renewals, earliest first", maxCalls = 1)
    fun due(): List<Renewal>
}

@CodeModeService(name = "usage", description = "Product consumption")
fun interface Usage {
    @CodeModeRead(description = "Signed percentage change in usage. A decline is negative.")
    fun change(@CodeModeParam(name = "ref") ref: String): Int
}

@CodeModeService(name = "incidents", description = "Customer incident history")
interface Incidents {
    @CodeModeRead(description = "Number of unresolved incidents")
    fun open(@CodeModeParam(name = "ref") ref: String): Int

    @CodeModeRead(description = "Number of previously resolved incidents")
    fun closed(@CodeModeParam(name = "ref") ref: String): Int
}

@Configuration(proxyBeanMethods = false)
internal class RenewalServices {
    val reads = CopyOnWriteArrayList<String>()
    val resolved = java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply { add("R3") }

    private fun <T : Any> advised(view: Class<T>, service: T): T {
        val factory = ProxyFactory(service)
        factory.addAdvice(MethodInterceptor { call ->
            if (call.method.declaringClass == view) reads.add("${view.simpleName.lowercase()}.${call.method.name}")
            call.proceed()
        })
        return view.cast(factory.proxy)
    }

    @Bean
    fun renewals() = advised(Renewals::class.java, Renewals { (1..4).map { Renewal("R$it") } })

    @Bean
    fun usage() = advised(Usage::class.java, Usage { ref ->
        mapOf("R1" to -30, "R2" to -20, "R3" to -50, "R4" to 10).getValue(ref)
    })

    @Bean
    fun incidents() = advised(Incidents::class.java, object : Incidents {
        override fun open(ref: String) = if (ref in resolved) 0 else 1
        override fun closed(ref: String) = 7
    })
}

// Either predicate can rule out a renewal. A positive claim requires evidence for both.
private fun assess(policy: Policy, result: Watchlist, calls: List<ServiceCall>): Assessment<Watchlist> {
    val due = calls.singleOrNull { it.operation == "renewals.due" }?.value
        ?: return Assessment.Rejected("Missing renewal list")
    fun read(operation: String, ref: String) = calls.firstOrNull {
        it.operation == operation && it.arguments.path("ref").asString() == ref
    }?.value?.asInt()
    val expected = mutableListOf<String>()
    for (row in due) {
        val ref = row.path("ref").asString()
        val change = read("usage.change", ref)
        val open = read("incidents.open", ref)
        if (open == 0 || (change != null && change > -policy.minimumDropPercent)) continue
        if (change == null || open == null) return Assessment.Rejected("Missing evidence for $ref")
        expected.add(ref)
    }
    return if (result.refs == expected) Assessment.Supported(result) else Assessment.Rejected("Unsupported watchlist")
}

private const val SCRIPT = """
function main(input) {
  var rows = renewals.due(), refs = [];
  for (var i = 0; i < rows.length; i++) {
    var ref = rows[i].ref;
    if (usage.change(ref) <= -input.minimumDropPercent && incidents.open(ref) > 0) refs.push(ref);
  }
  return {refs: refs};
}
"""
