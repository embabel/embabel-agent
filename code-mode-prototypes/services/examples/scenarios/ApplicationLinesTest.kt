package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.GraalProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.core.Agent
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.test.integration.IntegrationTestUtils
import com.embabel.agent.test.integration.ScriptedLlmOperations
import dev.langchain4j.agent.tool.ToolExecutionRequest
import dev.langchain4j.data.message.AiMessage
import dev.langchain4j.model.chat.ChatModel as LangChainModel
import dev.langchain4j.model.chat.request.ChatRequest
import dev.langchain4j.model.chat.response.ChatResponse as LangChainResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.ToolCallingChatOptions
import org.springframework.aop.scope.ScopedProxyUtils
import org.springframework.aop.support.AopUtils
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Scope
import org.springframework.context.annotation.ScopedProxyMode
import org.springframework.context.support.SimpleThreadScope
import java.net.http.HttpClient
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.time.Duration
import java.time.Instant

private const val REFUNDS = "Build a support queue for west customers refunded at least 100 cents on paid orders. " +
    "Use one query, highest total refunds first, then customer ID. Check for an open incident on each match. " +
    "Include only open cases with their assigned support route and refunded cents as score. Do not request offers."

private val refundSql = """
    SELECT c.id AS customer, SUM(r.cents) AS score
    FROM customers c JOIN orders o ON c.id = o.customer_id
    JOIN refunds r ON r.order_id = o.id
    WHERE c.region = :region AND o.state = 'PAID'
    GROUP BY c.id HAVING SUM(r.cents) >= :minimum
    ORDER BY score DESC, customer ASC LIMIT 10
""".trimIndent()

private val methods = mapOf(
    "sql" to setOf("statement", "region", "minimum"),
    "active" to setOf("customer"),
    "owner" to setOf("customer"),
    "quote" to setOf("customer"),
)

/** Play the same model decisions through each framework's own method discovery and dispatch. */
private class RecordedDecisions(job: QueueJob, expectedOwner: String) {
    private val turns = when (job) {
        QueueJob.OUTREACH -> Files.readAllLines(recordings.resolve("default-original.jsonl"))
        QueueJob.REFUNDS -> listOf(
            """{"calls":[{"name":"sql","arguments":{"statement":${pilotJson.writeValueAsString(refundSql)},"region":"west","minimum":100}}]}""",
            """{"calls":[{"name":"active","arguments":{"customer":"C17"}},{"name":"active","arguments":{"customer":"C39"}}]}""",
            """{"calls":[{"name":"owner","arguments":{"customer":"C17"}}]}""",
            """{"rows":[{"customer":"C17","score":150,"route":"team-violet"}]}""",
        )
    }.map { pilotJson.readTree(it.replace("team-violet", expectedOwner)) }
    private val replies = turns.iterator()
    private var callNumber = 0

    fun classic(): ScriptedLlmOperations {
        val model = ScriptedLlmOperations()
        for (turn in turns) {
            for (call in turn.path("calls")) {
                model.callTool(call.path("name").stringValue(), call.path("arguments").toString())
            }
        }
        return model.returnObject(pilotJson.treeToValue(turns.last(), FollowUpReport::class.java))
    }

    fun spring() = object : ChatModel {
        override fun getOptions() = ToolCallingChatOptions.builder().build()
        override fun call(prompt: Prompt): ChatResponse {
            val tools = (prompt.options as ToolCallingChatOptions).toolCallbacks
            assertEquals(methods, tools.associate {
                val definition = it.toolDefinition
                definition.name() to pilotJson.readTree(definition.inputSchema()).path("properties").propertyNames().toSet()
            })
            val turn = replies.next()
            val calls = turn.path("calls").mapIndexed { _, call ->
                AssistantMessage.ToolCall("call-${++callNumber}", "function", call.path("name").stringValue(),
                    call.path("arguments").toString())
            }
            val message = if (calls.isEmpty()) AssistantMessage(turn.toString())
                else AssistantMessage.builder().content("").toolCalls(calls).build()
            return ChatResponse(listOf(Generation(message)))
        }
    }

    fun langChain() = object : LangChainModel {
        override fun doChat(request: ChatRequest): LangChainResponse {
            assertEquals(methods, request.toolSpecifications().associate { it.name() to it.parameters().properties().keys })
            val turn = replies.next()
            val calls = turn.path("calls").mapIndexed { _, call ->
                ToolExecutionRequest.builder().id("call-${++callNumber}").name(call.path("name").stringValue())
                    .arguments(call.path("arguments").toString()).build()
            }
            val message = if (calls.isEmpty()) AiMessage.from(turn.toString()) else AiMessage.from(calls)
            return LangChainResponse.builder().aiMessage(message).build()
        }
    }
}

