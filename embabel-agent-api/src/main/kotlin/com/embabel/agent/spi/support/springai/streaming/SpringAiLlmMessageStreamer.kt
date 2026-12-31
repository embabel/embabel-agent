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
import com.embabel.agent.api.tool.callback.ToolCallInspector
import com.embabel.agent.spi.loop.streaming.LlmMessageStreamer
import com.embabel.agent.spi.loop.streaming.LlmInferenceStreamEvent
import com.embabel.agent.spi.support.springai.SpringAiLlmMessageSender
import com.embabel.agent.spi.support.springai.toSpringAiMessage
import com.embabel.agent.spi.support.springai.toEmbabelMessage
import com.embabel.agent.spi.support.springai.SpringAiNativeThinkingExtractor
import com.embabel.agent.spi.support.springai.SpringAiNativeUsageReader
import com.embabel.common.ai.model.NativeUsage
import com.embabel.agent.spi.support.springai.toEmbabelUsage
import com.embabel.agent.spi.support.springai.toSpringToolCallbacks
import com.embabel.agent.spi.support.springai.ToolResponseContentAdapter
import com.embabel.chat.Message
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.metadata.DefaultUsage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.model.MessageAggregator
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.chat.prompt.Prompt
import reactor.core.publisher.Flux
import java.lang.ref.Reference
import reactor.core.publisher.Sinks

/**
 * Spring AI implementation of [LlmMessageStreamer].
 *
 * Streams one inference directly through Spring AI's [ChatModel]. Calling the model
 * directly advertises tools without installing `ToolCallingAdvisor`, leaving execution
 * and continuation to Embabel's streaming tool loop. Consequently, tool-call inspectors
 * are invoked by [com.embabel.agent.spi.loop.streaming.DefaultStreamingToolLoop], around
 * the actual tool execution, rather than by this single-inference adapter.
 *
 * @param chatModel The Spring AI model for streaming
 * @param chatOptions Options for the LLM call (temperature, model, etc.)
 * @param nativeThinkingExtractor Tells the provider's reasoning generations apart, as it does for
 *        [SpringAiLlmMessageSender]
 * @see SpringAiLlmMessageSender for non-streaming equivalent
 */
