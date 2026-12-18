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
package com.embabel.agent.spi.support.springai

import com.embabel.agent.spi.loop.LlmMessageRequest
import com.embabel.agent.spi.loop.NativeStructuredOutputRequest
import com.embabel.agent.spi.loop.StructuredOutputRequest
import com.embabel.common.core.thinking.ThinkingBlock
import com.embabel.common.core.thinking.ThinkingOrigin
import com.embabel.common.core.thinking.ThinkingTagType
import com.embabel.chat.AssistantMessageWithToolCalls
import com.embabel.chat.UserMessage
import com.embabel.common.ai.autoconfig.NativeStructuredOutputCapability
import com.embabel.common.ai.autoconfig.NativeSupport
import com.embabel.common.ai.model.NativeStructuredOutputMode
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.messages.AssistantMessage as SpringAiAssistantMessage
import org.springframework.ai.chat.metadata.ChatResponseMetadata
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.chat.prompt.Prompt

/**
 * Tests for [SpringAiLlmMessageSender].
 */
class SpringAiLlmMessageSenderTest {

    @Nested
    inner class SpringAiNativeStructuredOutputConfigurerTests {

        @Test
        fun `applies configured chat options from structured output configurer`() {
            val originalOptions = testChatOptions()
            val configuredOptions = testChatOptions()
            val capturedPrompt = slot<Prompt>()
            val generation = Generation(SpringAiAssistantMessage("done"))
            val mockMetadata = mockk<ChatResponseMetadata> {
                every { usage } returns null
            }
            val chatResponse = mockk<ChatResponse> {
                every { result } returns generation
                every { results } returns listOf(generation)
                every { metadata } returns mockMetadata
            }
            val chatModel = mockk<ChatModel> {
                every { call(capture(capturedPrompt)) } returns chatResponse
            }
            val structuredOutputRequest = StructuredOutputRequest(
                name = "Answer",
                schema = """{"type":"object","properties":{"answer":{"type":"string"}},"required":["answer"],"additionalProperties":false}""",
            )
            var configurerSawStructuredOutput: StructuredOutputRequest? = null
            var configurerSawNativeSupport: NativeSupport? = null
            val nativeSupport = NativeSupport(
                structuredOutput = NativeStructuredOutputCapability(
                    supported = true,
                    strategy = "response_format",
                )
            )
            val sender = SpringAiLlmMessageSender(
                chatModel = chatModel,
                chatOptions = originalOptions,
                nativeStructuredOutputConfigurer = SpringAiNativeStructuredOutputConfigurer { _, request, support, _ ->
                    configurerSawStructuredOutput = request
                    configurerSawNativeSupport = support
                    configuredOptions
                },
                nativeSupport = nativeSupport,
            )

            sender.call(
                LlmMessageRequest(
                    messages = listOf(UserMessage("Create answer")),
                    tools = emptyList(),
                    nativeStructuredOutputRequest = NativeStructuredOutputRequest(
                        structuredOutputRequest = structuredOutputRequest,
                    ),
                )
            )

            assertThat(configurerSawStructuredOutput).isEqualTo(structuredOutputRequest)
            assertThat(configurerSawNativeSupport).isEqualTo(nativeSupport)
            assertThat(capturedPrompt.captured.options).isSameAs(configuredOptions)
        }

        @Test
        fun `disables native structured output when mode is disabled`() {
            val originalOptions = testChatOptions()
            val configuredOptions = testChatOptions()
            val capturedPrompt = slot<Prompt>()
            val generation = Generation(SpringAiAssistantMessage("done"))
            val mockMetadata = mockk<ChatResponseMetadata> {
                every { usage } returns null
            }
            val chatResponse = mockk<ChatResponse> {
                every { result } returns generation
                every { results } returns listOf(generation)
                every { metadata } returns mockMetadata
            }
            val chatModel = mockk<ChatModel> {
                every { call(capture(capturedPrompt)) } returns chatResponse
            }
            var configurerSawStructuredOutput: StructuredOutputRequest? = null
            val nativeSupport = NativeSupport(
                structuredOutput = NativeStructuredOutputCapability(
                    supported = true,
                    strategy = "response_format",
                )
            )
            val sender = SpringAiLlmMessageSender(
                chatModel = chatModel,
                chatOptions = originalOptions,
                nativeStructuredOutputConfigurer = SpringAiNativeStructuredOutputConfigurer { _, request, _, _ ->
                    configurerSawStructuredOutput = request
                    configuredOptions
                },
                nativeSupport = nativeSupport,
            )

            sender.call(
                LlmMessageRequest(
                    messages = listOf(UserMessage("Create answer")),
                    tools = emptyList(),
                    nativeStructuredOutputRequest = NativeStructuredOutputRequest(
                        structuredOutputRequest = StructuredOutputRequest(
                            name = "Answer",
                            schema = """{"type":"object"}""",
                        ),
                        nativeStructuredOutputMode = NativeStructuredOutputMode.DISABLED,
                    ),
                )
            )

            assertThat(configurerSawStructuredOutput).isNull()
            assertThat(capturedPrompt.captured.options).isSameAs(configuredOptions)
        }

        @Test
        fun `DEFAULT mode disables native structured output when schema is incompatible`() {
            val originalOptions = testChatOptions()
            val capturedPrompt = slot<Prompt>()
            val generation = Generation(SpringAiAssistantMessage("done"))
            val mockMetadata = mockk<ChatResponseMetadata> {
                every { usage } returns null
            }
            val chatResponse = mockk<ChatResponse> {
                every { result } returns generation
                every { results } returns listOf(generation)
                every { metadata } returns mockMetadata
            }
            val chatModel = mockk<ChatModel> {
                every { call(capture(capturedPrompt)) } returns chatResponse
            }
            var configurerSawStructuredOutput: StructuredOutputRequest? = null
            val nativeSupport = NativeSupport(
                structuredOutput = NativeStructuredOutputCapability(
                    supported = true,
                    strategy = "response_format",
                )
            )
            val sender = SpringAiLlmMessageSender(
                chatModel = chatModel,
                chatOptions = originalOptions,
                nativeStructuredOutputConfigurer = SpringAiNativeStructuredOutputConfigurer { options, request, _, _ ->
                    configurerSawStructuredOutput = request
                    if (request == null) options else testChatOptions()
                },
                nativeSupport = nativeSupport,
            )

            sender.call(
                LlmMessageRequest(
                    messages = listOf(UserMessage("Create answer")),
                    tools = emptyList(),
                    nativeStructuredOutputRequest = NativeStructuredOutputRequest(
                        structuredOutputRequest = StructuredOutputRequest(
                            name = "MonthItem",
                            schema = """{"type":"object","properties":{"name":{"type":"string"},"temperature":{"type":"integer"}},"additionalProperties":false}""",
                        ),
                        nativeStructuredOutputMode = NativeStructuredOutputMode.DEFAULT,
                    ),
                )
            )

            assertThat(configurerSawStructuredOutput).isNull()
            assertThat(capturedPrompt.captured.options).isSameAs(originalOptions)
        }

        @Test
        fun `DEFAULT mode disables native structured output when schema has no properties — Map or untyped object`() {
            val originalOptions = testChatOptions()
            val capturedPrompt = slot<Prompt>()
            val generation = Generation(SpringAiAssistantMessage("done"))
            val mockMetadata = mockk<ChatResponseMetadata> { every { usage } returns null }
            val chatResponse = mockk<ChatResponse> {
                every { result } returns generation
                every { results } returns listOf(generation)
                every { metadata } returns mockMetadata
            }
            val chatModel = mockk<ChatModel> { every { call(capture(capturedPrompt)) } returns chatResponse }
            var configurerSawStructuredOutput: StructuredOutputRequest? = null
            val sender = SpringAiLlmMessageSender(
                chatModel = chatModel,
                chatOptions = originalOptions,
                nativeStructuredOutputConfigurer = SpringAiNativeStructuredOutputConfigurer { options, request, _, _ ->
                    configurerSawStructuredOutput = request
                    if (request == null) options else testChatOptions()
                },
                nativeSupport = NativeSupport(
                    structuredOutput = NativeStructuredOutputCapability(supported = true, strategy = "response_format")
                ),
            )

            sender.call(
                LlmMessageRequest(
                    messages = listOf(UserMessage("Create answer")),
                    tools = emptyList(),
                    nativeStructuredOutputRequest = NativeStructuredOutputRequest(
                        structuredOutputRequest = StructuredOutputRequest(
                            name = "Answer",
                            // Closed object without named properties — rejected before configurer
                            schema = """{"type":"object","additionalProperties":false}""",
                        ),
                        nativeStructuredOutputMode = NativeStructuredOutputMode.DEFAULT,
                    ),
                )
            )

            assertThat(configurerSawStructuredOutput).isNull()
            assertThat(capturedPrompt.captured.options).isSameAs(originalOptions)
        }
    }

