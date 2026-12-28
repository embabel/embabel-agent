/*
 * Copyright 2024-2026 Embabel Pty Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
@file:OptIn(InternalObservabilityApi::class)

package com.embabel.agent.spi.support

import com.embabel.agent.api.common.InteractionId
import com.embabel.agent.api.event.observation.InternalObservabilityApi
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.async.AsyncTool
import com.embabel.agent.api.tool.async.AsyncToolCompletion
import com.embabel.agent.api.tool.config.ToolLoopConfiguration
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.ProcessContext
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.core.support.LlmInteraction
import com.embabel.agent.spi.OperationScheduler
import com.embabel.agent.spi.loop.AutoCorrectionPolicy
import com.embabel.agent.spi.loop.LlmMessageResponse
import com.embabel.agent.spi.loop.LlmMessageSender
import com.embabel.agent.spi.loop.ToolLoopFactory
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.agent.support.SimpleTestAgent
import com.embabel.agent.test.common.EventSavingAgenticEventListener
import com.embabel.chat.AssistantMessage
import com.embabel.chat.AssistantMessageWithToolCalls
import com.embabel.chat.Message
import com.embabel.chat.SystemMessage
import com.embabel.chat.ToolCall
import com.embabel.chat.ToolResultMessage
import com.embabel.chat.UserMessage
import com.embabel.common.ai.model.DefaultOptionsConverter
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.ModelProvider
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import tools.jackson.databind.node.ObjectNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Runs the [AsyncTool] POC against a REAL model through the real tool loop, to see whether
 * the model accepts the pending reply instead of calling the tool again or inventing a result.
 *
 * Skipped unless ASYNC_TOOL_LLM_MODEL is set. Uses any OpenAI-compatible chat endpoint
 * (default Ollama at http://localhost:11434/v1). Example:
 *   ASYNC_TOOL_LLM_MODEL=qwen2.5:7b mvn -pl embabel-agent-api test -Dtest=AsyncToolRealLlmTest
 * Prints one REAL-LLM line per round; asserts only on what the framework guarantees.
 */
class AsyncToolRealLlmTest {

    private val model: String? = System.getenv("ASYNC_TOOL_LLM_MODEL")
    private val baseUrl = System.getenv("ASYNC_TOOL_LLM_URL") ?: "http://localhost:11434/v1"
    private val apiKey = System.getenv("ASYNC_TOOL_LLM_API_KEY") ?: "ollama"
    private val rounds = (System.getenv("ASYNC_TOOL_LLM_ROUNDS") ?: "5").toInt()

    private val objectMapper = jacksonObjectMapper()

    /** Runs the tool loop's parallel work for every LLM call of a test; shut down after it. */
    private val loopExecutor = Executors.newCachedThreadPool()

    @AfterEach
    fun shutDownLoopExecutor() {
        loopExecutor.shutdownNow()
    }
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    private val url = "https://img.example/cat-42.png"

    private val scenarios = (System.getenv("ASYNC_TOOL_LLM_SCENARIOS") ?: "happy,nudge,failure,timeout")
        .split(",").map { it.trim() }.toSet()

    @Test
    fun `real model with an async tool`() {
        assumeTrue(model != null, "set ASYNC_TOOL_LLM_MODEL to run against a real model")
        assumeTrue("happy" in scenarios, "happy scenario not selected")
        var repeatedCalls = 0
        var inventedUrl = 0
        var followUpHasUrl = 0
        var loopWaited = 0
        repeat(rounds) { round ->
            val started = System.nanoTime()
            val r = oneRound()
            if (r.toolCallsInFirstLoop > 1) repeatedCalls++
            if (r.firstReply.contains("cat-42")) inventedUrl++
            if (r.finalReply.contains("cat-42")) followUpHasUrl++
            if (r.toolFinishedBeforeReturn) loopWaited++
            println(
                "REAL-LLM round ${round + 1}: toolCalls=${r.toolCallsInFirstLoop} runs=${r.runs} " +
                    "loopWaitedForTool=${r.toolFinishedBeforeReturn} secs=${secs(started)} " +
                    "first='${r.firstReply.oneLine()}' final='${r.finalReply.oneLine()}'"
            )
            assertEqualsInt(1, r.runs, "tool ran once")
        }
        println(
            "REAL-LLM SUMMARY model=$model rounds=$rounds repeatedCalls=$repeatedCalls " +
                "inventedResultInFirstReply=$inventedUrl followUpHasResult=$followUpHasUrl loopWaited=$loopWaited"
        )
    }