private val QueueJob.minimum get() = if (this == QueueJob.OUTREACH) 600 else 100
private val QueueJob.question get() = if (this == QueueJob.OUTREACH) QUESTION +
    " Aggregate line amounts and refunds separately by order before joining. " +
    "Count each order's net amount once in the customer total." else REFUNDS

private fun FollowUpFixture.grade(job: QueueJob, report: FollowUpReport, expectedOwner: String = "team-violet") {
    if (job == QueueJob.OUTREACH) verify("outreach", report, expectedOwner = expectedOwner)
    else verifyRefundQueue(report, expectedOwner)
}

private fun FollowUpFixture.withApplications(
    job: QueueJob, expectedOwner: String = "team-violet", run: (AnnotationConfigApplicationContext) -> Unit,
) {
    AnnotationConfigApplicationContext().use { app ->
        for (type in listOf(SalesReports::class.java, IncidentDesk::class.java, SupportTeam::class.java, OfferDesk::class.java)) {
            val name = type.simpleName.replaceFirstChar { it.lowercase() }
            app.beanFactory.registerSingleton(name, spring.getBean(type))
        }
        app.beanFactory.registerSingleton("provider", RhinoProvider())
        app.beanFactory.registerSingleton("client", ChatClient.create(RecordedDecisions(job, expectedOwner).spring()))
        app.beanFactory.registerSingleton("model", RecordedDecisions(job, expectedOwner).langChain())
        app.register(QueueConfiguration::class.java, FollowUpAgent::class.java, ClassicQueue::class.java,
            SpringQueue::class.java, LangChainQueue::class.java, FixedQueue::class.java)
        app.refresh()
        run(app)
    }
}

class ApplicationLinesTest {
    private fun recordedDraft(job: QueueJob): Draft {
        val record = Files.readAllLines(recordings.resolve("queue-drafts.jsonl"))
            .map { pilotJson.readTree(it) }.single { it.path("job").stringValue() == job.name }
        return Draft(record.path("source").stringValue())
    }

    @Configuration(proxyBeanMethods = false)
    class DeskSnapshot {
        var open = setOf("C17")
        var minutes = 29
        val resolvedAt = mutableListOf<Int>()

        @Bean
        @Scope("snapshot", proxyMode = ScopedProxyMode.TARGET_CLASS)
        fun incidentDesk() = IncidentDesk(open)

        @Bean
        @Scope("snapshot", proxyMode = ScopedProxyMode.TARGET_CLASS)
        fun supportTeam(): SupportTeam {
            resolvedAt += minutes
            return SupportTeam(minutes)
        }
    }

    @Test
    fun generatedJavaScriptFollowsCurrentSpringTargets() = checkScopedTargets(RhinoProvider())

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_GRAAL_HOME", matches = ".+")
    fun graalFollowsCurrentSpringTargets() = checkScopedTargets(GraalProvider())

    private fun checkScopedTargets(provider: SandboxProvider) {
        val draft = recordedDraft(QueueJob.REFUNDS)
        val scope = SimpleThreadScope()
        AnnotationConfigApplicationContext().use { app ->
            app.beanFactory.registerScope("snapshot", scope)
            app.beanFactory.registerSingleton("provider", provider)
            app.register(QueueConfiguration::class.java, DeskSnapshot::class.java, SalesReports::class.java,
                OfferDesk::class.java, FollowUpAgent::class.java)
            app.refresh()
            val snapshot = app.getBean(DeskSnapshot::class.java)
            val support = app.getBean("supportTeam")
            val incidents = app.getBean("incidentDesk")
            val agent = AgentMetadataReader().createAgentMetadata(app.getBean(FollowUpAgent::class.java)) as Agent

            fun replay(): List<FollowUp> {
                val model = ScriptedLlmOperations().returnObject(draft)
                val platform = IntegrationTestUtils.dummyAgentPlatform(model, app)
                val process = platform.createAgentProcess(agent, ProcessOptions.DEFAULT,
                    mapOf("request" to UserInput(REFUNDS)))
                val rows = process.run().resultOfType(FollowUpReport::class.java).rows
                val prompt = model.promptsReceived.single()
                for (name in listOf("salesReports.sql", "incidentDesk.active", "supportTeam.owner", "offerDesk.quote")) {
                    assertTrue(name in prompt)
                }
                return rows
            }

            // End the simulated caller scope without refreshing Spring or rebuilding the catalog.
            fun nextSnapshot() {
                scope.remove(ScopedProxyUtils.getTargetBeanName("supportTeam"))
                scope.remove(ScopedProxyUtils.getTargetBeanName("incidentDesk"))
            }

            assertTrue(snapshot.resolvedAt.isEmpty())
            assertEquals(listOf(FollowUp("C17", 150, "team-violet")), replay())
            nextSnapshot()
            snapshot.minutes = 30
            assertEquals(listOf(FollowUp("C17", 150, "duty-manager")), replay())
            nextSnapshot()
            snapshot.open = emptySet()
            assertEquals(emptyList<FollowUp>(), replay())
            assertEquals(listOf(29, 30), snapshot.resolvedAt)
            assertTrue(AopUtils.isCglibProxy(support) && AopUtils.isCglibProxy(incidents))
            assertSame(support, app.getBean("supportTeam"))
            assertSame(incidents, app.getBean("incidentDesk"))
        }
    }