    /**
     * Tests for Bedrock-specific behavior where multiple generations may be returned.
     *
     * See: https://github.com/embabel/embabel-agent/issues/1350
     *
     * Bedrock can return multiple generations in a single response:
     * - First generation: Empty content, no tool calls
     * - Second generation: Has tool calls
     *
     * The message sender must find the generation with tool calls, not just use the first one.
     */
    @Nested
    inner class BedrockMultipleGenerationsTests {

        @Test
        fun `extracts tool calls from second generation when first is empty`() {
            // Arrange: Bedrock returns 2 generations - first empty, second with tool calls
            val emptyGeneration = Generation(
                SpringAiAssistantMessage("")
            )

            val toolCalls = listOf(
                SpringAiAssistantMessage.ToolCall(
                    "tooluse_ZoD1qN0iQP6ph6t2DzbhdQ",
                    "function",
                    "getThirdPartyKeyData",
                    """{"thirdPartyId": "1"}"""
                )
            )
            val generationWithToolCalls = Generation(
                SpringAiAssistantMessage.builder()
                    .content("")
                    .toolCalls(toolCalls)
                    .build()
            )

            val mockMetadata = mockk<ChatResponseMetadata> {
                every { usage } returns mockk(relaxed = true)
            }
            val chatResponse = mockk<ChatResponse> {
                every { result } returns emptyGeneration // First generation is empty
                every { results } returns listOf(emptyGeneration, generationWithToolCalls)
                every { metadata } returns mockMetadata
            }

            val chatModel = mockk<ChatModel> {
                every { call(any<Prompt>()) } returns chatResponse
            }

            val chatOptions = mockk<ChatOptions> {
                every { model } returns "test-model"
                every { temperature } returns null
                every { maxTokens } returns null
                every { topP } returns null
                every { topK } returns null
                every { frequencyPenalty } returns null
                every { presencePenalty } returns null
                every { stopSequences } returns null
            }

            val sender = SpringAiLlmMessageSender(chatModel, chatOptions)

            // Act
            val response = sender.call(
                messages = listOf(UserMessage("Test")),
                tools = emptyList()
            )

            // Assert: Should find the tool calls from the second generation
            assertThat(response.message).isInstanceOf(AssistantMessageWithToolCalls::class.java)
            val messageWithCalls = response.message as AssistantMessageWithToolCalls
            assertThat(messageWithCalls.toolCalls).hasSize(1)
            assertThat(messageWithCalls.toolCalls[0].name).isEqualTo("getThirdPartyKeyData")
        }

        @Test
        fun `extracts multiple tool calls from second generation`() {
            // Arrange: Bedrock returns multiple tool calls in second generation
            val emptyGeneration = Generation(
                SpringAiAssistantMessage("")
            )

            val toolCalls = listOf(
                SpringAiAssistantMessage.ToolCall(
                    "tooluse_1",
                    "function",
                    "getThirdPartyKeyData",
                    """{"thirdPartyId": "1"}"""
                ),
                SpringAiAssistantMessage.ToolCall(
                    "tooluse_2",
                    "function",
                    "getThirdPartyScopeInformation",
                    """{"thirdPartyId": "1"}"""
                ),
                SpringAiAssistantMessage.ToolCall(
                    "tooluse_3",
                    "function",
                    "getThirdPartyStatusInformation",
                    """{"thirdPartyId": "1"}"""
                )
            )
            val generationWithToolCalls = Generation(
                SpringAiAssistantMessage.builder()
                    .content("")
                    .toolCalls(toolCalls)
                    .build()
            )

            val mockMetadata = mockk<ChatResponseMetadata> {
                every { usage } returns mockk(relaxed = true)
            }
            val chatResponse = mockk<ChatResponse> {
                every { result } returns emptyGeneration
                every { results } returns listOf(emptyGeneration, generationWithToolCalls)
                every { metadata } returns mockMetadata
            }

            val chatModel = mockk<ChatModel> {
                every { call(any<Prompt>()) } returns chatResponse
            }

            val chatOptions = mockk<ChatOptions> {
                every { model } returns "test-model"
                every { temperature } returns null
                every { maxTokens } returns null
                every { topP } returns null
                every { topK } returns null
                every { frequencyPenalty } returns null
                every { presencePenalty } returns null
                every { stopSequences } returns null
            }

            val sender = SpringAiLlmMessageSender(chatModel, chatOptions)

            // Act
            val response = sender.call(
                messages = listOf(UserMessage("Test")),
                tools = emptyList()
            )

            // Assert: Should find all 3 tool calls
            assertThat(response.message).isInstanceOf(AssistantMessageWithToolCalls::class.java)
            val messageWithCalls = response.message as AssistantMessageWithToolCalls
            assertThat(messageWithCalls.toolCalls).hasSize(3)
            assertThat(messageWithCalls.toolCalls.map { it.name }).containsExactly(
                "getThirdPartyKeyData",
                "getThirdPartyScopeInformation",
                "getThirdPartyStatusInformation"
            )
        }

        @Test
        fun `works correctly with single generation containing tool calls`() {
            // Normal case: single generation with tool calls (OpenAI, Anthropic behavior)
            val toolCalls = listOf(
                SpringAiAssistantMessage.ToolCall(
                    "call-1",
                    "function",
                    "get_weather",
                    """{"location": "NYC"}"""
                )
            )
            val generation = Generation(
                SpringAiAssistantMessage.builder()
                    .content("Let me check that for you")
                    .toolCalls(toolCalls)
                    .build()
            )

            val mockMetadata = mockk<ChatResponseMetadata> {
                every { usage } returns mockk(relaxed = true)
            }
            val chatResponse = mockk<ChatResponse> {
                every { result } returns generation
                every { results } returns listOf(generation)
                every { metadata } returns mockMetadata
            }

            val chatModel = mockk<ChatModel> {
                every { call(any<Prompt>()) } returns chatResponse
            }

            val chatOptions = mockk<ChatOptions> {
                every { model } returns "test-model"
                every { temperature } returns null
                every { maxTokens } returns null
                every { topP } returns null
                every { topK } returns null
                every { frequencyPenalty } returns null
                every { presencePenalty } returns null
                every { stopSequences } returns null
            }

            val sender = SpringAiLlmMessageSender(chatModel, chatOptions)

            // Act
            val response = sender.call(
                messages = listOf(UserMessage("What's the weather?")),
                tools = emptyList()
            )

            // Assert
            assertThat(response.message).isInstanceOf(AssistantMessageWithToolCalls::class.java)
            val messageWithCalls = response.message as AssistantMessageWithToolCalls
            assertThat(messageWithCalls.textContent).isEqualTo("Let me check that for you")
            assertThat(messageWithCalls.toolCalls).hasSize(1)
            assertThat(messageWithCalls.toolCalls[0].name).isEqualTo("get_weather")
        }

        @Test
        fun `merges text from first generation with tool calls from second`() {
            // Edge case: text in first generation, tool calls in second
            // Should not lose the text content
            val textOnlyGeneration = Generation(
                SpringAiAssistantMessage.builder()
                    .content("I'll help you with that request.")
                    .build()
            )

            val toolCalls = listOf(
                SpringAiAssistantMessage.ToolCall(
                    "call-1",
                    "function",
                    "search_database",
                    """{"query": "test"}"""
                )
            )
            val toolCallsGeneration = Generation(
                SpringAiAssistantMessage.builder()
                    .content("")
                    .toolCalls(toolCalls)
                    .build()
            )

            val mockMetadata = mockk<ChatResponseMetadata> {
                every { usage } returns mockk(relaxed = true)
            }
            val chatResponse = mockk<ChatResponse> {
                every { result } returns textOnlyGeneration
                every { results } returns listOf(textOnlyGeneration, toolCallsGeneration)
                every { metadata } returns mockMetadata
            }

            val chatModel = mockk<ChatModel> {
                every { call(any<Prompt>()) } returns chatResponse
            }

            val chatOptions = mockk<ChatOptions> {
                every { model } returns "test-model"
                every { temperature } returns null
                every { maxTokens } returns null
                every { topP } returns null
                every { topK } returns null
                every { frequencyPenalty } returns null
                every { presencePenalty } returns null
                every { stopSequences } returns null
            }

            val sender = SpringAiLlmMessageSender(chatModel, chatOptions)

            // Act
            val response = sender.call(
                messages = listOf(UserMessage("Search for something")),
                tools = emptyList()
            )

            // Assert: Should have both text from gen1 AND tool calls from gen2
            assertThat(response.message).isInstanceOf(AssistantMessageWithToolCalls::class.java)
            val messageWithCalls = response.message as AssistantMessageWithToolCalls
            assertThat(messageWithCalls.textContent).isEqualTo("I'll help you with that request.")
            assertThat(messageWithCalls.toolCalls).hasSize(1)
            assertThat(messageWithCalls.toolCalls[0].name).isEqualTo("search_database")
        }

        @Test
        fun `merges tool calls from multiple generations`() {
            // Edge case: tool calls split across multiple generations
            // Should collect all tool calls
            val toolCalls1 = listOf(
                SpringAiAssistantMessage.ToolCall("call-1", "function", "get_weather", """{"location": "NYC"}""")
            )
            val generation1 = Generation(
                SpringAiAssistantMessage.builder()
                    .content("Checking weather...")
                    .toolCalls(toolCalls1)
                    .build()
            )

            val toolCalls2 = listOf(
                SpringAiAssistantMessage.ToolCall("call-2", "function", "get_time", """{"timezone": "EST"}""")
            )
            val generation2 = Generation(
                SpringAiAssistantMessage.builder()
                    .content("And time...")
                    .toolCalls(toolCalls2)
                    .build()
            )

            val mockMetadata = mockk<ChatResponseMetadata> {
                every { usage } returns mockk(relaxed = true)
            }
            val chatResponse = mockk<ChatResponse> {
                every { result } returns generation1
                every { results } returns listOf(generation1, generation2)
                every { metadata } returns mockMetadata
            }

            val chatModel = mockk<ChatModel> {
                every { call(any<Prompt>()) } returns chatResponse
            }

            val chatOptions = mockk<ChatOptions> {
                every { model } returns "test-model"
                every { temperature } returns null
                every { maxTokens } returns null
                every { topP } returns null
                every { topK } returns null
                every { frequencyPenalty } returns null
                every { presencePenalty } returns null
                every { stopSequences } returns null
            }

            val sender = SpringAiLlmMessageSender(chatModel, chatOptions)

            // Act
            val response = sender.call(
                messages = listOf(UserMessage("What's the weather and time?")),
                tools = emptyList()
            )

            // Assert: Should have all tool calls from both generations and merged text
            assertThat(response.message).isInstanceOf(AssistantMessageWithToolCalls::class.java)
            val messageWithCalls = response.message as AssistantMessageWithToolCalls
            assertThat(messageWithCalls.toolCalls).hasSize(2)
            assertThat(messageWithCalls.toolCalls.map { it.name }).containsExactly("get_weather", "get_time")
            assertThat(messageWithCalls.textContent).contains("Checking weather...")
            assertThat(messageWithCalls.textContent).contains("And time...")
        }

        @Test
        fun `merges metadata from multiple generations and preserves thoughtSignatures`() {
            val thoughtSignaturesA = listOf(byteArrayOf(1, 2))
            val thoughtSignaturesB = listOf(byteArrayOf(3, 4))
            val generation1 = Generation(
                SpringAiAssistantMessage.builder()
                    .content("First part")
                    .toolCalls(
                        listOf(
                            SpringAiAssistantMessage.ToolCall(
                                "call-1",
                                "function",
                                "get_weather",
                                """{"location": "NYC"}"""
                            )
                        )
                    )
                    .properties(mapOf("thoughtSignatures" to thoughtSignaturesA, "chunk" to "one"))
                    .build()
            )
            val generation2 = Generation(
                SpringAiAssistantMessage.builder()
                    .content("Second part")
                    .toolCalls(
                        listOf(
                            SpringAiAssistantMessage.ToolCall(
                                "call-2",
                                "function",
                                "get_time",
                                """{"timezone": "EST"}"""
                            )
                        )
                    )
                    .properties(mapOf("thoughtSignatures" to thoughtSignaturesB, "chunk" to "two"))
                    .build()
            )

            val mockMetadata = mockk<ChatResponseMetadata> {
                every { usage } returns null
            }
            val chatResponse = mockk<ChatResponse> {
                every { result } returns generation1
                every { results } returns listOf(generation1, generation2)
                every { metadata } returns mockMetadata
            }
            val chatModel = mockk<ChatModel> {
                every { call(any<Prompt>()) } returns chatResponse
            }
            val chatOptions = mockk<ChatOptions> {
                every { model } returns "test-model"
                every { temperature } returns null
                every { maxTokens } returns null
                every { topP } returns null
                every { topK } returns null
                every { frequencyPenalty } returns null
                every { presencePenalty } returns null
                every { stopSequences } returns null
            }
            val sender = SpringAiLlmMessageSender(chatModel, chatOptions)

            val response = sender.call(
                messages = listOf(UserMessage("What's the weather and time?")),
                tools = emptyList()
            )

            assertThat(response.message).isInstanceOf(AssistantMessageWithToolCalls::class.java)
            val messageWithCalls = response.message as AssistantMessageWithToolCalls
            assertThat(messageWithCalls.metadata).containsEntry("chunk", "two")
            val signatures = messageWithCalls.metadata["thoughtSignatures"] as? List<*>
            assertThat(signatures).isNotNull
            assertThat(signatures).hasSize(1)
            assertThat(signatures!![0]).isInstanceOf(ByteArray::class.java)
            assertThat(signatures[0] as ByteArray).containsExactly(3, 4)
        }
    }

