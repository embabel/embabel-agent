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
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.Blackboard
import com.embabel.agent.core.ProcessContext
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.core.support.LlmInteraction
import com.embabel.agent.spi.support.springai.ChatClientLlmOperations
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.agent.spi.support.streaming.CountingChatModel
import com.embabel.agent.spi.support.streaming.chatResponse
import com.embabel.agent.spi.validation.DefaultValidationPromptGenerator
import com.embabel.agent.support.SimpleTestAgent
import com.embabel.agent.test.common.EventSavingAgenticEventListener
import com.embabel.chat.UserMessage
import com.embabel.common.ai.model.DefaultOptionsConverter
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.ModelProvider
import com.embabel.common.ai.model.OptionsConverter
import com.embabel.common.ai.model.Thinking
import com.embabel.common.ai.prompt.PromptContributor
import com.embabel.common.textio.template.JinjavaTemplateRenderer
import com.embabel.common.util.EmbabelObjectMapperHolder
import io.mockk.every
import io.mockk.mockk
import jakarta.validation.Validation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.ai.chat.messages.MessageType
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.ToolCallingChatOptions
import reactor.core.publisher.Flux
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.random.Random

/**
 * Claude 4.7 and later decline prompts that ask for reasoning in `<think>` tags (embabel-agent
 * issue #1716). Tag-based models, such as reasoning models on Ollama, still need those
 * instructions to separate reasoning from the answer.
 */
class NativeThinkingPromptTest {

    data class MonthItem(val name: String)
    data class StarPerson(val name: String, val sign: String)

    private val tagDecliningConverter = object : OptionsConverter {
        override fun convertOptions(options: LlmOptions, model: String): ChatOptions =
            DefaultOptionsConverter.convertOptions(options, model)

        override fun declinesReasoningTags(model: String): Boolean = true
    }

    /** Answers every blocking call and keeps each prompt it was sent. */
    private class RecordingChatModel(private val reply: String) : ChatModel {
        val prompts = CopyOnWriteArrayList<Prompt>()
        override fun getOptions(): ChatOptions = ToolCallingChatOptions.builder().build()
        override fun call(prompt: Prompt): ChatResponse {
            prompts += prompt
            return chatResponse(reply)
        }
    }

    @Test
    fun `the service reports what its options converter says about reasoning tags`() {
        val chatModel = CountingChatModel { Flux.empty() }
        assertTrue(SpringAiLlmService("claude-opus-5-5", "p", chatModel, tagDecliningConverter).declinesReasoningTags())
        assertFalse(SpringAiLlmService("qwen3:8b", "p", chatModel, DefaultOptionsConverter).declinesReasoningTags())
    }

    /**
     * The tag hint is added before a model is chosen, and a selection such as randomOf may choose a
     * different model on each lookup. Each model the call reaches must get the prompt it can follow.
     */
    @Test
    fun `blocking thinking call drops the tag hint only for the chosen model that declines tags`() {
        val declining = RecordingChatModel("{\"name\":\"Lynda\",\"sign\":\"Scorpio\"}")
        val tagBased = RecordingChatModel("<think>Scorpio is named.</think>{\"name\":\"Lynda\",\"sign\":\"Scorpio\"}")
        val services = listOf(
            SpringAiLlmService("claude-opus-5-5", "anthropic", declining, tagDecliningConverter),
            SpringAiLlmService("qwen3:8b", "ollama", tagBased, DefaultOptionsConverter),
        )
        val picks = Random(42)
        val modelProvider = mockk<ModelProvider>()
        every { modelProvider.getLlm(any()) } answers { services[picks.nextInt(services.size)] }
        val operations = chatClientLlmOperations(modelProvider)
        val options = LlmOptions().withThinking(Thinking.withIncludedTags("think"))
        val hint = PromptContributor.fixed("You must provide your reasoning wrapped in <think></think> tags.", REASONING_TAG_HINT_ROLE)
        val interaction = LlmInteraction(id = InteractionId("mixed"), llm = options, promptContributors = listOf(hint))

        repeat(20) {
            if (declining.prompts.isNotEmpty() && tagBased.prompts.isNotEmpty()) return@repeat
            val response = operations.createObjectWithThinking(
                listOf(UserMessage("Lynda is a Scorpio.")), interaction, StarPerson::class.java,
                agentProcess(), SimpleTestAgent.actions.first(),
            )
            assertEquals(StarPerson("Lynda", "Scorpio"), response.result)
        }

        assertTrue(declining.prompts.isNotEmpty() && tagBased.prompts.isNotEmpty(), "Both models must be reached")
        declining.prompts.map { it.systemText() }.forEach {
            assertFalse(it.contains("<think>"), "Expected no tag hint for the declining model, got:\n$it")
        }
        tagBased.prompts.map { it.systemText() }.forEach {
            assertTrue(it.contains(hint.contribution()), "Expected the tag hint for the tag-based model, got:\n$it")
        }
    }

