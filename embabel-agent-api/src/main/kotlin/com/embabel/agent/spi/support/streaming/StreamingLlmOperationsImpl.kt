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

import com.embabel.agent.api.event.LlmInvocationEvent
import com.embabel.agent.api.event.LlmRequestEvent
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.ToolCallContext
import com.embabel.agent.api.tool.callback.ToolCallInspector
import com.embabel.agent.core.Action
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.LlmInvocation
import com.embabel.agent.core.support.LlmInteraction
import com.embabel.agent.spi.LlmService
import com.embabel.agent.spi.ToolDecorator
import com.embabel.agent.spi.loop.streaming.DefaultStreamingToolLoop
import com.embabel.agent.spi.loop.streaming.LlmInferenceStreamEvent
import com.embabel.agent.spi.loop.streaming.LlmMessageStreamer
import com.embabel.agent.spi.loop.AutoCorrectionPolicy
import com.embabel.agent.spi.loop.ChainedToolInjectionStrategy
import com.embabel.agent.spi.loop.ToolInjectionStrategy
import com.embabel.agent.core.internal.streaming.StreamingLlmOperations
import com.embabel.agent.spi.support.PROMPT_ELEMENT_SEPARATOR
import com.embabel.agent.spi.support.ToolResolutionHelper
import com.embabel.agent.spi.support.buildConsolidatedPromptMessages
import com.embabel.agent.spi.support.buildPromptContributionsString
import com.embabel.agent.spi.support.guardrails.validateUserInput
import com.embabel.chat.Message
import com.embabel.chat.UserMessage
import com.embabel.common.ai.converters.SchemaGeneratorCustomizer
import com.embabel.common.ai.converters.streaming.StreamingJacksonOutputConverter
import com.embabel.common.core.streaming.StreamingEvent
import com.embabel.common.core.streaming.ThinkingState
import tools.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import reactor.core.publisher.Flux

import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * Vendor-neutral implementation of [StreamingLlmOperations].
 *
 * This class provides streaming LLM operations without depending on any specific
 * LLM framework (Spring AI, LangChain4j, etc.). It delegates raw streaming to
 * [LlmMessageStreamer] and handles:
 * - Line buffering from raw chunks
 * - JSONL parsing to typed objects
 * - Thinking content extraction
 *
 * @param messageStreamer The streamer for raw LLM content
 * @param objectMapper ObjectMapper for JSON parsing
 * @param llmService The LLM service for prompt contributions
 * @param toolDecorator Decorator to make tools platform-aware
 * @param schemaGeneratorCustomizer Configures the JSON schema generator, as for non-streaming calls
 * @param defaultMaxToolIterations Iteration cap for an interaction that sets none of its own
 */
