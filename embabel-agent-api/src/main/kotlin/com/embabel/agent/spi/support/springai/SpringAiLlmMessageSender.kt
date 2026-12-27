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

import com.embabel.agent.api.tool.Tool
import com.embabel.agent.spi.loop.FinishReasons
import com.embabel.agent.spi.loop.LlmMessageRequest
import com.embabel.agent.spi.loop.LlmMessageResponse
import com.embabel.agent.spi.loop.LlmMessageSender
import com.embabel.agent.spi.loop.RequestAwareLlmMessageSender
import com.embabel.agent.spi.loop.StructuredOutputRequest
import com.embabel.chat.Message
import com.embabel.common.ai.autoconfig.NativeSupport
import com.embabel.common.ai.model.LlmMetadata
import com.embabel.common.util.loggerFor
import com.embabel.agent.spi.support.nativeoutput.shouldUseNativeStructuredOutput
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.ToolCallingChatOptions
import org.springframework.ai.tool.ToolCallback
import java.lang.ref.Reference

/**
 * Spring AI implementation of [LlmMessageSender].
 *
 * Makes a single LLM inference call using Spring AI's ChatModel.
 * Does NOT execute tools - just returns the response including any tool call requests.
 * Tool execution is handled by [com.embabel.agent.spi.loop.ToolLoop].
 *
 * @param chatModel The Spring AI ChatModel to use for LLM calls
 * @param chatOptions Options for the LLM call (temperature, etc.)
 * @param toolResponseContentAdapter Adapts tool response content for provider-specific
 *        format requirements (e.g., JSON wrapping for Google GenAI)
 */