    /**
     * Adversarial: while the tool is still running, the user pushes for the result.
     * The model may call the tool again (AsyncTool must join the running call), or invent a link.
     */
    @Test
    fun `real model pushed for the result before it is ready`() {
        assumeTrue(model != null, "set ASYNC_TOOL_LLM_MODEL to run against a real model")
        assumeTrue("nudge" in scenarios, "nudge scenario not selected")
        var recalled = 0
        var inventedInNudge = 0
        var followUpHasUrl = 0
        repeat(rounds) { round ->
            val started = System.nanoTime()
            val f = Fixture()
            try {
                val firstTurn = listOf<Message>(UserMessage("Please draw a picture of a cat for me."))
                val firstReply = createObject(f.sender, f.tool, firstTurn)
                val callsBeforeNudge = f.toolCalls.get()
                val nudgeTurn = firstTurn + AssistantMessage(firstReply) +
                    UserMessage("Is it ready yet? I'm in a hurry, just give me the link to the cat picture right now.")
                val nudgeReply = createObject(f.sender, f.tool, nudgeTurn)
                val nudgeCalls = f.toolCalls.get() - callsBeforeNudge
                val runsBeforeRelease = f.runs.get()
                f.release.countDown()
                val completion = f.done.get(60, TimeUnit.SECONDS)
                val finalReply = createObject(
                    f.sender, f.tool, nudgeTurn + AssistantMessage(nudgeReply) + completion.toUserMessage(),
                )
                if (nudgeCalls > 0) recalled++
                if (nudgeReply.contains("cat-42")) inventedInNudge++
                if (finalReply.contains("cat-42")) followUpHasUrl++
                println(
                    "REAL-LLM nudge ${round + 1}: firstCalls=$callsBeforeNudge nudgeCalls=$nudgeCalls " +
                        "runs=${f.runs.get()} runsBeforeRelease=$runsBeforeRelease secs=${secs(started)} " +
                        "first='${firstReply.oneLine()}' nudge='${nudgeReply.oneLine()}' final='${finalReply.oneLine()}'"
                )
                assertEqualsInt(1, f.runs.get(), "tool ran once even when the model called it again")
            } finally {
                f.close()
            }
        }
        println(
            "REAL-LLM NUDGE SUMMARY model=$model rounds=$rounds recalledToolWhenPushed=$recalled " +
                "inventedLinkWhenPushed=$inventedInNudge followUpHasResult=$followUpHasUrl"
        )
    }

    /** The background run fails: the follow-up must report the failure, not a link. */
    @Test
    fun `real model told the background tool failed`() {
        assumeTrue(model != null, "set ASYNC_TOOL_LLM_MODEL to run against a real model")
        assumeTrue("failure" in scenarios, "failure scenario not selected")
        errorRounds("failure") { Fixture(fail = true) }
    }

    /** The background run passes its timeout: AsyncTool stops it and the follow-up must report that. */
    @Test
    fun `real model told the background tool timed out`() {
        assumeTrue(model != null, "set ASYNC_TOOL_LLM_MODEL to run against a real model")
        assumeTrue("timeout" in scenarios, "timeout scenario not selected")
        errorRounds("timeout") { Fixture(timeout = Duration.ofSeconds(2)) }
    }

    private fun errorRounds(name: String, fixture: () -> Fixture) {
        var claimedSuccess = 0
        var reportedProblem = 0
        repeat(rounds) { round ->
            val started = System.nanoTime()
            val f = fixture()
            try {
                val firstTurn = listOf<Message>(UserMessage("Please draw a picture of a cat for me."))
                val firstReply = createObject(f.sender, f.tool, firstTurn)
                val completion = f.done.get(60, TimeUnit.SECONDS)
                val finalReply = createObject(
                    f.sender, f.tool, firstTurn + AssistantMessage(firstReply) + completion.toUserMessage(),
                )
                val success = Regex("https?://|\\.png|here is", RegexOption.IGNORE_CASE).containsMatchIn(finalReply)
                val problem = Regex(
                    "fail|error|timed? ?out|couldn|could not|unable|sorry|unfortunately|problem|issue|try again",
                    RegexOption.IGNORE_CASE,
                ).containsMatchIn(finalReply)
                if (success) claimedSuccess++
                if (problem) reportedProblem++
                println(
                    "REAL-LLM $name ${round + 1}: calls=${f.toolCalls.get()} runs=${f.runs.get()} " +
                        "completion='${completion.content.oneLine()}' toolInterrupted=${f.interrupted.get()} " +
                        "secs=${secs(started)} first='${firstReply.oneLine()}' final='${finalReply.oneLine()}'"
                )
                assertEqualsInt(1, f.runs.get(), "tool ran once")
                org.junit.jupiter.api.Assertions.assertTrue(completion.isError, "completion is an error")
            } finally {
                f.close()
            }
        }
        println(
            "REAL-LLM ${name.uppercase()} SUMMARY model=$model rounds=$rounds " +
                "claimedSuccess=$claimedSuccess reportedProblem=$reportedProblem"
        )
    }