    @Nested
    inner class FallbackOptionsCopyTests {

        @Test
        fun `does not re-add omitted temperature when attaching tools`() {
            // Plain ChatOptions (not ToolCallingChatOptions) forces the fallback builder path.
            val chatOptions = mockk<ChatOptions> {
                every { model } returns "gpt-4.1-mini"
                every { temperature } returns null
                every { maxTokens } returns 100
                every { topP } returns 0.9
                every { topK } returns null
                every { frequencyPenalty } returns null
                every { presencePenalty } returns null
                every { stopSequences } returns null
            }
            val capturedPrompt = slot<Prompt>()
            val generation = Generation(SpringAiAssistantMessage("done"))
            val mockMetadata = mockk<ChatResponseMetadata> {
                every { usage } returns null
            }
            val chatResponse = mockk<ChatResponse> {
                every { result } returns generation
                every { results } returns listOf(generation)
                every { metadata } returns mockMetadata
            }
            val chatModel = mockk<ChatModel> {
                every { call(capture(capturedPrompt)) } returns chatResponse
            }
            val tool = object : com.embabel.agent.api.tool.Tool {
                override val definition = com.embabel.agent.api.tool.Tool.Definition(
                    name = "echo",
                    description = "Echo",
                    inputSchema = com.embabel.agent.api.tool.Tool.InputSchema.empty(),
                )

                override fun call(input: String) =
                    com.embabel.agent.api.tool.Tool.Result.text(input)
            }
            val sender = SpringAiLlmMessageSender(chatModel, chatOptions)

            sender.call(
                messages = listOf(UserMessage("hi")),
                tools = listOf(tool),
            )

            val built = capturedPrompt.captured.options
            assertThat(built).isNotNull
            // Property extract avoids @NullMarked NPE when temperature was intentionally omitted.
            assertThat(built).extracting("temperature").isNull()
            assertThat(built).extracting("topP").isEqualTo(0.9)
            assertThat(built).extracting("maxTokens").isEqualTo(100)
        }
    }

