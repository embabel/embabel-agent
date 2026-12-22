package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.api.Reply
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import com.embabel.agent.core.Action
import com.embabel.agent.core.Agent
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.core.internal.LlmOperations
import com.embabel.agent.core.support.LlmInteraction
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.test.integration.IntegrationTestUtils
import com.embabel.agent.test.integration.ScriptedLlmOperations
import com.embabel.chat.Message
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.opentest4j.AssertionFailedError
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.ToolCallingChatOptions
import org.springframework.ai.tool.definition.ToolDefinition
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import java.net.http.HttpClient
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

internal const val QUERY_CONTROL =
    "For customers in the west region with paid orders, use one SQL query to find everyone with at least " +
        "600 cents in net spend on those orders (line amounts less refunds). Return customer ID and total " +
        "as score, highest first, then customer ID ascending. Use route 'none' in every row. " +
        "Do not call the incident, support or offer services."

class FollowUpPilotTest {
    @Test
    fun missingUsageIsDistinctFromZero() {
        val usage = pilotUsage(pilotJson.readTree(
            """{"input_tokens":3,"output_tokens":0,"cache_read_input_tokens":0}""",
        ))
        assertEquals(
            mapOf("input_tokens" to 3, "output_tokens" to 0, "cache_read_input_tokens" to 0,
                "cache_creation_input_tokens" to null),
            usage,
        )
        assertEquals(listOf(null, null, null, null), pilotUsage(pilotJson.missingNode()).values.toList())
    }

    @Test
    fun openAiAccountingSeparatesCacheHitsFromInclusivePromptTokens() {
        val fields = pilotOpenAiUsage(pilotJson.readTree(
            """{"usage":{"prompt_tokens":200,"completion_tokens":25,"prompt_tokens_details":{"cached_tokens":150}}}""",
        ))
        assertEquals(mapOf("input_tokens" to 50, "output_tokens" to 25, "cache_read_input_tokens" to 150,
            "cache_creation_input_tokens" to null, "provider_prompt_tokens" to 200), fields)
        val missing = pilotOpenAiUsage(pilotJson.readTree("""{"usage":{"prompt_tokens":200,"completion_tokens":25}}"""))
        assertEquals(null, missing["input_tokens"])
        assertEquals(200, missing["provider_prompt_tokens"])
        val writes = pilotOpenAiUsage(pilotJson.readTree(
            """{"usage":{"prompt_tokens":200,"prompt_tokens_details":{"cached_tokens":120,"cache_write_tokens":30}}}""",
        ))
        assertEquals(50, writes["input_tokens"])
        assertEquals(30, writes["cache_creation_input_tokens"])
    }