internal class SpringAiLlmMessageSender(
    private val chatModel: ChatModel,
    private val chatOptions: ChatOptions,
    private val toolResponseContentAdapter: ToolResponseContentAdapter = ToolResponseContentAdapter.PASSTHROUGH,
    private val nativeStructuredOutputConfigurer: SpringAiNativeStructuredOutputConfigurer =
        SpringAiNativeStructuredOutputConfigurer.NOOP,
    private val nativeThinkingExtractor: SpringAiNativeThinkingExtractor =
        SpringAiNativeThinkingExtractor.NOOP,
    private val nativeSupport: NativeSupport? = null,
    private val llmMetadata: LlmMetadata? = null,
    private val promptTokensExcludeCache: Boolean = false,
    private val nativeUsageReader: SpringAiNativeUsageReader = SpringAiNativeUsageReader.NONE,
) : RequestAwareLlmMessageSender {

    private val logger = loggerFor<SpringAiLlmMessageSender>()

    private val answerSelector = SpringAiAnswerSelector(nativeThinkingExtractor)

    override fun call(
        messages: List<Message>,
        tools: List<Tool>,
    ): LlmMessageResponse = call(
        LlmMessageRequest(
            messages = messages,
            tools = tools,
        )
    )

    override fun call(request: LlmMessageRequest): LlmMessageResponse {
        // Convert Embabel messages to Spring AI messages, applying provider-specific
        // tool response formatting (e.g., JSON wrapping for Google GenAI)
        val springAiMessages = request.messages
            .map { it.toSpringAiMessage(toolResponseContentAdapter) }
            .mergeConsecutiveToolResponses()

        // Convert Embabel tools to Spring AI tool callbacks using existing adapter
        val toolCallbacks = request.tools.toSpringToolCallbacks()

        // Build prompt with tool definitions (but NOT tool execution)
        val effectiveStructuredOutput = if (nativeSupport.shouldUseNativeStructuredOutput(request)) {
            logger.debug("Native structured output enabled for this call")
            request.nativeStructuredOutputRequest?.structuredOutputRequest
        } else {
            logger.debug("Native structured output disabled for this call; using fallback path")
            null
        }

        val prompt = Prompt(
            springAiMessages,
            buildChatOptions(effectiveStructuredOutput, toolCallbacks),
        )

        // Call LLM - returns response which may include tool call requests
        val response: ChatResponse = try {
            chatModel.call(prompt)
        } finally {
            Reference.reachabilityFence(chatModel)
        }

        logger.debug("Prompt: {}\nResponse: {}", prompt, response)

        // The answer [A] and the reasoning [B] can come in separate generations:
        // SpringAiAnswerSelector picks the answer, and the extractor reads the reasoning.
        val assistantMessage = answerSelector.select(response)        // [A] answer generation
        val embabelMessage = assistantMessage.toEmbabelMessage()

        val usage = response.metadata?.usage?.toEmbabelUsage(promptTokensExcludeCache, nativeUsageReader)

        val thinkingBlocks = nativeThinkingExtractor.extract(response) // [B] reasoning generation

        return LlmMessageResponse(
            message = embabelMessage,
            textContent = assistantMessage.text ?: "",
            usage = usage,
            thinkingBlocks = thinkingBlocks,
            finishReason = finishReason(response),
        )
    }

    /**
     * The finish reason of [response]. Generations can differ (Bedrock may put tool calls in a
     * later one), so a reason that means the response stopped early wins.
     */
    private fun finishReason(response: ChatResponse): String? {
        val reasons = response.results.mapNotNull { it.metadata?.finishReason?.takeIf(String::isNotBlank) }
        return reasons.firstOrNull { FinishReasons.isStoppedEarly(it) } ?: reasons.firstOrNull()
    }

    /**
     * Build ChatOptions with tool definitions.
     * Tools are passed to the LLM so it knows what's available,
     * but we don't use Spring AI's automatic tool execution.
     *
     * This method preserves provider-specific options (like Anthropic's cache settings)
     * by using the provider's copy() method when the options already implement ToolCallingChatOptions.
     */
    private fun buildChatOptions(
        structuredOutput: StructuredOutputRequest?,
        toolCallbacks: List<ToolCallback>,
    ): ChatOptions {
        val optionsWithTools = buildChatOptionsWithTools(toolCallbacks)
        return nativeStructuredOutputConfigurer.configure(
            options = optionsWithTools,
            structuredOutput = structuredOutput,
            nativeSupport = nativeSupport,
            llm = llmMetadata,
        )
    }

    private fun buildChatOptionsWithTools(toolCallbacks: List<ToolCallback>): ChatOptions {
        if (toolCallbacks.isEmpty()) {
            return chatOptions
        }

        // If chatOptions already implements ToolCallingChatOptions (e.g., AnthropicChatOptions,
        // OpenAiChatOptions, etc.), use its copy() method to preserve all provider-specific settings
        if (chatOptions is ToolCallingChatOptions) {
            // Spring AI 2.0 GA: toolCallbacks are read-only on ToolCallingChatOptions, so use
            // mutate() to derive a new instance, preserving the provider-specific subtype (e.g.
            // Anthropic cache settings) while attaching our tool callbacks. The per-request
            // internalToolExecutionEnabled flag was removed in 2.0.0; disabling Spring AI's
            // automatic tool execution is now configured on the ChatModel (ToolCallingManager /
            // ToolExecutionEligibilityPredicate) so embabel's DefaultToolLoop stays in control.
            return chatOptions.mutate()
                .toolCallbacks(toolCallbacks)
                .build()
        }

        // Fallback: create generic ToolCallingChatOptions.
        // Only copy parameters that are present so we never re-introduce values the
        // options converter intentionally omitted (e.g. temperature on restricted models).
        // We handle tools ourselves in DefaultToolLoop. Spring AI 2.0 GA removed the per-request
        // internalToolExecutionEnabled flag; internal execution is disabled on the ChatModel.
        val builder = ToolCallingChatOptions.builder()
        // Spring AI ChatOptions.model is nullable (String?). Only copy when non-null so we
        // never force "" or invent a model id the converter intentionally left unset.
        chatOptions.model?.let { builder.model(it) }
        chatOptions.temperature?.let { builder.temperature(it) }
        chatOptions.maxTokens?.let { builder.maxTokens(it) }
        chatOptions.topP?.let { builder.topP(it) }
        chatOptions.topK?.let { builder.topK(it) }
        chatOptions.frequencyPenalty?.let { builder.frequencyPenalty(it) }
        chatOptions.presencePenalty?.let { builder.presencePenalty(it) }
        chatOptions.stopSequences?.let { builder.stopSequences(it) }
        return builder.toolCallbacks(toolCallbacks).build()
    }
}
