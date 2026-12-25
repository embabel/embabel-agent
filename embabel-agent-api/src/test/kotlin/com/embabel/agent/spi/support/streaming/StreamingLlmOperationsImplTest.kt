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
package com.embabel.agent.spi.support.streaming

import com.embabel.agent.api.common.InteractionId
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.config.ToolLoopConfiguration
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.support.LlmInteraction
import com.embabel.agent.spi.LlmService
import com.embabel.agent.spi.ToolDecorator
import com.embabel.agent.spi.loop.streaming.LlmInferenceStreamEvent
import com.embabel.agent.spi.loop.streaming.LlmMessageStreamer
import com.embabel.chat.AssistantMessage
import com.embabel.chat.AssistantMessageWithToolCalls
import com.embabel.chat.ToolCall
import com.embabel.chat.UserMessage
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.Thinking
import com.embabel.common.core.streaming.StreamingEvent
import com.embabel.common.core.streaming.ThinkingState
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import reactor.core.publisher.Flux
import reactor.test.StepVerifier
import tools.jackson.module.kotlin.jacksonObjectMapper

class StreamingLlmOperationsImplTest {

    @Test
    fun `emits provider native thinking through structured stream`() {
        val reasoning = "example\n{\"name\":\"draft\"}\nend"
        val streamer = object : LlmMessageStreamer {
            override fun stream(
                messages: List<com.embabel.chat.Message>,
                tools: List<com.embabel.agent.api.tool.Tool>,
                toolCallInspectors: List<com.embabel.agent.api.tool.callback.ToolCallInspector>,
            ): Flux<String> = Flux.empty()

            override fun streamInference(
                messages: List<com.embabel.chat.Message>,
                tools: List<com.embabel.agent.api.tool.Tool>,
            ): Flux<LlmInferenceStreamEvent> = Flux.just(
                LlmInferenceStreamEvent.Content("{\"name\":\"first\"}"),
                LlmInferenceStreamEvent.NativeThinking("check "),
                LlmInferenceStreamEvent.NativeThinking(" "),
                LlmInferenceStreamEvent.NativeThinking("this"),
                LlmInferenceStreamEvent.Content("<think>ordinary</think>\n"),
                LlmInferenceStreamEvent.NativeThinking(reasoning),
                LlmInferenceStreamEvent.Content("{\"name\":\"result\"}\n"),
                LlmInferenceStreamEvent.Complete(AssistantMessage("result")),
            )
        }
        val llmService = mockk<LlmService<*>>()
        every { llmService.promptContributors } returns emptyList()
        val operations = StreamingLlmOperationsImpl(
            messageStreamer = streamer,
            objectMapper = jacksonObjectMapper(),
            llmService = llmService,
            toolDecorator = mockk<ToolDecorator>(relaxed = true),
            schemaGeneratorCustomizer = {},
            defaultMaxToolIterations = ToolLoopConfiguration.DEFAULT_MAX_ITERATIONS,
        )
        val interaction = LlmInteraction(
            id = InteractionId("native-thinking-stream"),
            llm = LlmOptions().withThinking(Thinking.withTokenBudget(100)),
        )

        StepVerifier.create(
            operations.createObjectStreamWithThinking(
                messages = listOf(UserMessage("question")),
                interaction = interaction,
                outputClass = ResultItem::class.java,
                agentProcess = mockk<AgentProcess>(relaxed = true),
                action = null,
            )
        )
            .expectNextMatches { it.getObject()?.name == "first" }
            .expectNext(StreamingEvent.Thinking("check ", ThinkingState.START))
            .expectNext(StreamingEvent.Thinking(" ", ThinkingState.CONTINUATION))
            .expectNext(StreamingEvent.Thinking("this", ThinkingState.END))
            .expectNext(StreamingEvent.Thinking("ordinary", ThinkingState.BOTH))
            .expectNext(StreamingEvent.Thinking(reasoning, ThinkingState.BOTH))
            .expectNextMatches { it.getObject()?.name == "result" }
            .verifyComplete()
    }

    @Test
    fun `delivers native fragments before each tool and flushes the final fragment`() {
        val order = mutableListOf<String>()
        val lookup = Tool.of("lookup", "Lookup") {
            order += "tool"
            Tool.Result.text("done")
        }
        val streamer = mockk<LlmMessageStreamer>()
        var turn = 0
        every { streamer.streamInference(any(), any()) } answers {
            turn++
            val message = if (turn <= 2) {
                AssistantMessageWithToolCalls("", listOf(ToolCall("call-$turn", "lookup", "{}")))
            } else {
                AssistantMessage("done")
            }
            Flux.just<LlmInferenceStreamEvent>(
                LlmInferenceStreamEvent.NativeThinking("turn $turn\n"),
                LlmInferenceStreamEvent.Complete(message),
            )
        }
        val events = operations(streamer).doTransformObjectStreamWithThinking(
            listOf(UserMessage("question")),
            LlmInteraction(InteractionId("tools"), tools = listOf(lookup)),
            ResultItem::class.java, null, null, null,
        )

        StepVerifier.create(events.doOnNext { order += it.getThinking()!! })
            .expectNextCount(3)
            .verifyComplete()
        assertEquals(listOf("turn 1\n", "tool", "turn 2\n", "tool", "turn 3\n"), order)
    }

    @Test
    fun `raw stream preserves a native newline without adding a separator before the next turn`() {
        val lookup = Tool.of("lookup", "Lookup") { Tool.Result.text("done") }
        val streamer = mockk<LlmMessageStreamer>()
        every { streamer.streamInference(any(), any()) } returnsMany listOf(
            Flux.just<LlmInferenceStreamEvent>(
                LlmInferenceStreamEvent.NativeThinking("checking\n"),
                LlmInferenceStreamEvent.Complete(
                    AssistantMessageWithToolCalls("", listOf(ToolCall("call-1", "lookup", "{}")))
                ),
            ),
            Flux.just<LlmInferenceStreamEvent>(
                LlmInferenceStreamEvent.Content("answer"),
                LlmInferenceStreamEvent.Complete(AssistantMessage("answer")),
            ),
        )

        val stream = operations(streamer).generateStream(
            messages = listOf(UserMessage("question")),
            interaction = LlmInteraction(InteractionId("tools"), tools = listOf(lookup)),
            agentProcess = mockk<AgentProcess>(relaxed = true),
            action = null,
        )

        StepVerifier.create(stream)
            .expectNext("checking\n", "answer")
            .verifyComplete()
    }

    private fun operations(streamer: LlmMessageStreamer): StreamingLlmOperationsImpl {
        val service = mockk<LlmService<*>>()
        every { service.promptContributors } returns emptyList()
        val decorator = ToolDecorator { tool, _, _, _ -> tool }
        return StreamingLlmOperationsImpl(
            streamer, jacksonObjectMapper(), service, decorator,
            schemaGeneratorCustomizer = {},
            defaultMaxToolIterations = ToolLoopConfiguration.DEFAULT_MAX_ITERATIONS,
        )
    }

    data class ResultItem(
        val name: String,
    )
}