    @ParameterizedTest(name = "legacy streaming {0}")
    @ValueSource(booleans = [false, true])
    fun `streaming with thinking sends no think format to a model that declines tags`(legacy: Boolean) {
        val prompt = streamingPromptText(tagDecliningConverter, legacy)

        assertFalse(prompt.contains("<think>"), "Expected no <think> instructions, got:\n$prompt")
        assertTrue(prompt.contains("JSONL"), "The JSON Lines format is still requested:\n$prompt")
    }

    @ParameterizedTest(name = "legacy streaming {0}")
    @ValueSource(booleans = [false, true])
    fun `streaming with thinking keeps the think format for a tag-based model`(legacy: Boolean) {
        val prompt = streamingPromptText(DefaultOptionsConverter, legacy)

        assertTrue(
            prompt.contains("Use EXACTLY the <think> tag format"),
            "Expected the <think> instructions, got:\n$prompt",
        )
    }

    private fun streamingPromptText(converter: OptionsConverter, legacy: Boolean): String {
        val chatModel = CountingChatModel { Flux.just(chatResponse("{\"name\":\"July\"}\n")) }
        val options = LlmOptions().withThinking(Thinking.withTokenBudget(8000))
        val streamed = llmOperations(converter, chatModel, legacy).createStreamingOperations(options)
            .createObjectStream(
                messages = listOf(UserMessage("What are the two hottest months in Florida?")),
                interaction = LlmInteraction(id = InteractionId("native-thinking"), llm = options),
                outputClass = MonthItem::class.java,
                agentProcess = agentProcess(),
                action = SimpleTestAgent.actions.first(),
            )
            .collectList()
            .block()
        assertEquals(listOf(MonthItem("July")), streamed)
        val prompt = chatModel.lastPrompt ?: fail("Model was not called")
        return prompt.instructions.joinToString("\n") { it.text.orEmpty() }
    }

    private fun Prompt.systemText(): String =
        instructions.filter { it.messageType == MessageType.SYSTEM }.joinToString("\n") { it.text.orEmpty() }

    private fun llmOperations(
        converter: OptionsConverter,
        chatModel: CountingChatModel,
        legacyStreaming: Boolean,
    ): ChatClientLlmOperations {
        val modelProvider = mockk<ModelProvider>()
        every { modelProvider.getLlm(any()) } returns
            SpringAiLlmService("claude-opus-5-5", "provider", chatModel, converter)
        return chatClientLlmOperations(modelProvider, legacyStreaming)
    }

    private fun chatClientLlmOperations(
        modelProvider: ModelProvider,
        legacyStreaming: Boolean = false,
    ): ChatClientLlmOperations =
        ChatClientLlmOperations(
            modelProvider = modelProvider,
            toolDecorator = DefaultToolDecorator(),
            validator = Validation.buildDefaultValidatorFactory().validator,
            validationPromptGenerator = DefaultValidationPromptGenerator(),
            templateRenderer = JinjavaTemplateRenderer(),
            embabelObjectMapperHolder = EmbabelObjectMapperHolder.createDefault(),
            asyncer = ExecutorAsyncer(Executors.newCachedThreadPool()),
            useLegacyStreaming = legacyStreaming,
        )

    private fun agentProcess(): AgentProcess {
        val eventListener = EventSavingAgenticEventListener()
        val processContext = mockk<ProcessContext>()
        val agentProcess = mockk<AgentProcess>()
        every { processContext.platformServices } returns mockk()
        every { processContext.platformServices.agentPlatform } returns mockk()
        every { processContext.platformServices.agentPlatform.toolGroupResolver } returns
            RegistryToolGroupResolver("mt", emptyList())
        every { processContext.platformServices.eventListener } returns eventListener
        every { processContext.processOptions } returns ProcessOptions()
        every { processContext.onProcessEvent(any()) } returns Unit
        every { processContext.agentProcess } returns agentProcess
        every { agentProcess.recordLlmInvocation(any()) } returns Unit
        every { agentProcess.agent } returns SimpleTestAgent
        every { agentProcess.processContext } returns processContext
        every { agentProcess.blackboard } returns mockk<Blackboard>(relaxed = true)
        return agentProcess
    }
}