internal class StreamingLlmOperationsImpl(
    private val messageStreamer: LlmMessageStreamer,
    private val objectMapper: ObjectMapper,
    private val llmService: LlmService<*>,
    private val toolDecorator: ToolDecorator,
    private val schemaGeneratorCustomizer: SchemaGeneratorCustomizer,
    private val defaultMaxToolIterations: Int,
) : StreamingLlmOperations {

    private val logger = LoggerFactory.getLogger(StreamingLlmOperationsImpl::class.java)

    // ========================================
    // Public API methods
    // ========================================

    override fun generateStream(
        messages: List<Message>,
        interaction: LlmInteraction,
        agentProcess: AgentProcess,
        action: Action?,
    ): Flux<String> {
        return doTransformStream(messages, interaction, null, agentProcess, action)
    }

    override fun <O> createObjectStream(
        messages: List<Message>,
        interaction: LlmInteraction,
        outputClass: Class<O>,
        agentProcess: AgentProcess,
        action: Action?,
    ): Flux<O> {
        return doTransformObjectStream(messages, interaction, outputClass, null, agentProcess, action)
    }

    override fun <O> createObjectStreamIfPossible(
        messages: List<Message>,
        interaction: LlmInteraction,
        outputClass: Class<O>,
        agentProcess: AgentProcess,
        action: Action?,
    ): Flux<Result<O>> {
        return createObjectStream(messages, interaction, outputClass, agentProcess, action)
            .map { Result.success(it) }
            .onErrorResume { throwable ->
                Flux.just(Result.failure(throwable))
            }
    }

    override fun <O> createObjectStreamWithThinking(
        messages: List<Message>,
        interaction: LlmInteraction,
        outputClass: Class<O>,
        agentProcess: AgentProcess,
        action: Action?,
    ): Flux<StreamingEvent<O>> {
        return doTransformObjectStreamWithThinking(messages, interaction, outputClass, null, agentProcess, action)
    }

    // ========================================
    // Low-level transform methods
    // ========================================

    override fun doTransformStream(
        messages: List<Message>,
        interaction: LlmInteraction,
        llmRequestEvent: LlmRequestEvent<String>?,
        agentProcess: AgentProcess?,
        action: Action?,
    ): Flux<String> {
        // Build prompt contributions
        val promptContributions = buildPromptContributions(interaction)

        // Guardrails: Pre-validation of user input
        val userMessages = messages.filterIsInstance<UserMessage>()
        validateUserInput(userMessages, interaction, llmRequestEvent?.agentProcess?.blackboard)

        // Resolve and decorate tools
        val tools = resolveTools(interaction, agentProcess, action)

        // Build messages with contributions
        val messagesWithContributions = buildMessagesWithContributions(messages, promptContributions)

        // Stream raw chunks from LLM
        return streamWithToolLoop(messagesWithContributions, tools, interaction, agentProcess, action)
    }

    override fun <O> doTransformObjectStream(
        messages: List<Message>,
        interaction: LlmInteraction,
        outputClass: Class<O>,
        llmRequestEvent: LlmRequestEvent<O>?,
        agentProcess: AgentProcess?,
        action: Action?,
    ): Flux<O> {
        return doTransformObjectStreamInternal(
            messages = messages,
            interaction = interaction,
            outputClass = outputClass,
            llmRequestEvent = llmRequestEvent,
            agentProcess = agentProcess,
            action = action,
        )
            .filter { it.isObject() }
            .map { (it as StreamingEvent.Object).item }
    }

    override fun <O> doTransformObjectStreamWithThinking(
        messages: List<Message>,
        interaction: LlmInteraction,
        outputClass: Class<O>,
        llmRequestEvent: LlmRequestEvent<O>?,
        agentProcess: AgentProcess?,
        action: Action?,
    ): Flux<StreamingEvent<O>> {
        return doTransformObjectStreamInternal(
            messages = messages,
            interaction = interaction,
            outputClass = outputClass,
            llmRequestEvent = llmRequestEvent,
            agentProcess = agentProcess,
            action = action,
        )
    }

    // ========================================
    // Internal implementation
    // ========================================

    /**
     * Internal unified streaming implementation that handles the complete transformation pipeline.
     *
     * Pipeline:
     * 1. Raw LLM chunks from [LlmMessageStreamer]
     * 2. Route native thinking directly and buffer ordinary lines via [convertEvents]
     * 3. Event generation via [StreamingJacksonOutputConverter]
     */
    private fun <O> doTransformObjectStreamInternal(
        messages: List<Message>,
        interaction: LlmInteraction,
        outputClass: Class<O>,
        @Suppress("UNUSED_PARAMETER")
        llmRequestEvent: LlmRequestEvent<O>?,
        agentProcess: AgentProcess?,
        action: Action?,
    ): Flux<StreamingEvent<O>> {
        // Create converter for JSONL parsing.
        // Spring AI 2.0's StreamingJacksonOutputConverter requires T : Any;
        // erase O via Class<Any> for the construction, cast back for downstream Flux<O>/StreamingEvent<O>.
        @Suppress("UNCHECKED_CAST")
        val outputClassAny = outputClass as Class<Any>
        @Suppress("UNCHECKED_CAST")
        val streamingConverter = StreamingJacksonOutputConverter<Any>(
            clazz = outputClassAny,
            objectMapper = objectMapper,
            fieldFilter = interaction.fieldFilter,
            thinkingEnabled = interaction.llm.thinking?.enabled ?: false,
            schemaGeneratorCustomizer = schemaGeneratorCustomizer,
        ) as StreamingJacksonOutputConverter<O>

        // Build prompt contributions with streaming format instructions
        val promptContributions = buildPromptContributions(interaction)
        val streamingFormatInstructions = streamingConverter.getFormat()
        logger.debug("STREAMING FORMAT INSTRUCTIONS: $streamingFormatInstructions")
        val fullPromptContributions = if (promptContributions.isNotEmpty()) {
            "$promptContributions$PROMPT_ELEMENT_SEPARATOR$streamingFormatInstructions"
        } else {
            streamingFormatInstructions
        }

        // Guardrails: Pre-validation of user input
        val userMessages = messages.filterIsInstance<UserMessage>()
        validateUserInput(userMessages, interaction, llmRequestEvent?.agentProcess?.blackboard)

        // Resolve and decorate tools
        val tools = resolveTools(interaction, agentProcess, action)

        // Build messages with contributions
        val messagesWithContributions = buildMessagesWithContributions(messages, fullPromptContributions)

        return streamEventsWithToolLoop(
            messagesWithContributions,
            tools,
            interaction,
            agentProcess,
            action,
        ).transformDeferred { events -> convertEvents(events, streamingConverter::convertStreamWithThinking) }
    }

    // ========================================
    // Helper methods
    // ========================================

    /**
     * Build prompt contributions string from interaction and LLM contributors.
     */
    private fun buildPromptContributions(interaction: LlmInteraction): String =
        buildPromptContributionsString(interaction.promptContributors, llmService.promptContributors)

    /**
     * Build message list with prompt contributions and any existing system messages
     * consolidated into a single system message at the beginning.
     */
    private fun buildMessagesWithContributions(
        messages: List<Message>,
        promptContributions: String,
    ): List<Message> = buildConsolidatedPromptMessages(messages, promptContributions)

    /**
     * Resolve and decorate tools using [ToolResolutionHelper].
     */
    private fun resolveTools(
        interaction: LlmInteraction,
        agentProcess: AgentProcess?,
        action: Action?,
    ): List<Tool> {
        return ToolResolutionHelper.resolveAndDecorate(interaction, agentProcess, action, toolDecorator)
    }

    /**
     * Stream through Embabel's provider-neutral tool loop. The loop is created per
     * invocation so conversation, injection, and retry state cannot leak between subscribers.
     */
    private fun streamWithToolLoop(
        messages: List<Message>,
        tools: List<Tool>,
        interaction: LlmInteraction,
        agentProcess: AgentProcess?,
        action: Action?,
    ): Flux<String> = Flux.defer {
        createStreamingToolLoop(interaction, agentProcess, action).execute(messages, tools)
    }

    private fun streamEventsWithToolLoop(
        messages: List<Message>,
        tools: List<Tool>,
        interaction: LlmInteraction,
        agentProcess: AgentProcess?,
        action: Action?,
    ): Flux<LlmInferenceStreamEvent> = Flux.defer {
        createStreamingToolLoop(interaction, agentProcess, action).executeEvents(messages, tools)
    }

    // Each subscription needs its own recording streamer and inference counter.
    private fun createStreamingToolLoop(
        interaction: LlmInteraction,
        agentProcess: AgentProcess?,
        action: Action?,
    ): DefaultStreamingToolLoop {
        val injectionStrategy = if (interaction.additionalInjectionStrategies.isEmpty()) {
            ToolInjectionStrategy.DEFAULT
        } else {
            ChainedToolInjectionStrategy(
                listOf(ToolInjectionStrategy.DEFAULT) + interaction.additionalInjectionStrategies
            )
        }
        val processToolCallContext = agentProcess
            ?.processContext
            ?.processOptions
            ?.toolCallContext
            ?: ToolCallContext.EMPTY
        val toolCallContext = processToolCallContext.merge(interaction.toolCallContext)
        val injectedToolDecorator: ((Tool) -> Tool)? = agentProcess?.let { process ->
            { tool ->
                toolDecorator.decorate(
                    tool = tool,
                    agentProcess = process,
                    action = action,
                    llmOptions = interaction.llm,
                )
            }
        }

        return DefaultStreamingToolLoop(
            messageStreamer = agentProcess?.let { recordingUsage(it, interaction) } ?: messageStreamer,
            objectMapper = objectMapper,
            injectionStrategy = injectionStrategy,
            maxIterations = interaction.maxToolIterations ?: defaultMaxToolIterations,
            toolDecorator = injectedToolDecorator,
            toolCallInspectors = interaction.toolCallInspectors,
            toolCallContext = toolCallContext,
            toolNotFoundPolicy = interaction.toolNotFoundPolicy?.forNewLoop() ?: AutoCorrectionPolicy(),
        )
    }

    /**
     * Records each inference's terminal usage in [agentProcess], as the synchronous path's
     * billing inspector does, so streaming counts toward process usage, cost and budgets.
     *
     * The event carries the assembled message of the completed inference as its reply, and the
     * 1-based iteration of the streaming tool loop: the loop asks for exactly one inference per
     * iteration, so the streamer counts them. One streamer serves one subscription.
     */
    private fun recordingUsage(agentProcess: AgentProcess, interaction: LlmInteraction): LlmMessageStreamer =
        object : LlmMessageStreamer {
            private val inferences = AtomicInteger()

            override fun stream(
                messages: List<Message>,
                tools: List<Tool>,
                toolCallInspectors: List<ToolCallInspector>,
            ): Flux<String> = messageStreamer.stream(messages, tools, toolCallInspectors)

            override fun streamInference(
                messages: List<Message>,
                tools: List<Tool>,
            ): Flux<LlmInferenceStreamEvent> = Flux.defer {
                val start = Instant.now()
                val iteration = inferences.incrementAndGet()
                messageStreamer.streamInference(messages, tools).doOnNext { event ->
                    val complete = event as? LlmInferenceStreamEvent.Complete ?: return@doOnNext
                    val usage = complete.usage ?: return@doOnNext
                    val invocation = LlmInvocation(
                        llmMetadata = llmService,
                        usage = usage,
                        agentName = agentProcess.agent.name,
                        timestamp = start,
                        runningTime = Duration.between(start, Instant.now()),
                    )
                    agentProcess.recordLlmInvocation(invocation)
                    agentProcess.processContext.onProcessEvent(
                        LlmInvocationEvent(
                            agentProcess = agentProcess,
                            invocation = invocation,
                            interactionId = interaction.id.value,
                            reply = complete.message,
                            iteration = iteration,
                        )
                    )
                }
            }
        }

    /**
     * Keep one native fragment pending to distinguish START from BOTH and CONTINUATION
     * from END. A change of event type flushes the previous output in arrival order.
     */
    private fun <O> convertEvents(
        events: Flux<LlmInferenceStreamEvent>,
        convertLine: (String) -> Flux<StreamingEvent<O>>,
    ): Flux<StreamingEvent<O>> {
        val buffer = StringBuilder()
        var pending: String? = null
        var first = true

        fun emitThinking(last: Boolean): Flux<StreamingEvent<O>> {
            val text = pending ?: return Flux.empty()
            val state = when {
                first && last -> ThinkingState.BOTH
                first -> ThinkingState.START
                last -> ThinkingState.END
                else -> ThinkingState.CONTINUATION
            }
            first = last
            pending = null
            return Flux.just<StreamingEvent<O>>(StreamingEvent.Thinking(text, state))
        }

        fun lines(chunk: String): Flux<StreamingEvent<O>> {
            buffer.append(chunk)
            val lines = mutableListOf<String>()
            while (true) {
                val idx = buffer.indexOf('\n')
                if (idx < 0) break
                val line = buffer.substring(0, idx).trim()
                if (line.isNotEmpty()) lines.add(line)
                buffer.delete(0, idx + 1)
            }
            return Flux.fromIterable(lines).concatMap { convertLine(it) }
        }

        return events.concatMap { event ->
            when (event) {
                is LlmInferenceStreamEvent.NativeThinking -> {
                    val previous = if (pending != null) emitThinking(false) else lines("\n")
                    pending = event.text
                    previous
                }
                is LlmInferenceStreamEvent.Content -> emitThinking(true).concatWith(lines(event.text))
                is LlmInferenceStreamEvent.Complete -> error("Completion events are internal to the streaming tool loop")
            }
        }.concatWith(Flux.defer { emitThinking(true).concatWith(lines("\n")) })
    }
}