internal class SpringAiLlmMessageStreamer(
    private val chatModel: ChatModel,
    private val chatOptions: ChatOptions,
    private val toolResponseContentAdapter: ToolResponseContentAdapter = ToolResponseContentAdapter.PASSTHROUGH,
    private val promptTokensExcludeCache: Boolean = false,
    private val nativeUsageReader: SpringAiNativeUsageReader = SpringAiNativeUsageReader.NONE,
    private val nativeThinkingExtractor: SpringAiNativeThinkingExtractor = SpringAiNativeThinkingExtractor.NOOP,
) : LlmMessageStreamer {

    override fun stream(
        messages: List<Message>,
        tools: List<Tool>,
        toolCallInspectors: List<ToolCallInspector>,
    ): Flux<String> = streamInference(messages, tools)
        .handle { event, sink ->
            when (event) {
                is LlmInferenceStreamEvent.Content -> sink.next(event.text)
                is LlmInferenceStreamEvent.NativeThinking -> sink.next(event.text)
                is LlmInferenceStreamEvent.Complete -> Unit
            }
        }

    override fun streamInference(
        messages: List<Message>,
        tools: List<Tool>,
    ): Flux<LlmInferenceStreamEvent> = Flux.defer {
        val springAiMessages = messages
            .map { it.toSpringAiMessage(toolResponseContentAdapter) }
        val toolCallbacks = tools.toSpringToolCallbacks()
        val effectiveOptions = if (chatOptions is org.springframework.ai.model.tool.ToolCallingChatOptions) {
            chatOptions.mutate()
                .toolCallbacks(toolCallbacks)
                .build()
        } else {
            chatOptions
        }
        val prompt = Prompt(springAiMessages, effectiveOptions)
        // Bridges MessageAggregator's terminal callback back into the reactive sequence.
        // It emits one assembled response for this inference turn, after its partial
        // content/tool fragments and before Embabel executes any requested tools.
        val aggregate = Sinks.one<ChatResponse>()
        // MessageAggregator rebuilds usage without cache counts; keep the last positive
        // values, as it does for prompt and completion tokens.
        // Only counts the provider adapter puts on a ChatResponse arrive here: Spring AI 2.0.1's
        // AnthropicChatModel reads cache counts from message_delta alone (cumulative per Anthropic's
        // schema), so a stream that sends them only in message_start loses them before this point.
        var cacheRead: Long? = null
        var cacheWrite: Long? = null
        var nativeUsage: NativeUsage? = null

        // Spring providers may split a tool-call ID, name, and JSON arguments across
        // multiple ChatResponse chunks. MessageAggregator leaves those chunks in the
        // returned Flux (so content stays live) and invokes this callback once with the
        // assembled assistant response. The aggregate becomes the terminal SPI event;
        // this adapter deliberately performs no tool execution.
        chatModel.stream(prompt).publish { responses ->
            // A chunk can hold several generations: Google GenAI makes one of each part of Gemini's
            // response, so a thought and the start of the answer can arrive together. Read them all.
            val content = responses
                .flatMapIterable { response -> response.results.flatMap { inferenceEvents(it.output) } }
            val completion = MessageAggregator()
                .aggregate(
                    responses
                        .doOnNext { response ->
                            response.metadata?.usage?.let { usage ->
                                usage.cacheReadInputTokens?.takeIf { it > 0 }?.let { cacheRead = it }
                                usage.cacheWriteInputTokens?.takeIf { it > 0 }?.let { cacheWrite = it }
                                // The aggregate drops provider usage, so read it from the chunk that carries it.
                                // An all-zero record (e.g. Gemini's trailing chunk) is no measurement; keep the last one.
                                nativeUsageReader.read(usage)?.takeUnless { it == NativeUsage() }?.let { nativeUsage = it }
                            }
                        }
                        .map(::withoutReasoning),
                    aggregate::tryEmitValue,
                )
                .then(aggregate.asMono())
                .map<LlmInferenceStreamEvent> { response ->
                    val output = response.result?.output
                        ?: throw IllegalStateException("Streaming response contained no assistant output")
                    LlmInferenceStreamEvent.Complete(
                        message = output.toEmbabelMessage(),
                        usage = response.metadata?.usage?.let { usage ->
                            DefaultUsage(
                                usage.promptTokens,
                                usage.completionTokens,
                                usage.totalTokens,
                                usage.nativeUsage,
                                cacheRead,
                                cacheWrite,
                            ).toEmbabelUsage(promptTokensExcludeCache, SpringAiNativeUsageReader {
                                nativeUsage ?: nativeUsageReader.readStreamAggregate(it, promptTokensExcludeCache)
                            })
                        },
                    )
                }

            Flux.mergeSequential(content, completion)
        }.doFinally {
            // Keep the model reachable until the stream terminates so cleanup cannot close its clients mid-stream.
            Reference.reachabilityFence(chatModel)
        }
    }

    /**
     * The events of one generation of a streamed chunk. Ollama supplies a separate reasoning delta.
     * Spring AI's Anthropic model marks a thinking delta with `thinking == true` and sends its text
     * in `thinkingText`, leaving the generation's text empty; text marked with `thinking == true` is
     * reasoning too. A provider that sends its reasoning as generations of their own, such as
     * Google GenAI, is recognised by [nativeThinkingExtractor].
     */
    private fun inferenceEvents(output: AssistantMessage): List<LlmInferenceStreamEvent> {
        val thinking = output.metadata["thinking"]
        return buildList {
            if (thinking is String && thinking.isNotEmpty()) {
                add(LlmInferenceStreamEvent.NativeThinking(thinking))
            }
            // AnthropicChatModel.THINKING_TEXT_METADATA_KEY, which this module can't reference.
            val thinkingText = output.metadata["thinkingText"]
            if (thinking == true && thinkingText is String && thinkingText.isNotEmpty()) {
                add(LlmInferenceStreamEvent.NativeThinking(thinkingText))
            }
            val text = output.text
            if (!text.isNullOrEmpty()) {
                add(
                    if (thinking == true || nativeThinkingExtractor.isReasoningGeneration(output)) {
                        LlmInferenceStreamEvent.NativeThinking(text)
                    } else {
                        LlmInferenceStreamEvent.Content(text)
                    }
                )
            }
        }
    }

    /**
     * [MessageAggregator] reads only the first generation of each chunk. When a chunk has more than
     * one, or its only generation is reasoning, this hands the aggregator one generation with what
     * the chunk adds to the assembled message: the text of the generations that are not reasoning,
     * every tool call in order, and the metadata of every generation, so provider state such as
     * Gemini's thoughtSignatures reaches the next request. Reasoning text was already emitted as
     * [LlmInferenceStreamEvent.NativeThinking], and stays out of the message, as it does in
     * [SpringAiLlmMessageSender]. Any other chunk is passed on unchanged.
     */
    private fun withoutReasoning(response: ChatResponse): ChatResponse {
        val outputs = response.results.map { it.output }
        if (outputs.isEmpty() || (outputs.size == 1 && !nativeThinkingExtractor.isReasoningGeneration(outputs[0]))) {
            return response
        }
        val merged = AssistantMessage.builder()
            .content(
                outputs
                    .filterNot { nativeThinkingExtractor.isReasoningGeneration(it) }
                    .mapNotNull { it.text }
                    .joinToString("")
            )
            .toolCalls(outputs.flatMap { it.toolCalls ?: emptyList() })
            .properties(outputs.mapNotNull { it.metadata }.fold(emptyMap()) { acc, metadata -> acc + metadata })
            .build()
        return ChatResponse(listOf(Generation(merged, response.results.first().metadata)), response.metadata)
    }
}
