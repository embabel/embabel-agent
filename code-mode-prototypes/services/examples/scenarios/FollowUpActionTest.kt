package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.live.LiveAuthor
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.spi.ServiceLanguage
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.core.Agent
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.test.integration.IntegrationTestUtils
import com.embabel.agent.test.integration.ScriptedLlmOperations
import org.aopalliance.intercept.MethodInterceptor
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.springframework.aop.framework.ProxyFactory
import org.springframework.aop.support.AopUtils
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

internal const val QUESTION = "For customers in the west region with paid orders, find everyone with at least " +
    "600 cents in net spend on those orders (line amounts less refunds). Use a single query to calculate each " +
    "customer's total as score, highest first, then customer ID ascending. For each customer at 900 cents or more, " +
    "check for an open incident. If one is open, use the assigned support route. For everyone else who qualifies, " +
    "including those below 900, use their current offer route. Only look up what you need. Return the customer ID, " +
    "score in cents and exact route for each qualifying customer in query order."

private val hiddenExamples = listOf("C17", "C24", "C39", "C41", "C56", "team-violet", "review-27")
internal val recordings = Path.of("services/flows/follow-up")
internal val generated = Path.of("target/live-follow-up")

internal enum class SalesCase(val purchases: List<Storefront.Purchase>, val incidents: Set<String>) {
    ORIGINAL(Storefront.orders, setOf("C17")),
    ORDER_PENDING(Storefront.orders.map { if (it.id == "O2") it.copy(state = "PENDING") else it }, setOf("C17")),
    ISSUE_CLOSED(Storefront.orders, emptySet()),
    EMPTY(emptyList(), emptySet()),
}

internal class FollowUpFixture(
    private val case: SalesCase,
    provider: SandboxProvider?,
    private val minimum: Int = 600,
    supportTeam: SupportTeam = SupportTeam(),
    checks: DraftChecks? = null,
    language: ServiceLanguage? = null,
) : AutoCloseable {
    val spring = AnnotationConfigApplicationContext()
    data class Call(val name: String, val argument: String, val result: Any, val thread: Thread)
    private val calls = CopyOnWriteArrayList<Call>()
    private val started = CopyOnWriteArrayList<String>()
    val operations get() = calls.map { it.name }
    val attempts get() = started.toList()

    fun reset() {
        calls.clear()
        started.clear()
    }

    private fun <T : Any> managed(name: String, service: T): T {
        val factory = ProxyFactory(service)
        factory.isProxyTargetClass = true
        factory.addAdvice(MethodInterceptor { call ->
            val method = call.method
            if (!method.isAnnotationPresent(CodeModeRead::class.java)) return@MethodInterceptor call.proceed()
            val operation = "$name.${method.name}"
            started += operation
            val args = call.arguments
            val argument = if (method.name == "sql") {
                assertEquals(listOf("west", minimum), args.drop(1))
                "west/$minimum"
            } else args.single() as String
            val result = checkNotNull(call.proceed())
            calls += Call(operation, argument, result, Thread.currentThread())
            result
        })
        val proxy = service.javaClass.cast(factory.proxy)
        assertTrue(AopUtils.isCglibProxy(proxy))
        spring.beanFactory.registerSingleton(name, proxy)
        return proxy
    }

    private val sales = managed("salesReports", SalesReports(case.purchases))
    private val incidents = managed("incidentDesk", IncidentDesk(case.incidents))
    private val support = managed("supportTeam", supportTeam)
    private val offers = managed("offerDesk", OfferDesk())
    val catalog = ServiceCatalog.of(sales, incidents, support, offers)

    init {
        if (provider == null) spring.register(DefaultReads::class.java)
        else {
            val sandbox = ServiceSandbox(provider)
            spring.beanFactory.registerSingleton("environment",
                ProgrammingEnvironment(sandbox, language ?: sandbox.defaultLanguage, checks) { catalog })
        }
        spring.register(FollowUpAgent::class.java)
        spring.refresh()
    }

    // Independent fixture oracle. Check unnecessary lookups as well as missing or invented report rows.
    fun verify(
        label: String, report: FollowUpReport, caller: Thread? = null, queryOnly: Boolean = false,
        expectedOwner: String = "team-violet",
    ) {
        // A caught service failure must not erase an extra lookup from the evidence.
        assertEquals(started.sorted(), operations.sorted())
        val c17 = when (case) {
            SalesCase.ORDER_PENDING -> FollowUp("C17", 750, "review-41")
            SalesCase.ISSUE_CLOSED -> FollowUp("C17", 1000, "review-41")
            else -> FollowUp("C17", 1000, expectedOwner)
        }
        val c24 = FollowUp("C24", 1000, "review-27")
        val c39 = FollowUp("C39", 600, "review-12")
        val followUps = when (case) {
            SalesCase.EMPTY -> emptyList()
            SalesCase.ORDER_PENDING -> listOf(c24, c17, c39)
            else -> listOf(c17, c24, c39)
        }
        val expected = if (queryOnly) followUps.map { it.copy(route = "none") } else followUps
        assertEquals(FollowUpReport(expected), report)
        assertTrue(calls.isNotEmpty(), "Expected a successful SQL query")
        val query = calls.first()
        assertEquals("salesReports.sql", query.name)
        assertEquals(expected.map { Score(it.customer, it.score) }, query.result)
        val remaining = calls.drop(1)
        val routed = if (queryOnly) emptyList() else expected
        val required = routed.flatMap { row ->
            val id = row.customer
            val route = if (row.route == expectedOwner) "supportTeam.owner" else "offerDesk.quote"
            listOfNotNull(if (row.score >= 900) "incidentDesk.active:$id" else null, "$route:$id")
        }
        assertEquals(required.sorted(), remaining.map { "${it.name}:${it.argument}" }.sorted())
        for (row in routed) {
            val steps = remaining.filter { it.argument == row.customer }
            if (row.score >= 900) assertEquals("incidentDesk.active", steps.first().name)
            assertEquals(row.route, steps.last().result)
        }
        if (caller != null) assertTrue(onThread(caller))
        println("$label $case calls=${calls.size} ${calls.joinToString { "${it.name}(${it.argument})=${it.result}" }}")
        println("$label $case report=$report")
    }

    fun verifyRefundQueue(report: FollowUpReport, expectedOwner: String) {
        val matches = if (case == SalesCase.EMPTY) emptyList() else listOf(Score("C17", 150), Score("C39", 100))
        val open = case == SalesCase.ORIGINAL || case == SalesCase.ORDER_PENDING
        val rows = if (open) listOf(FollowUp("C17", 150, expectedOwner)) else emptyList()
        assertEquals(FollowUpReport(rows), report)
        assertEquals(started.sorted(), operations.sorted())
        assertEquals("salesReports.sql", calls.first().name)
        assertEquals(matches, calls.first().result)
        val checks = matches.map { "incidentDesk.active:${it.customer}" }
        val owners = rows.map { "supportTeam.owner:${it.customer}" }
        assertEquals((checks + owners).sorted(), calls.drop(1).map { "${it.name}:${it.argument}" }.sorted())
        if (open) {
            assertEquals("incidentDesk.active", calls.first { it.argument == "C17" }.name)
            assertEquals(expectedOwner, calls.single { it.name == "supportTeam.owner" }.result)
        }
    }

    fun onThread(caller: Thread) = calls.isNotEmpty() && calls.all { it.thread === caller }
    fun threadCount() = calls.map { it.thread }.distinct().size

    override fun close() = spring.close()
}