    @Nested
    inner class NativeThinkingExtractorTests {

        private fun minimalChatResponse(): ChatResponse {
            val generation = Generation(SpringAiAssistantMessage("answer"))
            val mockMetadata = mockk<ChatResponseMetadata> { every { usage } returns null }
            return mockk {
                every { result } returns generation
                every { results } returns listOf(generation)
                every { metadata } returns mockMetadata
            }
        }

        @Test
        fun `thinking blocks from extractor appear in LlmMessageResponse`() {
            val block = ThinkingBlock(
                content = "I should consider the context",
                tagType = ThinkingTagType.NO_PREFIX,
                tagValue = "",
                origin = ThinkingOrigin.NATIVE,
            )
            val chatModel = mockk<ChatModel> {
                every { call(any<Prompt>()) } returns minimalChatResponse()
            }
            val sender = SpringAiLlmMessageSender(
                chatModel = chatModel,
                chatOptions = testChatOptions(),
                nativeThinkingExtractor = SpringAiNativeThinkingExtractor { listOf(block) },
            )

            val response = sender.call(
                LlmMessageRequest(messages = listOf(com.embabel.chat.UserMessage("hi")), tools = emptyList()),
            )

            assertThat(response.thinkingBlocks).containsExactly(block)
        }

        @Test
        fun `NOOP extractor leaves thinkingBlocks empty`() {
            val chatModel = mockk<ChatModel> {
                every { call(any<Prompt>()) } returns minimalChatResponse()
            }
            val sender = SpringAiLlmMessageSender(
                chatModel = chatModel,
                chatOptions = testChatOptions(),
            )

            val response = sender.call(
                LlmMessageRequest(messages = listOf(com.embabel.chat.UserMessage("hi")), tools = emptyList()),
            )

            assertThat(response.thinkingBlocks).isEmpty()
        }
    }

