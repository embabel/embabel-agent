package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.tool.Tool
import com.embabel.agent.codemode.prototype.sandbox.api.Reply
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.opentest4j.AssertionFailedError
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.model.tool.ToolCallingChatOptions
import java.net.http.HttpClient
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

private fun changeTools(fixture: ChangeFixture): List<Tool> = fixture.catalog.functions.map { fn ->
    require(!fn.isWrite && fn.parameters.isEmpty() && fn.maxCalls == 1)
    val count = AtomicInteger()
    Tool.create(fn.name, "${fn.serviceDescription} ${fn.description} Returns ${fn.returns}. ${fn.resultDescription} Maximum calls: ${fn.maxCalls}.",
        Tool.InputSchema.empty()) { args ->
        check(pilotJson.readTree(args).let { it.isObject && it.size() == 0 }) { "Expected empty arguments" }
        check(count.incrementAndGet() <= fn.maxCalls) { "Service call limit" }
        when (val reply = fixture.catalog.invoke(fn.operation, pilotJson.readTree(args))) {
            is Reply.Released -> Tool.Result.text(pilotJson.writeValueAsString(reply.value))
            else -> Tool.Result.text("""{"error":"read refused"}""")
        }
    }
}

class ChangePilotTest {
    @Test
    fun nativeLoopsDeliverTheSameThreeReads() {
        val definitions = mutableListOf<List<List<String>>>()
        for (run in listOf(::pilotEmbabel, ::pilotSpring, ::pilotLangChain)) {
            ChangeFixture(Portfolio.BASE).use { fixture ->
                var turns = 0
                val tools = changeTools(fixture)
                val model = ChatModel { prompt ->
                    val callbacks = (prompt.options as ToolCallingChatOptions).toolCallbacks
                    definitions += callbacks.map {
                        val d = it.toolDefinition
                        listOf(d.name(), d.description(), d.inputSchema())
                    }
                    val answer = when (++turns) {
                        1 -> AssistantMessage.builder().content("").toolCalls(callbacks.mapIndexed { index, callback ->
                            AssistantMessage.ToolCall("read-$index", "function", callback.toolDefinition.name(), "{}")
                        }).build()
                        2 -> {
                            val responses = prompt.instructions.filterIsInstance<ToolResponseMessage>()
                                .flatMap { it.responses }
                            assertEquals(3, responses.size)
                            assertEquals(setOf("read-0", "read-1", "read-2"), responses.map { it.id() }.toSet())
                            require(responses.all { pilotJson.readTree(it.responseData()).isArray })
                            AssistantMessage(pilotJson.writeValueAsString(fixture.expected(ChangeJob.RECOVERY)))
                        }
                        else -> error("Unexpected turn")
                    }
                    ChatResponse(listOf(Generation(answer)))
                }
                val report = readReport(run(model, ChangeJob.RECOVERY.question, tools))
                fixture.verify(ChangeJob.RECOVERY, report)
                assertEquals(2, turns)
            }
        }
        assertEquals(6, definitions.size)
        assertEquals(definitions[0], definitions[2])
        assertEquals(definitions[0], definitions[4])
        require(definitions[0].all { pilotJson.readTree(it[2]).path("properties").size() == 0 })
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_CHANGE_REPLAY", matches = ".+")
    fun replayDraftsAcrossPortfolios() {
        val lines = Files.readAllLines(Path.of(System.getenv("CODE_MODE_CHANGE_REPLAY")))
        val drafts = lines.filter { it.isNotBlank() }.map { pilotJson.readTree(it) }
            .filter { it.path("route").stringValue() == "CODE_MODE" && it.path("source").isString }
        require(drafts.isNotEmpty()) { "No captured programs to replay" }
        val counts = sortedMapOf<String, MutableList<Int>>()
        for (draft in drafts) {
            val original = draft.path("case").stringValue()
            val job = ChangeJob.valueOf(original.substringBefore('_'))
            val from = Portfolio.valueOf(original.substringAfter('_'))
            for (target in Portfolio.entries) {
                val key = "${job.name} ${from.name}->${target.name}"
                val tally = counts.getOrPut(key) { mutableListOf(0, 0) }
                tally[1]++
                try {
                    ChangeFixture(target).use { fixture ->
                        val model = ChatModel {
                            val body = pilotJson.writeValueAsString(mapOf("source" to draft.path("source").stringValue()))
                            ChatResponse(listOf(Generation(AssistantMessage(body))))
                        }
                        val report = runPilotAction(job.question, fixture.spring, model, structured = true,
                            agentType = ChangeAgent::class.java)
                        fixture.verify(job, report)
                        tally[0]++
                    }
                } catch (_: AssertionFailedError) {
                    // Incorrect or incomplete on this portfolio.
                } catch (_: Exception) {
                    // Execution or decoding failed on this portfolio.
                }
            }
        }
        println("Change draft replay: " + counts.entries.joinToString { (key, tally) -> "$key ${tally[0]}/${tally[1]}" })
        for ((key, tally) in counts) assertEquals(tally[1], tally[0], key)
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_CHANGE_PILOT", matches = "1")
    fun paid() {
        val key = checkNotNull(System.getenv("OPENAI_API_KEY")) { "OPENAI_API_KEY is required" }
        val output = Path.of(checkNotNull(System.getenv("CODE_MODE_CHANGE_OUTPUT")) { "Output path required" })
        Files.writeString(output, "", CREATE_NEW)
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
        val routes = pilotRoutes()
        var index = 0
        for (repeat in 1..2) for (job in ChangeJob.entries) for (portfolio in Portfolio.entries) {
            // Rotate the first route across cases and reverse the order on the second repeat.
            val ordered = routes.indices.map { routes[(it + index) % routes.size] }
                .let { if (repeat == 1) it else it.reversed() }
            index++
            for (route in ordered) {
                val model = PilotOpenAi(client, key, structured = true, modelId = "gpt-6-luna",
                    draft = route == PilotRoute.CODE_MODE)
                val row = trial(job, portfolio, repeat, route, model)
                Files.writeString(output, pilotJson.writeValueAsString(row) + "\n", APPEND)
                check(model.turns.none { it.status in setOf(401, 403, 404, 429) }) {
                    "Provider rejected access or rate-limited the run. Attempted trials retained."
                }
            }
        }
    }

    private fun trial(job: ChangeJob, portfolio: Portfolio, repeat: Int, route: PilotRoute,
        model: PilotModel): Map<String, Any?> {
        val started = Instant.now()
        val timer = System.nanoTime()
        var outcome = "error"
        var report: FollowUpReport? = null
        var detail: String? = null
        var source: String? = null
        var attempts = emptyList<String>()
        var completed = emptyList<String>()
        try {
            ChangeFixture(portfolio, provider = route.provider()).use { fixture ->
                try {
                    report = if (route == PilotRoute.CODE_MODE) {
                        runPilotAction(job.question, fixture.spring, model, structured = true,
                            agentType = ChangeAgent::class.java) { source = it }
                    } else {
                        val instructions = "${job.question}\n" +
                            "Use the native tools. Batch independent reads when possible. Finish with the required JSON report."
                        val raw = when (route) {
                            PilotRoute.EMBABEL -> pilotEmbabel(model, instructions, changeTools(fixture))
                            PilotRoute.SPRING_AI -> pilotSpring(model, instructions, changeTools(fixture))
                            PilotRoute.LANGCHAIN4J -> pilotLangChain(model, instructions, changeTools(fixture))
                            else -> error("Expected tool loop")
                        }
                        readReport(raw)
                    }
                    fixture.verify(job, checkNotNull(report))
                    outcome = "correct"
                } finally {
                    attempts = fixture.attempts.toList()
                    completed = fixture.completed.toList()
                }
            }
        } catch (failure: AssertionFailedError) {
            outcome = if (report == null) "error" else "wrong"
            detail = failure.javaClass.simpleName
        } catch (failure: Exception) {
            detail = failure.javaClass.simpleName
            if (model.turns.lastOrNull()?.stopReason in setOf("refusal", "content_filter")) outcome = "refusal"
        }
        return linkedMapOf(
            "variant" to "structured", "repeat" to repeat, "case" to "${job.name}_${portfolio.name}",
            "worker" to if (route == PilotRoute.CODE_MODE) route.provider().profile.name else null,
            "route" to route.name, "startedAt" to started.toString(),
            "elapsedMs" to Duration.ofNanos(System.nanoTime() - timer).toMillis(),
            "outcome" to outcome, "detail" to detail, "report" to report, "source" to source,
            "attemptedServiceCalls" to attempts, "completedServiceCalls" to completed,
            "modelTurns" to model.turns.map { turn ->
                mapOf("startedAt" to turn.startedAt.toString(), "elapsedMs" to turn.elapsedMs,
                    "httpStatus" to turn.status, "model" to turn.model, "stopReason" to turn.stopReason,
                    "usage" to turn.usage, "rawUsage" to turn.rawUsage)
            },
        )
    }
}