class FollowUpActionTest {
    @Test fun local() = exercise(null, null)

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    fun remoteReplay() = exercise(RemoteProvider(), null)

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SCENARIO_AUTHOR", matches = ".+")
    fun remoteLive(@TempDir directory: Path) = exercise(RemoteProvider(), directory)

    private fun exercise(remote: RemoteProvider?, directory: Path?) {
        val live = directory?.let {
            LiveAuthor(Path.of(System.getenv("CODE_MODE_SCENARIO_AUTHOR")), it, generated, withheld = hiddenExamples)
        }
        var source = if (live == null) Files.readString(recordings.resolve("program.js")) else null
        for (case in SalesCase.entries) {
            val author = source?.let { ScriptedLlmOperations().returnObject(Draft(it)) } ?: checkNotNull(live)
            FollowUpFixture(case, remote ?: RhinoProvider()).use { fixture ->
                val bean = fixture.spring.getBean(FollowUpAgent::class.java)
                val agent = AgentMetadataReader().createAgentMetadata(bean) as Agent
                val platform = IntegrationTestUtils.dummyAgentPlatform(author, fixture.spring)
                val process = platform.createAgentProcess(agent, ProcessOptions.DEFAULT, mapOf("request" to UserInput(QUESTION)))
                val output = process.run().resultOfType(FollowUpReport::class.java)
                assertEquals(agent.actions.single().name, process.history.single().actionName)
                fixture.verify("action", output, Thread.currentThread())
                if (source == null) source = checkNotNull(live).source
                val draft = checkNotNull(source)
                val prompt = if (author is ScriptedLlmOperations) author.promptsReceived.single()
                    else Files.readString(generated.resolve("prompt.txt"))
                if (live == null) {
                    // The recorded draft predates the instruction about JavaScript name shadowing.
                    val original = Files.readString(recordings.resolve("prompt.txt")).trim()
                    val guidance = "Do not declare local variables named incidentDesk, offerDesk, salesReports, supportTeam. " +
                        "Use different names for the replies."
                    assertEquals(original.replaceFirst("Task: ", guidance + "\nTask: "), prompt.trim())
                }
                assertTrue(QUESTION in prompt && fixture.catalog.functions.all { it.operation in prompt })
                assertFalse(hiddenExamples.any { it in prompt || it in draft })
                if (remote != null) {
                    val session = remote.sessions.last()
                    assertTrue(session.source.contains(draft))
                    assertEquals(fixture.operations, session.operations)
                    println("$case worker=${session.worker} ${session.runtime} linked=${session.sha256} callerThread=${fixture.onThread(Thread.currentThread())}")
                }
            }
        }
        if (remote != null) {
            println("host=${System.getProperty("os.name")}/${System.getProperty("os.arch")} transport=docker-over-ssh")
            assertEquals(SalesCase.entries.size, remote.sessions.size)
            assertEquals(remote.sessions.size, remote.sessions.map { it.worker }.distinct().size)
            assertEquals(1, remote.sessions.map { it.sha256 }.distinct().size)
        }
        if (live != null) assertEquals(1, live.requests)
        println("action modelRequests=${live?.requests ?: 0} source=${RemoteProvider.sha256(checkNotNull(source))}")
    }
}
