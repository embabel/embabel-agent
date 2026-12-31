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
package com.embabel.agent.spi.support.springai.streaming

import com.embabel.agent.api.tool.Tool
import com.embabel.agent.core.LlmInvocation
import com.embabel.agent.spi.loop.streaming.LlmInferenceStreamEvent
import com.embabel.agent.spi.loop.streaming.StreamingToolLoop
import com.embabel.chat.AssistantMessageWithToolCalls
import com.embabel.chat.UserMessage
import com.embabel.agent.spi.support.springai.ReasoningGenerationThinkingExtractor
import com.embabel.agent.spi.support.springai.SpringAiNativeUsageReader
import com.embabel.common.ai.model.LlmMetadata
import com.embabel.common.ai.model.NativeUsage
import com.embabel.common.ai.model.PerTokenPricingModel
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.chat.metadata.ChatResponseMetadata
import org.springframework.ai.chat.metadata.DefaultUsage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.ToolCallingChatOptions
import reactor.core.publisher.Flux
import reactor.test.StepVerifier
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Duration
import java.time.Instant

class SpringAiLlmMessageStreamerTest {

    private lateinit var chatModel: ChatModel
    private lateinit var chatOptions: ToolCallingChatOptions
    private val capturedPrompt = slot<Prompt>()

    @BeforeEach
    fun setUp() {
        chatModel = mockk()
        chatOptions = ToolCallingChatOptions.builder().build()
        capturedPrompt.clear()
    }

    @Test
    fun `streams content and emits assembled completion`() {
        every { chatModel.stream(capture(capturedPrompt)) } returns Flux.just(
            ChatResponse(listOf(Generation(AssistantMessage("hello"))))
        )
        val streamer = SpringAiLlmMessageStreamer(chatModel, chatOptions)

        StepVerifier.create(streamer.streamInference(listOf(UserMessage("Hi")), emptyList()))
            .expectNext(LlmInferenceStreamEvent.Content("hello"))
            .assertNext { event ->
                val completion = assertInstanceOf(LlmInferenceStreamEvent.Complete::class.java, event)
                assertEquals("hello", completion.message.content)
            }
            .verifyComplete()
    }

    @Test
    fun `streams Ollama thinking metadata even when text is empty or contains an answer`() {
        fun chunk(thinking: String, text: String) = ChatResponse(
            listOf(Generation(AssistantMessage.builder()
                .content(text)
                .properties(mapOf("thinking" to thinking))
                .build()))
        )
        every { chatModel.stream(any<Prompt>()) } returns Flux.just(
            chunk("checking", ""),
            chunk(" ", ""),
            chunk("now", "answer"),
            chunk("", "!"),
        )
        val streamer = SpringAiLlmMessageStreamer(chatModel, chatOptions)

        StepVerifier.create(streamer.streamInference(listOf(UserMessage("Hi")), emptyList()))
            .expectNext(
                LlmInferenceStreamEvent.NativeThinking("checking"),
                LlmInferenceStreamEvent.NativeThinking(" "),
                LlmInferenceStreamEvent.NativeThinking("now"),
                LlmInferenceStreamEvent.Content("answer"),
                LlmInferenceStreamEvent.Content("!"),
            )
            .assertNext { event ->
                val completion = assertInstanceOf(LlmInferenceStreamEvent.Complete::class.java, event)
                assertEquals("answer!", completion.message.content)
            }
            .verifyComplete()
    }

    @Test
    fun `assigns distinct missing tool IDs and reuses them in the next prompt`() {
        val calls = listOf(
            AssistantMessage.ToolCall(null, "function", "lookup", "{}"),
            AssistantMessage.ToolCall(" ", "function", "lookup", "{}"),
            AssistantMessage.ToolCall("provided", "function", "lookup", "{}"),
        )
        val output = AssistantMessage.builder().content("").toolCalls(calls).build()
        every { chatModel.stream(capture(capturedPrompt)) } returnsMany listOf(
            Flux.just(ChatResponse(listOf(Generation(output)))),
            Flux.just(ChatResponse(listOf(Generation(AssistantMessage("done"))))),
        )
        val tool = Tool.of("lookup", "Lookup") { Tool.Result.text("result") }
        val loop = StreamingToolLoop.create(SpringAiLlmMessageStreamer(chatModel, chatOptions), jacksonObjectMapper())

        StepVerifier.create(loop.execute(listOf(UserMessage("question")), listOf(tool)))
            .expectNext("done")
            .verifyComplete()

        val history = capturedPrompt.captured.getInstructions()
        val ids = history.filterIsInstance<AssistantMessage>().single().toolCalls.map { it.id() }
        assertTrue(ids.all { !it.isNullOrBlank() })
        assertEquals(3, ids.distinct().size)
        assertEquals("provided", ids.last())
        assertEquals(ids, history.filterIsInstance<ToolResponseMessage>().flatMap { it.responses }.map { it.id() })
    }