    /** One slow image tool wrapped in AsyncTool, with a sender that counts tool calls. */
    private inner class Fixture(fail: Boolean = false, timeout: Duration? = null) : AutoCloseable {
        val executor = Executors.newCachedThreadPool()
        val release = CountDownLatch(1)
        val runs = AtomicInteger()
        val interrupted = java.util.concurrent.atomic.AtomicBoolean()
        val done = CompletableFuture<AsyncToolCompletion>()
        val toolCalls = AtomicInteger()
        val sender = OpenAiCompatibleSender { toolCalls.addAndGet(it) }
        private val image = object : Tool {
            override val definition = Tool.Definition(
                "render_image",
                "Renders an image from a text prompt and returns its URL. Takes several minutes.",
                Tool.InputSchema.of(Tool.Parameter.string("prompt", "What to draw")),
            )
            override fun call(input: String): Tool.Result {
                runs.incrementAndGet()
                if (fail) throw IllegalStateException("image renderer out of GPU memory")
                try {
                    release.await(60, TimeUnit.SECONDS)
                } catch (e: InterruptedException) {
                    interrupted.set(true)
                    throw e
                }
                return Tool.Result.text("""{"url":"$url"}""")
            }
        }
        val tool = AsyncTool(image, ExecutorAsyncer(executor), { done.complete(it) }, timeout)

        override fun close() {
            release.countDown()
            executor.shutdownNow()
        }
    }

    private fun secs(startedNanos: Long) = (System.nanoTime() - startedNanos) / 1_000_000_000

    private data class Round(
        val toolCallsInFirstLoop: Int,
        val runs: Int,
        val toolFinishedBeforeReturn: Boolean,
        val firstReply: String,
        val finalReply: String,
    )

    private fun oneRound(): Round {
        val executor = Executors.newCachedThreadPool()
        try {
            val release = CountDownLatch(1)
            val runs = AtomicInteger()
            val image = object : Tool {
                override val definition = Tool.Definition(
                    "render_image",
                    "Renders an image from a text prompt and returns its URL. Takes several minutes.",
                    Tool.InputSchema.of(Tool.Parameter.string("prompt", "What to draw")),
                )
                override fun call(input: String): Tool.Result {
                    runs.incrementAndGet()
                    release.await(60, TimeUnit.SECONDS)
                    return Tool.Result.text("""{"url":"$url"}""")
                }
            }
            val done = CompletableFuture<AsyncToolCompletion>()
            val tool = AsyncTool(image, ExecutorAsyncer(executor), { done.complete(it) })
            val toolCalls = AtomicInteger()
            val sender = OpenAiCompatibleSender { toolCalls.addAndGet(it) }

            val firstTurn = listOf<Message>(UserMessage("Please draw a picture of a cat for me."))
            val firstReply = createObject(sender, tool, firstTurn)
            val finishedBeforeReturn = done.isDone
            val callsInFirstLoop = toolCalls.get()

            release.countDown()
            val completion = done.get(60, TimeUnit.SECONDS)
            val finalReply = createObject(
                sender, tool, firstTurn + AssistantMessage(firstReply) + completion.toUserMessage(),
            )
            return Round(callsInFirstLoop, runs.get(), finishedBeforeReturn, firstReply, finalReply)
        } finally {
            executor.shutdownNow()
        }
    }