    /**
     * Some providers return reasoning as generations of their own. The extractor's
     * [SpringAiNativeThinkingExtractor.isReasoning] decides which those are, for answer selection
     * and for tool-call merging alike (#1813).
     */
    @Nested
    inner class ReasoningGenerationTests {

        private fun output(text: String, vararg metadata: Pair<String, Any>) =
            SpringAiAssistantMessage.builder().content(text).properties(mapOf(*metadata)).build()

        private fun senderReturning(
            vararg outputs: SpringAiAssistantMessage,
            extractor: SpringAiNativeThinkingExtractor = SpringAiNativeThinkingExtractor.NOOP,
        ): SpringAiLlmMessageSender {
            val chatModel = mockk<ChatModel> {
                every { call(any<Prompt>()) } returns ChatResponse(outputs.map { Generation(it) })
            }
            return SpringAiLlmMessageSender(chatModel, testChatOptions(), nativeThinkingExtractor = extractor)
        }

        private val markedReasoning = ReasoningGenerationThinkingExtractor { it.metadata["kind"] == "reasoning" }

        private fun toolCallOutput() = SpringAiAssistantMessage.builder()
            .content("")
            .toolCalls(listOf(SpringAiAssistantMessage.ToolCall("call-1", "function", "get_weather", "{}")))
            .build()

        @Test
        fun `the answer is the first generation that the extractor does not classify as reasoning`() {
            val response = senderReturning(
                output("Let me think about July", "kind" to "reasoning"),
                output("""{"name":"July"}"""),
                extractor = markedReasoning,
            ).call(listOf(UserMessage("hi")), emptyList())

            assertThat(response.textContent).isEqualTo("""{"name":"July"}""")
            assertThat(response.thinkingBlocks.map { it.content }).containsExactly("Let me think about July")
        }

        @Test
        fun `reasoning text stays out of a merged tool-call message`() {
            val response = senderReturning(
                output("Let me think about the weather", "kind" to "reasoning"),
                toolCallOutput(),
                extractor = markedReasoning,
            ).call(listOf(UserMessage("hi")), emptyList())

            assertThat(response.message).isInstanceOf(AssistantMessageWithToolCalls::class.java)
            assertThat(response.textContent).doesNotContain("Let me think")
        }

        @Test
        fun `by default a generation with a signature is reasoning, also in a tool-call turn`() {
            val response = senderReturning(
                output("Let me think about the weather", "signature" to "sig-1"),
                toolCallOutput(),
            ).call(listOf(UserMessage("hi")), emptyList())

            assertThat(response.message).isInstanceOf(AssistantMessageWithToolCalls::class.java)
            assertThat(response.textContent).doesNotContain("Let me think")
        }

        @Test
        fun `a thought followed by a blank answer gives a blank answer, not the thought`() {
            val response = senderReturning(
                output("Let me think about July", "kind" to "reasoning"),
                output(""),
                extractor = markedReasoning,
            ).call(listOf(UserMessage("hi")), emptyList())

            assertThat(response.textContent).isBlank()
            assertThat(response.thinkingBlocks.map { it.content }).containsExactly("Let me think about July")
        }

        @Test
        fun `a response of reasoning only gives a blank answer that keeps the metadata`() {
            val signatures = listOf(byteArrayOf(1, 2))
            val response = senderReturning(
                output("Let me think about July", "kind" to "reasoning", "thoughtSignatures" to signatures),
                extractor = markedReasoning,
            ).call(listOf(UserMessage("hi")), emptyList())

            assertThat(response.textContent).isBlank()
            assertThat(response.thinkingBlocks.map { it.content }).containsExactly("Let me think about July")
            val message = response.message as AssistantMessageWithToolCalls
            assertThat(message.metadata["thoughtSignatures"]).isSameAs(signatures)
        }

        @Test
        fun `a blank answer generation before the JSON answer is skipped`() {
            val response = senderReturning(
                output(""),
                output("""{"name":"July"}"""),
            ).call(listOf(UserMessage("hi")), emptyList())

            assertThat(response.textContent).isEqualTo("""{"name":"July"}""")
        }

        @Test
        fun `answer generations that continue the answer are joined, others are left out`() {
            val sameCandidate = object : ReasoningGenerationThinkingExtractor({ it.metadata["kind"] == "reasoning" }) {
                override fun continuesAnswer(answer: SpringAiAssistantMessage, next: SpringAiAssistantMessage) =
                    answer.metadata["candidate"] == next.metadata["candidate"]
            }
            val response = senderReturning(
                output("Let me think about July", "kind" to "reasoning", "candidate" to 0),
                output("""{"name":""", "candidate" to 0),
                output(""""July"}""", "candidate" to 0),
                output("""{"name":"August"}""", "candidate" to 1),
                extractor = sameCandidate,
            ).call(listOf(UserMessage("hi")), emptyList())

            assertThat(response.textContent).isEqualTo("""{"name":"July"}""")
        }

        @Test
        fun `a response without generations fails`() {
            val chatModel = mockk<ChatModel> {
                every { call(any<Prompt>()) } returns ChatResponse(emptyList())
            }
            val sender = SpringAiLlmMessageSender(chatModel, testChatOptions())

            assertThatThrownBy { sender.call(listOf(UserMessage("hi")), emptyList()) }
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("no generations")
        }
    }

    private fun testChatOptions(): ChatOptions = mockk {
        every { model } returns "test-model"
        every { temperature } returns null
        every { maxTokens } returns null
        every { topP } returns null
        every { topK } returns null
        every { frequencyPenalty } returns null
        every { presencePenalty } returns null
        every { stopSequences } returns null
    }
}