    @Test
    fun `preserves provider identified native thinking`() {
        val thinking = AssistantMessage.builder()
            .content("native reasoning")
            .properties(mapOf("thinking" to true))
            .build()
        every { chatModel.stream(capture(capturedPrompt)) } returns Flux.just(
            ChatResponse(listOf(Generation(thinking)))
        )
        val streamer = SpringAiLlmMessageStreamer(chatModel, chatOptions)

        StepVerifier.create(streamer.streamInference(listOf(UserMessage("Hi")), emptyList()))
            .expectNext(LlmInferenceStreamEvent.NativeThinking("native reasoning"))
            .assertNext { event ->
                assertInstanceOf(LlmInferenceStreamEvent.Complete::class.java, event)
            }
            .verifyComplete()
    }

    @Test
    fun `streams Anthropic thinking sent in thinkingText metadata`() {
        // Spring AI's AnthropicChatModel sends each thinking delta without text, marked with thinking == true and
        // the thinking in thinkingText. The block's signature follows in a chunk of its own.
        fun thinkingDelta(text: String) = ChatResponse(
            listOf(Generation(AssistantMessage.builder()
                .properties(mapOf("thinking" to true, "thinkingText" to text))
                .build()))
        )
        val signature = AssistantMessage.builder().properties(mapOf("signature" to "c2lnLTE=")).build()
        every { chatModel.stream(any<Prompt>()) } returns Flux.just(
            thinkingDelta("Let me add them. "),
            thinkingDelta("2 + 2 = 4."),
            ChatResponse(listOf(Generation(signature))),
            ChatResponse(listOf(Generation(AssistantMessage("4")))),
        )
        val streamer = SpringAiLlmMessageStreamer(chatModel, chatOptions)

        StepVerifier.create(streamer.streamInference(listOf(UserMessage("What is 2 + 2?")), emptyList()))
            .expectNext(
                LlmInferenceStreamEvent.NativeThinking("Let me add them. "),
                LlmInferenceStreamEvent.NativeThinking("2 + 2 = 4."),
                LlmInferenceStreamEvent.Content("4"),
            )
            .assertNext { event ->
                val completion = assertInstanceOf(LlmInferenceStreamEvent.Complete::class.java, event)
                assertEquals("4", completion.message.content)
            }
            .verifyComplete()
    }

    @Test
    fun `preserves native thinking text through original raw signature`() {
        val thinking = AssistantMessage.builder()
            .content("native reasoning")
            .properties(mapOf("thinking" to true))
            .build()
        every { chatModel.stream(capture(capturedPrompt)) } returns Flux.just(
            ChatResponse(listOf(Generation(thinking)))
        )
        val streamer = SpringAiLlmMessageStreamer(chatModel, chatOptions)

        StepVerifier.create(streamer.stream(listOf(UserMessage("Hi")), emptyList(), emptyList()))
            .expectNext("native reasoning")
            .verifyComplete()
    }

    @Test
    fun `streams thought parts as native thinking and keeps them out of the assembled answer`() {
        // A thought-only chunk, a chunk with the last thought and the start of the answer, and the
        // rest of the answer: the JSON of a structured answer is split across the last two chunks.
        every { chatModel.stream(any<Prompt>()) } returns Flux.just(
            parts(thought("The hottest month? ")),
            parts(thought("July."), answer("{\"name\":\"Ju")),
            parts(answer("ly\",\"temperature\":98}")),
        )
        val streamer = SpringAiLlmMessageStreamer(chatModel, chatOptions, nativeThinkingExtractor = thoughtParts)

        StepVerifier.create(streamer.streamInference(listOf(UserMessage("Hi")), emptyList()))
            .expectNext(
                LlmInferenceStreamEvent.NativeThinking("The hottest month? "),
                LlmInferenceStreamEvent.NativeThinking("July."),
                LlmInferenceStreamEvent.Content("{\"name\":\"Ju"),
                LlmInferenceStreamEvent.Content("ly\",\"temperature\":98}"),
            )
            .assertNext { event ->
                val completion = assertInstanceOf(LlmInferenceStreamEvent.Complete::class.java, event)
                assertEquals("{\"name\":\"July\",\"temperature\":98}", completion.message.content)
            }
            .verifyComplete()
    }