    @ParameterizedTest
    @EnumSource(QueueJob::class)
    fun sameProxiesAndTypedResult(job: QueueJob) {
        val draft = recordedDraft(job)
        for (case in SalesCase.entries) exercise(job, case, draft, SupportTeam(), "team-violet")
        exercise(job, SalesCase.ORIGINAL, draft, SupportTeam(elapsedMinutes = 30), "duty-manager")
    }

    private fun exercise(job: QueueJob, case: SalesCase, draft: Draft, support: SupportTeam, expectedOwner: String) {
        FollowUpFixture(case, RhinoProvider(), job.minimum, support).use { fixture ->
            fixture.withApplications(job, expectedOwner) { app ->
                fun check(report: FollowUpReport) {
                    fixture.grade(job, report, expectedOwner)
                    fixture.reset()
                }
                fun invoke(type: Class<*>, model: ScriptedLlmOperations, input: Any = UserInput(job.question)): FollowUpReport {
                    val agent = AgentMetadataReader().createAgentMetadata(app.getBean(type)) as Agent
                    val platform = IntegrationTestUtils.dummyAgentPlatform(model, app)
                    val process = platform.createAgentProcess(agent, ProcessOptions.DEFAULT, mapOf("request" to input))
                    return process.run().resultOfType(FollowUpReport::class.java)
                }

                check(invoke(FollowUpAgent::class.java, ScriptedLlmOperations().returnObject(draft)))
                check(invoke(FixedQueue::class.java, ScriptedLlmOperations(), job))
                // The tool decisions are a tape for the original data only.
                if (case == SalesCase.ORIGINAL) {
                    check(invoke(ClassicQueue::class.java, RecordedDecisions(job, expectedOwner).classic()))
                    check(app.getBean(SpringQueue::class.java).review(job.question))
                    check(app.getBean(QueueAssistant::class.java).review(job.question))
                }
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_QUEUE_DRAFTS", matches = "1")
    fun freshDrafts() {
        val key = checkNotNull(System.getenv("OPENAI_API_KEY"))
        val output = Files.createFile(Path.of("target/queue-drafts.jsonl"))
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
        for (job in QueueJob.entries) {
            val model = PilotOpenAi(client, key, structured = true, modelId = "gpt-6-luna", draft = true)
            val started = Instant.now()
            val timer = System.nanoTime()
            var source: String? = null
            var result: FollowUpReport? = null
            FollowUpFixture(SalesCase.ORIGINAL, RhinoProvider(), job.minimum).use { fixture ->
                val attempt = runCatching {
                    fixture.withApplications(job) { app ->
                        val once = ChatModel { prompt ->
                            check(model.turns.isEmpty())
                            model.call(prompt)
                        }
                        result = runPilotAction(job.question, app, once, structured = true) { source = it }
                        fixture.grade(job, checkNotNull(result))
                    }
                }
                val record = mapOf(
                    "job" to job.name, "startedAt" to started.toString(),
                    "elapsedMs" to Duration.ofNanos(System.nanoTime() - timer).toMillis(),
                    "error" to attempt.exceptionOrNull()?.javaClass?.simpleName,
                    "source" to source, "report" to result, "attempts" to fixture.attempts,
                    "completed" to fixture.operations, "modelTurns" to model.turns,
                )
                Files.writeString(output, pilotJson.writeValueAsString(record) + "\n", APPEND)
                attempt.getOrThrow()
            }
        }
    }
}