    @Test
    fun nativeLoopsUseTheSameToolsAndConsumeAReply() {
        val definitions = mutableListOf<List<ToolDefinition>>()
        // Replay the same SQL argument through all native tool loops.
        val sql = pilotJson.readTree(Files.readAllLines(recordings.resolve("default-empty.jsonl")).first())
            .path("calls").get(0).path("arguments")
        for (run in listOf(::pilotEmbabel, ::pilotSpring, ::pilotLangChain)) {
            FollowUpFixture(SalesCase.EMPTY, RhinoProvider()).use { fixture ->
                var turns = 0
                val model = ChatModel { prompt ->
                    val callbacks = (prompt.options as ToolCallingChatOptions).toolCallbacks
                    definitions += callbacks.map { it.toolDefinition }
                    val answer = when (++turns) {
                        1 -> AssistantMessage.builder().content("").toolCalls(listOf(
                            AssistantMessage.ToolCall("test-1", "function", "sql", pilotJson.writeValueAsString(sql)),
                        )).build()
                        2 -> {
                            val results = prompt.instructions.filterIsInstance<ToolResponseMessage>()
                                .flatMap { it.responses }
                            assertEquals(listOf("test-1" to "[]"), results.map { it.id() to it.responseData() })
                            AssistantMessage("""{"rows":[]}""")
                        }
                        else -> error("Unexpected turn")
                    }
                    ChatResponse(listOf(Generation(answer)))
                }
                val report = readReport(run(model, QUESTION, pilotTools(fixture)))
                fixture.verify("offline-native-loop", report)
                assertEquals(2, turns)
            }
        }
        assertEquals(6, definitions.size)
        for (index in listOf(2, 4)) assertEquals(
            definitions[0].map { listOf(it.name(), it.description(), it.inputSchema()) },
            definitions[index].map { listOf(it.name(), it.description(), it.inputSchema()) },
        )
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_MATCHED_PILOT", matches = "1")
    fun paid() {
        val provider = System.getenv("CODE_MODE_PILOT_PROVIDER") ?: "anthropic"
        require(provider in setOf("anthropic", "openai"))
        val keyName = if (provider == "openai") "OPENAI_API_KEY" else "ANTHROPIC_API_KEY"
        val apiKey = checkNotNull(System.getenv(keyName)) { "$keyName is required" }
        val structured = System.getenv("CODE_MODE_PILOT_STRUCTURED") == "1"
        val modelId = System.getenv("CODE_MODE_PILOT_OPENAI_MODEL") ?: PILOT_OPENAI_MODEL
        require(modelId in setOf(PILOT_OPENAI_MODEL, "gpt-6-luna"))
        require(!structured || provider == "openai")
        val output = Path.of(System.getenv("CODE_MODE_PILOT_OUTPUT") ?: "target/pilot-usage.jsonl")
        Files.writeString(output, "", CREATE_NEW)
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
        val cases = listOf(SalesCase.ORIGINAL, SalesCase.ORDER_PENDING, SalesCase.EMPTY)
        val routes = pilotRoutes()
        for (repeat in 1..2) {
            val ordered = if (repeat == 1) routes else routes.reversed()
            for ((index, case) in (cases + SalesCase.ORIGINAL).withIndex()) {
                val queryOnly = index == cases.size
                for (route in ordered) {
                    val model = if (provider == "openai") PilotOpenAi(client, apiKey, structured, modelId, draft = route == PilotRoute.CODE_MODE)
                        else PilotAnthropic(client, apiKey)
                    val row = runTrial(case, queryOnly, repeat, route, model, structured)
                    Files.writeString(output, pilotJson.writeValueAsString(row) + "\n", APPEND)
                    // A rejected credential affects the whole matrix.
                    check(model.turns.none { it.status in setOf(401, 403, 404, 429) }) {
                        "Provider rejected access or rate-limited the run. Attempted trials were retained."
                    }
                }
            }
        }
    }

    private fun runTrial(
        case: SalesCase, queryOnly: Boolean, repeat: Int, route: PilotRoute, model: PilotModel,
        structured: Boolean,
    ): Map<String, Any?> {
        val question = if (queryOnly) QUERY_CONTROL else QUESTION
        val task = if (structured) "$question Aggregate line amounts and refunds separately by order before joining. " +
            "Count each order's net amount once in the customer total." else question
        val started = Instant.now()
        val timer = System.nanoTime()
        var outcome = "error"
        var report: FollowUpReport? = null
        var detail: String? = null
        var operations = emptyList<String>()
        var checks = emptyList<String>()
        var source: String? = null
        try {
            FollowUpFixture(case, route.provider()).use { fixture ->
                try {
                    report = if (route == PilotRoute.CODE_MODE) {
                        runPilotAction(task, fixture.spring, model, structured) { source = it }
                    } else {
                        val catalog = fixture.catalog
                        val contract = ServiceEnvironment(catalog, Unit::class.java, FollowUpReport::class.java).describe()
                        val instructions = "$task\n$contract\n" +
                            "Use the native tools by their method names. Batch independent calls when possible. " +
                            "Finish with only JSON matching {\"rows\":[{\"customer\":\"ID\",\"score\":0,\"route\":\"ROUTE\"}]}."
                        val tools = pilotTools(fixture)
                        val raw = when (route) {
                            PilotRoute.EMBABEL -> pilotEmbabel(model, instructions, tools)
                            PilotRoute.SPRING_AI -> pilotSpring(model, instructions, tools)
                            PilotRoute.LANGCHAIN4J -> pilotLangChain(model, instructions, tools)
                            else -> error("Expected a tool loop")
                        }
                        readReport(raw)
                    }
                } finally {
                    operations = fixture.operations
                    checks = fixture.attempts
                }
                fixture.verify(route.name, checkNotNull(report), queryOnly = queryOnly)
                outcome = "correct"
            }
        } catch (failure: AssertionFailedError) {
            outcome = if (report == null) "error" else "wrong"
            detail = failure.message
        } catch (failure: Exception) {
            detail = failure.javaClass.simpleName
            if (model.turns.lastOrNull()?.stopReason in setOf("refusal", "content_filter")) outcome = "refusal"
        }
        return linkedMapOf(
            "variant" to if (structured) "structured_with_sql_hint" else "original",
            "repeat" to repeat, "case" to if (queryOnly) "QUERY_ONLY" else case.name,
            "worker" to if (route == PilotRoute.CODE_MODE) route.provider().profile.name else null,
            "route" to route.name, "startedAt" to started.toString(),
            "elapsedMs" to Duration.ofNanos(System.nanoTime() - timer).toMillis(),
            "outcome" to outcome, "detail" to detail, "report" to report, "source" to source,
            "attemptedServiceCalls" to checks, "completedServiceCalls" to operations,
            "modelTurns" to model.turns.map { turn ->
                mapOf("startedAt" to turn.startedAt.toString(), "elapsedMs" to turn.elapsedMs,
                    "httpStatus" to turn.status, "model" to turn.model, "stopReason" to turn.stopReason,
                    "usage" to turn.usage, "rawUsage" to turn.rawUsage)
            },
        )
    }
}

internal fun runPilotAction(
    task: String, spring: AnnotationConfigApplicationContext, model: ChatModel, structured: Boolean,
    agentType: Class<*> = FollowUpAgent::class.java,
    language: String = "JavaScript",
    record: (String) -> Unit = {},
): FollowUpReport {
    val author = object : LlmOperations by ScriptedLlmOperations() {
        override fun <O> createObject(
            messages: List<Message>, interaction: LlmInteraction, outputClass: Class<O>,
            agentProcess: AgentProcess, action: Action?,
        ): O {
            require(outputClass == Draft::class.java)
            require(interaction.tools.isEmpty() && interaction.toolGroups.isEmpty())
            val prompt = messages.joinToString("\n") { it.content }
            val format = if (structured) "Put the $language source in the required JSON object's source field."
                else "Return only the JavaScript source. Do not use Markdown."
            val answer = checkNotNull(model.call(Prompt("$prompt\n$format")).result.output.text).trim()
            val source = if (structured) pilotJson.readTree(answer).path("source").stringValue()
                else answer.removePrefix("```javascript").removePrefix("```js").removeSuffix("```").trim()
            record(source)
            return outputClass.cast(Draft(source))
        }
    }
    val bean = spring.getBean(agentType)
    val agent = AgentMetadataReader().createAgentMetadata(bean) as Agent
    val platform = IntegrationTestUtils.dummyAgentPlatform(author, spring)
    val process = platform.createAgentProcess(agent, ProcessOptions.DEFAULT, mapOf("request" to UserInput(task)))
    val output = process.run().resultOfType(FollowUpReport::class.java)
    assertEquals(agent.actions.single().name, process.history.single().actionName)
    return output
}

private data class PilotCustomer(val customer: String)
private data class PilotQuery(val statement: String, val region: String, val minimum: Int)

internal fun pilotTools(fixture: FollowUpFixture): List<Tool> = fixture.catalog.functions.map { fn ->
    require(!fn.isWrite)
    val count = AtomicInteger()
    val schema = if (fn.name == "sql") PilotQuery::class.java else PilotCustomer::class.java
    Tool.create(fn.name, fn.description, Tool.InputSchema.of(schema)) { args ->
        check(count.incrementAndGet() <= fn.maxCalls) { "Service call limit" }
        when (val reply = fixture.catalog.invoke(fn.operation, pilotJson.readTree(args))) {
            is Reply.Released -> Tool.Result.text(pilotJson.writeValueAsString(reply.value))
            else -> Tool.Result.text("""{"error":"read refused"}""")
        }
    }
}

internal fun readReport(raw: String): FollowUpReport {
    val body = pilotJson.readTree(raw)
    val rows = body.path("rows")
    require(body.size() == 1 && rows.isArray)
    for (row in rows) {
        require(row.size() == 3 && row.path("customer").isString && row.path("route").isString)
        require(row.path("score").let { it.isIntegralNumber && it.canConvertToInt() })
    }
    return pilotJson.readValue(raw, FollowUpReport::class.java)
}