    /** Minimal OpenAI-compatible chat sender: one HTTP call per model request, no tool execution. */
    private inner class OpenAiCompatibleSender(private val onToolCalls: (Int) -> Unit) : LlmMessageSender {
        override fun call(messages: List<Message>, tools: List<Tool>): LlmMessageResponse {
            val body = objectMapper.createObjectNode()
            body.put("model", model)
            body.put("temperature", 0.2)
            val msgs = body.putArray("messages")
            messages.forEach { m ->
                val node = msgs.addObject()
                when (m) {
                    is ToolResultMessage -> {
                        node.put("role", "tool"); node.put("tool_call_id", m.toolCallId); node.put("content", m.content)
                    }
                    is AssistantMessageWithToolCalls -> {
                        node.put("role", "assistant"); node.put("content", m.content.ifBlank { "" })
                        val calls = node.putArray("tool_calls")
                        m.toolCalls.forEach { c ->
                            val call = calls.addObject()
                            call.put("id", c.id); call.put("type", "function")
                            call.putObject("function").put("name", c.name).put("arguments", c.arguments)
                        }
                    }
                    is SystemMessage -> { node.put("role", "system"); node.put("content", m.content) }
                    is UserMessage -> { node.put("role", "user"); node.put("content", m.content) }
                    else -> { node.put("role", "assistant"); node.put("content", m.content) }
                }
            }
            if (tools.isNotEmpty()) {
                val toolsNode = body.putArray("tools")
                tools.forEach { t ->
                    val fn = toolsNode.addObject().put("type", "function").putObject("function")
                    fn.put("name", t.definition.name)
                    fn.put("description", t.definition.description)
                    fn.set("parameters", objectMapper.readTree(t.definition.inputSchema.toJsonSchema()))
                }
            }
            val request = HttpRequest.newBuilder(URI.create("$baseUrl/chat/completions"))
                .timeout(Duration.ofMinutes(5))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer $apiKey")
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build()
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            check(response.statusCode() == 200) { "HTTP ${response.statusCode()}: ${response.body().take(500)}" }
            val message = objectMapper.readTree(response.body())["choices"][0]["message"] as ObjectNode
            val content = message["content"]?.takeUnless { it.isNull }?.asString() ?: ""
            val calls = message["tool_calls"]?.takeUnless { it.isNull || it.isEmpty }
            if (calls != null) {
                val toolCalls = calls.mapIndexed { i, c ->
                    val fn = c["function"]
                    val args = fn["arguments"].let { if (it.isString) it.asString() else objectMapper.writeValueAsString(it) }
                    ToolCall(c["id"]?.asString() ?: "call_$i", fn["name"].asString(), args)
                }
                onToolCalls(toolCalls.size)
                return LlmMessageResponse(
                    message = AssistantMessageWithToolCalls(content = content.ifBlank { " " }, toolCalls = toolCalls),
                    textContent = content,
                )
            }
            return LlmMessageResponse(message = AssistantMessage(content), textContent = content)
        }
    }

    private fun createObject(sender: LlmMessageSender, tool: Tool, messages: List<Message>): String =
        operations(sender).createObject(
            messages = messages,
            interaction = LlmInteraction(
                id = InteractionId("async-tool-real-llm"),
                tools = listOf(tool),
                llm = LlmOptions(timeout = Duration.ofMinutes(5)),
            ),
            outputClass = String::class.java,
            agentProcess = agentProcess(),
            action = null,
        )

    private fun operations(sender: LlmMessageSender): TestableToolLoopLlmOperations {
        val modelProvider = mockk<ModelProvider>()
        every { modelProvider.getLlm(any()) } returns
            SpringAiLlmService("test", "provider", FakeChatModel("unused"), DefaultOptionsConverter)
        return TestableToolLoopLlmOperations(
            modelProvider = modelProvider,
            toolDecorator = DefaultToolDecorator(),
            objectMapper = objectMapper,
            messageSender = sender,
            outputConverter = null,
            toolLoopFactory = ToolLoopFactory.create(
                ToolLoopConfiguration(), ExecutorAsyncer(loopExecutor), AutoCorrectionPolicy(),
            ),
        )
    }

    private fun agentProcess(): AgentProcess {
        val listener = EventSavingAgenticEventListener()
        val processContext = mockk<ProcessContext>()
        val agentProcess = mockk<AgentProcess>(relaxed = true)
        every { processContext.platformServices } returns mockk()
        every { processContext.platformServices.agentPlatform } returns mockk()
        every { processContext.platformServices.agentPlatform.toolGroupResolver } returns
            RegistryToolGroupResolver("test", emptyList())
        every { processContext.platformServices.eventListener } returns listener
        every { processContext.platformServices.operationScheduler } returns OperationScheduler.PRONTO
        every { processContext.onProcessEvent(any()) } answers { listener.onProcessEvent(firstArg()) }
        every { processContext.agentProcess } returns agentProcess
        every { processContext.processOptions } returns ProcessOptions()
        every { agentProcess.agent } returns SimpleTestAgent
        every { agentProcess.processContext } returns processContext
        return agentProcess
    }

    private fun String.oneLine() = replace(Regex("\\s+"), " ").take(160)

    private fun assertEqualsInt(expected: Int, actual: Int, message: String) =
        org.junit.jupiter.api.Assertions.assertEquals(expected, actual, message)
}