    @Test
    fun `assembles a streamed tool call turn with its signatures, call order and usage but not the thought`() {
        val signature = byteArrayOf(7, 7)
        every { chatModel.stream(any<Prompt>()) } returns Flux.just(
            parts(thought("Look both up. ")),
            ChatResponse(
                listOf(thought("Then compare."), toolCalls(signature, "call-1", "call-2")),
                ChatResponseMetadata.builder().usage(DefaultUsage(100, 20, 120)).build(),
            ),
        )
        val streamer = SpringAiLlmMessageStreamer(chatModel, chatOptions, nativeThinkingExtractor = thoughtParts)

        val events = streamer.streamInference(listOf(UserMessage("Compare 1 and 2")), emptyList())
            .collectList()
            .block()!!

        assertEquals(
            listOf(
                LlmInferenceStreamEvent.NativeThinking("Look both up. "),
                LlmInferenceStreamEvent.NativeThinking("Then compare."),
            ),
            events.dropLast(1),
        )
        val completion = assertInstanceOf(LlmInferenceStreamEvent.Complete::class.java, events.last())
        val message = assertInstanceOf(AssistantMessageWithToolCalls::class.java, completion.message)
        assertEquals("", message.content)
        assertEquals(listOf("call-1", "call-2"), message.toolCalls.map { it.id })
        assertSame(signature, (message.metadata["thoughtSignatures"] as List<*>).single())
        assertEquals(100, completion.usage?.promptTokens)
        assertEquals(20, completion.usage?.completionTokens)
    }

    @Test
    fun `sends streamed tool calls and their signatures back without the thought`() {
        val signature = byteArrayOf(7, 7)
        every { chatModel.stream(capture(capturedPrompt)) } returnsMany listOf(
            Flux.just(parts(thought("Look both up."), toolCalls(signature, "call-1", "call-2"))),
            Flux.just(parts(answer("Both are in stock."))),
        )
        val tool = Tool.of("lookup", "Lookup") { Tool.Result.text("in stock") }
        val loop = StreamingToolLoop.create(
            SpringAiLlmMessageStreamer(chatModel, chatOptions, nativeThinkingExtractor = thoughtParts),
            jacksonObjectMapper(),
        )

        val output = loop.execute(listOf(UserMessage("Compare 1 and 2")), listOf(tool)).collectList().block()!!

        assertEquals("Both are in stock.", output.last())
        val history = capturedPrompt.captured.getInstructions()
        val assistant = history.filterIsInstance<AssistantMessage>().single()
        assertTrue(assistant.text.isNullOrEmpty())
        assertEquals(listOf("call-1", "call-2"), assistant.toolCalls.map { it.id() })
        assertSame(signature, (assistant.metadata["thoughtSignatures"] as List<*>).single())
        assertEquals(
            listOf("call-1", "call-2"),
            history.filterIsInstance<ToolResponseMessage>().flatMap { it.responses }.map { it.id() },
        )
    }

    @Test
    fun `preserves the original raw content streaming signature`() {
        every { chatModel.stream(capture(capturedPrompt)) } returns Flux.just(
            ChatResponse(listOf(Generation(AssistantMessage("hello"))))
        )
        val streamer = SpringAiLlmMessageStreamer(chatModel, chatOptions)

        StepVerifier.create(streamer.stream(listOf(UserMessage("Hi")), emptyList(), emptyList()))
            .expectNext("hello")
            .verifyComplete()
    }

    @Test
    fun `assembles tool calls without executing them`() {
        val call = AssistantMessage.ToolCall("call-1", "function", "lookup", "{\"id\":42}")
        val output = AssistantMessage.builder().content("").toolCalls(listOf(call)).build()
        every { chatModel.stream(capture(capturedPrompt)) } returns Flux.just(
            ChatResponse(listOf(Generation(output)))
        )
        val tool = Tool.of("lookup", "Lookup an item") { Tool.Result.text("should not execute") }
        val streamer = SpringAiLlmMessageStreamer(chatModel, chatOptions)

        StepVerifier.create(streamer.streamInference(listOf(UserMessage("Lookup 42")), listOf(tool)))
            .assertNext { event ->
                val completion = assertInstanceOf(LlmInferenceStreamEvent.Complete::class.java, event)
                val message = assertInstanceOf(AssistantMessageWithToolCalls::class.java, completion.message)
                assertEquals("lookup", message.toolCalls.single().name)
                assertEquals("{\"id\":42}", message.toolCalls.single().arguments)
            }
            .verifyComplete()

        val options = capturedPrompt.captured.options as ToolCallingChatOptions
        assertEquals(listOf("lookup"), options.toolCallbacks.map { it.toolDefinition.name() })
    }

