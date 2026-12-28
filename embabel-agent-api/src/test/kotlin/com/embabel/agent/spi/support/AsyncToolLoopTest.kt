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
import com.embabel.agent.api.tool.async.AsyncToolListener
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
import com.embabel.chat.ToolCall
import com.embabel.chat.ToolResultMessage
import com.embabel.chat.UserMessage
import com.embabel.common.ai.model.DefaultOptionsConverter
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.ModelProvider
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.ai.retry.TransientAiException
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * End-to-end check of the [AsyncTool] POC (embabel-agent#2346) through [ToolLoopLlmOperations]:
 * a slow tool no longer holds the tool loop, so the LLM timeout and retries don't touch it,
 * and the result reaches the model in a follow-up call, as `PromptRunner.respond(messages)` does.
 */
class AsyncToolLoopTest {

    private val objectMapper = jacksonObjectMapper()
    private val executor = Executors.newCachedThreadPool()
    private val asyncer = ExecutorAsyncer(executor)

    private val runs = AtomicInteger()
    private val completions = CopyOnWriteArrayList<AsyncToolCompletion>()
    private val done = CompletableFuture<AsyncToolCompletion>()
    private val listener = AsyncToolListener {
        completions += it
        done.complete(it)
    }

    /** Released by the test, or after 1.5 s: longer than the 1 s LLM timeout used below. */
    private val release = CountDownLatch(1)

    private val slowImage = TestTool("render_image", "Renders an image") { args ->
        runs.incrementAndGet()
        release.await(1_500, TimeUnit.MILLISECONDS)
        Tool.Result.text("""{"url":"https://img.example/cat.png","args":$args}""")
    }

    /** Never finishes until the test releases it, so a loop that waited for it would time out. */
    private val blockedImage = TestTool("render_image", "Renders an image") { args ->
        runs.incrementAndGet()
        release.await(10, TimeUnit.SECONDS)
        Tool.Result.text("""{"url":"https://img.example/cat.png","args":$args}""")
    }

    private val fastLookup = TestTool("lookup", "Looks something up") { Tool.Result.text("""{"found":true}""") }

    private val modelCalls = AtomicInteger()
    private val historiesSent = CopyOnWriteArrayList<List<Message>>()

    @AfterEach
    fun tearDown() {
        release.countDown()
        executor.shutdownNow()
    }

    @Test
    fun `slow async tool does not hold the tool loop or hit the LLM timeout`() {
        val tool = AsyncTool(blockedImage, asyncer, listener)
        val sender = recordingSender { messages ->
            if (messages.any { it is ToolResultMessage }) text("Your image is being rendered.") else toolCall("render_image")
        }

        val reply = createObject(sender, listOf(tool), llmTimeout = Duration.ofSeconds(1))

        assertEquals("Your image is being rendered.", reply)
        assertFalse(done.isDone, "the call returned while the tool was still blocked")
        assertEquals(1, tool.runningCount())
        assertEquals(2, modelCalls.get(), "no timeout, no retry")
        val pending = historiesSent.last().filterIsInstance<ToolResultMessage>().single().content
        assertTrue(pending.contains("\"status\":\"pending\""), pending)

        release.countDown()
        val completion = done.get(5, TimeUnit.SECONDS)
        assertTrue(pending.contains(completion.callId))
        assertEquals(1, runs.get())
        assertTrue(completion.content.contains("cat.png"))
    }

    @Test
    fun `result reaches the model in a follow-up respond call`() {
        val tool = AsyncTool(slowImage, asyncer, listener)
        val sender = recordingSender { messages ->
            val last = messages.last()
            when {
                last is UserMessage && last.content.contains("callId") -> text("Here it is: https://img.example/cat.png")
                messages.any { it is ToolResultMessage } -> text("Rendering, I'll send it shortly.")
                else -> toolCall("render_image")
            }
        }
        val firstTurn = listOf<Message>(UserMessage("Draw a cat"))
        val firstReply = createObject(sender, listOf(tool), messages = firstTurn)

        // Listener side: the application continues the conversation with the result
        val completion = done.get(5, TimeUnit.SECONDS)
        val followUp = firstTurn + AssistantMessage(firstReply) + completion.toUserMessage()
        val finalReply = createObject(sender, listOf(tool), messages = followUp)

        assertEquals("Here it is: https://img.example/cat.png", finalReply)
        val sentInFollowUp = historiesSent.last().last().content
        assertTrue(sentInFollowUp.contains(completion.callId) && sentInFollowUp.contains("cat.png"), sentInFollowUp)
        assertEquals(1, runs.get(), "follow-up call does not run the tool again")
        assertEquals(3, modelCalls.get())
    }

    @Test
    fun `retry after the pending reply does not start the tool again`() {
        val tool = AsyncTool(slowImage, asyncer, listener)
        val sender = recordingSender { messages ->
            when (modelCalls.get()) {
                1 -> toolCall("render_image")
                2 -> throw TransientAiException("503 from provider")
                else -> if (messages.any { it is ToolResultMessage }) text("Rendering.") else toolCall("render_image")
            }
        }

        assertEquals("Rendering.", createObject(sender, listOf(tool)))
        done.get(5, TimeUnit.SECONDS)
        assertEquals(1, runs.get())
        assertEquals(1, completions.size)
    }

    @Test
    fun `model repeating the call in the same loop joins the running call`() {
        val tool = AsyncTool(slowImage, asyncer, listener)
        val sender = recordingSender { messages ->
            when (messages.count { it is ToolResultMessage }) {
                0 -> toolCall("render_image", id = "call_1")
                1 -> toolCall("render_image", id = "call_2")
                else -> text("Rendering.")
            }
        }

        assertEquals("Rendering.", createObject(sender, listOf(tool)))
        val results = historiesSent.last().filterIsInstance<ToolResultMessage>().map { it.content }
        assertEquals(2, results.size)
        assertTrue(results[1].contains("already running"), results[1])
        val ids = results.map { objectMapper.readTree(it)["callId"].asString() }
        assertEquals(ids[0], ids[1])
        done.get(5, TimeUnit.SECONDS)
        Thread.sleep(200)
        assertEquals(1, runs.get())
        assertEquals(1, completions.size)
    }

    @Test
    fun `async tool works next to a normal tool in the parallel tool loop`() {
        val tool = AsyncTool(blockedImage, asyncer, listener)
        val sender = recordingSender { messages ->
            if (messages.any { it is ToolResultMessage }) text("Looked it up; image on its way.")
            else LlmMessageResponse(
                message = AssistantMessageWithToolCalls(
                    content = " ",
                    toolCalls = listOf(
                        ToolCall("call_1", "render_image", """{"prompt":"cat"}"""),
                        ToolCall("call_2", "lookup", "{}"),
                    ),
                ),
                textContent = "",
            )
        }

        val reply = createObject(sender, listOf(tool, fastLookup), parallel = true, llmTimeout = Duration.ofSeconds(1))

        assertEquals("Looked it up; image on its way.", reply)
        assertFalse(done.isDone, "the call returned while the tool was still blocked")
        assertEquals(2, modelCalls.get())
        val results = historiesSent.last().filterIsInstance<ToolResultMessage>().map { it.content }
        assertTrue(results.any { it.contains("\"found\":true") }, results.toString())
        assertTrue(results.any { it.contains("\"status\":\"pending\"") }, results.toString())
        release.countDown()
        done.get(5, TimeUnit.SECONDS)
        assertEquals(1, runs.get())
    }

    @Test
    fun `model calling again after a background timeout does not start a second run`() {
        val tool = AsyncTool(blockedImage, asyncer, listener, Duration.ofMillis(200))
        val sender = recordingSender { messages ->
            if (messages.any { it is ToolResultMessage }) text("Working on it.") else toolCall("render_image")
        }
        createObject(sender, listOf(tool))
        val timedOut = done.get(5, TimeUnit.SECONDS)
        assertTrue(timedOut.isError && timedOut.content.contains("timed out"), timedOut.content)

        // The user asks again right after the timeout: refused by the failure cooldown (or, without one,
        // because the stopped run has not ended yet), so the tool is not started a second time
        createObject(sender, listOf(tool), messages = listOf(UserMessage("Draw a cat"), AssistantMessage("Working on it."), UserMessage("Try again")))
        val second = historiesSent.last().filterIsInstance<ToolResultMessage>().last().content
        assertTrue(second.contains("FAILED moments ago") || second.contains("still running"), second)
        assertEquals(1, runs.get())
    }

    @Test
    fun `without the decorator the same tool holds the loop past the LLM timeout`() {
        // Baseline for the tests above: the plain tool blocks the attempt
        val sender = recordingSender { messages ->
            if (messages.any { it is ToolResultMessage }) text("done") else toolCall("render_image")
        }
        val started = System.nanoTime()
        createObject(sender, listOf(slowImage), llmTimeout = Duration.ofSeconds(1))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(elapsedMs >= 1_400, "took ${elapsedMs}ms")
        assertEquals(1, runs.get(), "#2335 keeps it to one run, but the caller waited for it")
    }

    private fun recordingSender(answer: (List<Message>) -> LlmMessageResponse) = LlmMessageSender { messages, _ ->
        modelCalls.incrementAndGet()
        historiesSent += messages.toList()
        answer(messages)
    }

    private fun toolCall(name: String, id: String = "call_1", arguments: String = """{"prompt":"cat"}""") =
        LlmMessageResponse(
            message = AssistantMessageWithToolCalls(content = " ", toolCalls = listOf(ToolCall(id, name, arguments))),
            textContent = "",
        )

    private fun text(content: String) = LlmMessageResponse(message = AssistantMessage(content), textContent = content)

    private fun createObject(
        sender: LlmMessageSender,
        tools: List<Tool>,
        messages: List<Message> = listOf(UserMessage("Draw a cat")),
        parallel: Boolean = false,
        llmTimeout: Duration? = null,
    ): String = operations(sender, parallel).createObject(
        messages = messages,
        interaction = LlmInteraction(
            id = InteractionId("async-tool"),
            tools = tools,
            llm = LlmOptions(timeout = llmTimeout),
        ),
        outputClass = String::class.java,
        agentProcess = agentProcess(),
        action = null,
    )

    private fun operations(sender: LlmMessageSender, parallel: Boolean): TestableToolLoopLlmOperations {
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
                ToolLoopConfiguration(
                    type = if (parallel) ToolLoopConfiguration.ToolLoopType.PARALLEL else ToolLoopConfiguration.ToolLoopType.DEFAULT,
                ),
                asyncer,
                AutoCorrectionPolicy(),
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
}
