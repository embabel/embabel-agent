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
package com.embabel.agent.spi.loop

import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.callback.ToolCallInspector
import com.embabel.agent.api.tool.config.ToolLoopConfiguration.ParallelModeProperties
import com.embabel.agent.spi.loop.streaming.DefaultStreamingToolLoop
import com.embabel.agent.spi.loop.streaming.LlmInferenceStreamEvent
import com.embabel.agent.spi.loop.streaming.LlmMessageStreamer
import com.embabel.agent.spi.loop.support.DefaultToolLoop
import com.embabel.agent.spi.loop.support.ParallelToolLoop
import com.embabel.agent.spi.support.ExecutorAsyncer
import com.embabel.chat.AssistantMessageWithToolCalls
import com.embabel.chat.Message
import com.embabel.chat.ToolCall
import com.embabel.chat.UserMessage
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import reactor.core.publisher.Flux
import reactor.test.StepVerifier
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * The tool loops don't run the tool calls of a response that stopped early (#2416).
 */
class StoppedEarlyToolCallsTest {

    private val objectMapper = jacksonObjectMapper()
    private val executor = Executors.newFixedThreadPool(2)
    private val toolRuns = AtomicInteger()
    private val tools = listOf("lookup", "save").map { name ->
        MockTool(name, name) {
            toolRuns.incrementAndGet()
            Tool.Result.text("ok")
        }
    }
    private val toolCalls = listOf(
        ToolCall("call_1", "lookup", """{"id": 1}"""),
        ToolCall("call_2", "save", """{"id": 1, "note": "cut of"""),
    )

    @AfterEach
    fun tearDown() {
        executor.shutdownNow()
    }

    private fun toolCallResponse(finishReason: String?) = LlmMessageResponse(
        message = AssistantMessageWithToolCalls(content = " ", toolCalls = toolCalls),
        textContent = "",
        finishReason = finishReason,
    )

    private fun defaultLoop(vararg responses: LlmMessageResponse) =
        DefaultToolLoop(MockLlmMessageSender(responses.toList()), objectMapper)

    private fun parallelLoop(vararg responses: LlmMessageResponse) = ParallelToolLoop(
        llmMessageSender = MockLlmMessageSender(responses.toList()),
        objectMapper = objectMapper,
        injectionStrategy = ToolInjectionStrategy.NONE,
        maxIterations = 20,
        toolDecorator = null,
        asyncer = ExecutorAsyncer(executor),
        parallelConfig = ParallelModeProperties(
            perToolTimeout = Duration.ofSeconds(5),
            batchTimeout = Duration.ofSeconds(10),
        ),
    )

    private fun ToolLoop.run() = execute(
        initialMessages = listOf(UserMessage("Look up 1 and save a note")),
        initialTools = tools,
        outputParser = { it },
    )

    @ParameterizedTest
    @ValueSource(strings = ["LENGTH", "max_tokens", "MAX_TOKENS", "refusal", "CONTENT_FILTER", "schema_enforcement_failed"])
    fun `DefaultToolLoop runs no tool call of a response that stopped early`(finishReason: String) {
        val e = assertThrows<IncompleteToolCallsException> {
            defaultLoop(toolCallResponse(finishReason)).run()
        }
        assertEquals(finishReason, e.finishReason)
        assertEquals(listOf("lookup", "save"), e.toolCalls)
        assertEquals(0, toolRuns.get())
    }

    @ParameterizedTest
    @ValueSource(strings = ["LENGTH", "refusal"])
    fun `ParallelToolLoop runs no tool call of a response that stopped early`(finishReason: String) {
        assertThrows<IncompleteToolCallsException> {
            parallelLoop(toolCallResponse(finishReason)).run()
        }
        assertEquals(0, toolRuns.get())
    }

    @ParameterizedTest
    @ValueSource(strings = ["TOOL_CALLS", "tool_use", "STOP", "end_turn", ""])
    fun `tool calls still run for other finish reasons`(finishReason: String) {
        val result = defaultLoop(
            toolCallResponse(finishReason),
            MockLlmMessageSender.textResponse("done"),
        ).run()
        assertEquals("done", result.result)
        assertEquals(2, toolRuns.get())
    }

    @Test
    fun `tool calls still run when the sender reports no finish reason`() {
        val result = parallelLoop(toolCallResponse(null), MockLlmMessageSender.textResponse("done")).run()
        assertEquals("done", result.result)
        assertEquals(2, toolRuns.get())
    }

    @Test
    fun `a text answer that stopped early is still returned`() {
        val cutOff = MockLlmMessageSender.textResponse("partial answ").copy(finishReason = "LENGTH")
        assertEquals("partial answ", defaultLoop(cutOff).run().result)
    }

    @Test
    fun `streaming tool loop runs no tool call of a response that stopped early`() {
        val turns = AtomicInteger()
        val streamer = object : LlmMessageStreamer {
            override fun stream(
                messages: List<Message>,
                tools: List<Tool>,
                toolCallInspectors: List<ToolCallInspector>,
            ): Flux<String> = Flux.empty()

            override fun streamInference(messages: List<Message>, tools: List<Tool>): Flux<LlmInferenceStreamEvent> {
                turns.incrementAndGet()
                return Flux.just(
                    LlmInferenceStreamEvent.Content("Saving"),
                    LlmInferenceStreamEvent.Complete(
                        message = AssistantMessageWithToolCalls(content = "Saving", toolCalls = toolCalls),
                        finishReason = "max_tokens",
                    ),
                )
            }
        }

        StepVerifier.create(
            DefaultStreamingToolLoop(streamer, objectMapper)
                .execute(listOf(UserMessage("Look up 1 and save a note")), tools)
        )
            .expectNext("Saving")
            .expectErrorSatisfies { e ->
                assertTrue(e is IncompleteToolCallsException)
                assertEquals("max_tokens", (e as IncompleteToolCallsException).finishReason)
            }
            .verify()
        assertEquals(1, turns.get())
        assertEquals(0, toolRuns.get())
    }

    @Test
    fun `isStoppedEarly ignores case and unknown reasons`() {
        assertTrue(FinishReasons.isStoppedEarly("Max_Tokens"))
        assertFalse(FinishReasons.isStoppedEarly("STOP"))
        assertFalse(FinishReasons.isStoppedEarly(null))
    }
}