    @Test
    fun `completion keeps cache tokens reported on top of promptTokens`() {
        every { chatModel.stream(any<Prompt>()) } returns Flux.just(
            chunk("hel", DefaultUsage(100, 0, 100, null, 18_000L, 2_000L)),
            chunk("lo", DefaultUsage(100, 50, 150, null, 18_000L, 2_000L)),
        )
        val streamer = SpringAiLlmMessageStreamer(chatModel, chatOptions, promptTokensExcludeCache = true)

        val usage = streamer.streamInference(listOf(UserMessage("Hi")), emptyList())
            .ofType(LlmInferenceStreamEvent.Complete::class.java)
            .blockLast()!!
            .usage!!

        assertEquals(20_100, usage.promptTokens)
        assertEquals(18_000, usage.cacheReadInputTokens)
        assertEquals(2_000, usage.cacheWriteInputTokens)
        val invocation = LlmInvocation(
            llmMetadata = LlmMetadata.create("model", "provider", null, PerTokenPricingModel(2.0, 10.0, 0.2, 2.5)),
            usage = usage,
            timestamp = Instant.now(),
            runningTime = Duration.ZERO,
        )
        assertEquals(0.0093, invocation.cost(), 1e-12)
    }

    @Test
    fun `an empty trailing usage chunk keeps the last billable usage`() {
        // A Gemini stream ends with GoogleGenAiUsage.from(null), which its reader maps to all-zero counts.
        val measured = DefaultUsage(100, 50, 150, "measured")
        val empty = DefaultUsage(0, 0, 0, "empty")
        every { chatModel.stream(any<Prompt>()) } returns Flux.just(chunk("hel", measured), chunk("lo", empty))
        val reader = SpringAiNativeUsageReader { u ->
            if (u.nativeUsage == "measured") NativeUsage(inputTokens = 100, outputTokens = 50) else NativeUsage()
        }
        val streamer = SpringAiLlmMessageStreamer(chatModel, chatOptions, nativeUsageReader = reader)

        val usage = streamer.streamInference(listOf(UserMessage("Hi")), emptyList())
            .ofType(LlmInferenceStreamEvent.Complete::class.java)
            .blockLast()!!
            .usage!!

        assertEquals(NativeUsage(inputTokens = 100, outputTokens = 50), usage.billableUsage)
        val invocation = LlmInvocation(
            llmMetadata = LlmMetadata.create("model", "provider", null, PerTokenPricingModel(2.0, 10.0)),
            usage = usage,
            timestamp = Instant.now(),
            runningTime = Duration.ZERO,
        )
        assertEquals((100 * 2.0 + 50 * 10.0) / 1_000_000, invocation.cost(), 1e-12)
    }

    private fun chunk(text: String, usage: DefaultUsage) = ChatResponse(
        listOf(Generation(AssistantMessage(text))),
        ChatResponseMetadata.builder().usage(usage).build(),
    )

    /**
     * How Google GenAI marks reasoning: it makes a generation of each part of Gemini's response, and a
     * thought part has `isThought` set. The Google GenAI module wires the same check.
     */
    private val thoughtParts = ReasoningGenerationThinkingExtractor { it.metadata["isThought"] == true }

    private fun thought(text: String) = part(text, isThought = true)

    private fun answer(text: String) = part(text, isThought = false)

    private fun part(text: String, isThought: Boolean) = Generation(
        AssistantMessage.builder()
            .content(text)
            .properties(mapOf("isThought" to isThought, "candidateIndex" to 0))
            .build()
    )

    /** The generation Google GenAI makes of a chunk's function calls, with the signature Gemini sent. */
    private fun toolCalls(signature: ByteArray, vararg ids: String) = Generation(
        AssistantMessage.builder()
            .content("")
            .toolCalls(ids.map { AssistantMessage.ToolCall(it, "function", "lookup", "{}") })
            .properties(mapOf("candidateIndex" to 0, "thoughtSignatures" to listOf(signature)))
            .build()
    )

    private fun parts(vararg generations: Generation) = ChatResponse(generations.toList())

    @Test
    fun `propagates model streaming errors`() {
        every { chatModel.stream(any<Prompt>()) } returns Flux.error<ChatResponse>(IllegalStateException("failure"))
        val streamer = SpringAiLlmMessageStreamer(chatModel, chatOptions)

        StepVerifier.create(streamer.streamInference(listOf(UserMessage("Hi")), emptyList()))
            .expectErrorMessage("failure")
            .verify()
    }
}
