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
package com.embabel.agent.config.models.googlegenai

import com.embabel.agent.api.models.GoogleGenAiModels
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.ToolCallContext
import com.embabel.agent.api.tool.config.ToolLoopConfiguration
import com.embabel.agent.spi.loop.AutoCorrectionPolicy
import com.embabel.agent.spi.loop.LlmMessageSender
import com.embabel.agent.spi.loop.ToolInjectionStrategy
import com.embabel.agent.spi.loop.ToolLoopFactory
import com.embabel.agent.spi.support.ExecutorAsyncer
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.chat.AssistantMessageWithToolCalls
import com.embabel.chat.UserMessage
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.core.thinking.ThinkingOrigin
import com.embabel.common.util.ObjectProviders
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.google.genai.GoogleGenAiChatModel
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.Executor

/**
 * With thoughts included, Gemini returns its reasoning as generations of their own, marked
 * [GoogleGenAiChatModel.THOUGHT_METADATA_KEY], before the answer or the tool calls (#1813).
 * These tests run the auto-configured model against such responses.
 */
class GoogleGenAiNativeThinkingTest {

    private val thought = "The user wants the hottest month in Florida. That is July."
    private val answer = """{"name":"July","temperature":98}"""

    /**
     * With thoughts included, Gemini answers the hottest-month question like this (trimmed):
     *
     * ```json
     * { "candidates": [ { "index": 0, "content": { "role": "model", "parts": [
     *     { "text": "The user wants the hottest month in Florida. That is July.", "thought": true },
     *     { "text": "{\"name\":\"July\",\"temperature\":98}" }
     * ] } } ] }
     * ```
     *
     * [GoogleGenAiChatModel] makes a generation of each text part, with the part's `thought` flag
     * under `isThought` in its metadata, and [part] builds the same. The answer is the generation
     * whose `isThought` is false, so the text content is the JSON, not the thought.
     */
    @Test
    fun `the answer is read from the answer part, not from the thought part before it`() {
        val response = senderReturning(
            part(thought, isThought = true),
            part(answer, isThought = false),
        ).call(listOf(UserMessage("Which month is hottest in Florida?")), emptyList())

        assertEquals(answer, response.textContent)
    }

    @Test
    fun `the thought part becomes a native thinking block`() {
        val response = senderReturning(
            part(thought, isThought = true),
            part(answer, isThought = false),
        ).call(listOf(UserMessage("Which month is hottest in Florida?")), emptyList())

        assertEquals(listOf(thought), response.thinkingBlocks.map { it.content })
        assertEquals(ThinkingOrigin.NATIVE, response.thinkingBlocks.single().origin)
    }

    @Test
    fun `the thought text stays out of a tool-call turn, and the thought signatures are kept`() {
        val signatures = listOf(byteArrayOf(1, 2))
        // As GoogleGenAiChatModel builds it: every part carries the signatures of the candidate.
        val toolCall = AssistantMessage.builder()
            .content("")
            .toolCalls(listOf(AssistantMessage.ToolCall("call-1", "function", "get_weather", """{"city":"Miami"}""")))
            .properties(mapOf("thoughtSignatures" to signatures))
            .build()

        val response = senderReturning(
            part(thought, isThought = true, "thoughtSignatures" to signatures),
            toolCall,
        ).call(listOf(UserMessage("What is the weather in Miami?")), emptyList())

        val message = assertInstanceOf(AssistantMessageWithToolCalls::class.java, response.message)
        assertEquals("get_weather", message.toolCalls.single().name)
        assertTrue(response.textContent.isBlank(), "thought text in the answer: ${response.textContent}")
        val kept = message.metadata["thoughtSignatures"] as List<*>
        assertArrayEquals(byteArrayOf(1, 2), kept.single() as ByteArray)
    }

    @Test
    fun `answer parts of one candidate are joined, as Gemini's own response text joins them`() {
        val response = senderReturning(
            part(thought, isThought = true, CANDIDATE to 0),
            part("""{"name":"July",""", isThought = false, CANDIDATE to 0),
            part(""""temperature":98}""", isThought = false, CANDIDATE to 0),
        ).call(listOf(UserMessage("Which month is hottest in Florida?")), emptyList())

        assertEquals(answer, response.textContent)
    }

    @Test
    fun `the answer of a second candidate is left out`() {
        val response = senderReturning(
            part(thought, isThought = true, CANDIDATE to 0),
            part(answer, isThought = false, CANDIDATE to 0),
            part("""{"name":"August","temperature":97}""", isThought = false, CANDIDATE to 1),
        ).call(listOf(UserMessage("Which month is hottest in Florida?")), emptyList())

        assertEquals(answer, response.textContent)
    }

    @Test
    fun `a response of thoughts only gives a blank answer and a native thinking block`() {
        val response = senderReturning(
            part(thought, isThought = true, CANDIDATE to 0),
        ).call(listOf(UserMessage("Which month is hottest in Florida?")), emptyList())

        assertTrue(response.textContent.isBlank(), "thought text in the answer: ${response.textContent}")
        assertEquals(listOf(thought), response.thinkingBlocks.map { it.content })
    }

    @Test
    fun `the next request gives Gemini the tool calls in order, with the thought signature and without the thought`() {
        val signature = byteArrayOf(7, 7)
        val candidate = arrayOf("thoughtSignatures" to listOf(signature), CANDIDATE to 0)
        val toolCalls = AssistantMessage.builder()
            .content("")
            .toolCalls(
                listOf(
                    AssistantMessage.ToolCall("call-1", "function", "get_weather", """{"city":"Miami"}"""),
                    AssistantMessage.ToolCall("call-2", "function", "get_weather", """{"city":"Tampa"}"""),
                )
            )
            .properties(mapOf(*candidate))
            .build()
        val prompts = mutableListOf<Prompt>()
        val chatModel = object : ChatModel {
            override fun call(prompt: Prompt): ChatResponse {
                prompts += prompt
                val parts = if (prompts.size == 1) {
                    listOf(part(thought, isThought = true, *candidate), toolCalls)
                } else {
                    listOf(part(answer, isThought = false, CANDIDATE to 0))
                }
                return ChatResponse(parts.map { Generation(it) })
            }
        }
        val service = autoConfiguredGemini()
        val weather = Tool.create("get_weather", "The weather in a city") { Tool.Result.text("Sunny") }

        val result = toolLoop(service.copy(chatModel = chatModel).createMessageSender(LlmOptions()))
            .execute(listOf(UserMessage("What is the weather in Miami and Tampa?")), listOf(weather)) { it }

        assertEquals(answer, result.result)
        assertEquals(listOf(thought), result.thinkingBlocks.map { it.content })
        val modelTurn = geminiRequest(service.chatModel as GoogleGenAiChatModel, prompts[1]).contents()
            .single { it.role().orElse("") == "model" }
            .parts().get()
        assertTrue(modelTurn.none { it.text().isPresent }, "thought text sent back to Gemini: $modelTurn")
        assertEquals(listOf("call-1", "call-2"), modelTurn.map { it.functionCall().get().id().get() })
        assertArrayEquals(signature, modelTurn.first().thoughtSignature().get())
    }

    private fun part(text: String, isThought: Boolean, vararg extra: Pair<String, Any>): AssistantMessage =
        AssistantMessage.builder()
            .content(text)
            .properties(mapOf<String, Any>(GoogleGenAiChatModel.THOUGHT_METADATA_KEY to isThought) + extra)
            .build()

    private fun senderReturning(vararg parts: AssistantMessage): LlmMessageSender {
        val chatModel = object : ChatModel {
            override fun call(prompt: Prompt): ChatResponse = ChatResponse(parts.map { Generation(it) })
        }
        return autoConfiguredGemini().copy(chatModel = chatModel).createMessageSender(LlmOptions())
    }

    private fun toolLoop(sender: LlmMessageSender) =
        ToolLoopFactory.create(
            config = ToolLoopConfiguration(),
            asyncer = ExecutorAsyncer(Executor { it.run() }),
            defaultToolNotFoundPolicy = AutoCorrectionPolicy(),
        ).create(
            llmMessageSender = sender,
            objectMapper = jacksonObjectMapper(),
            injectionStrategy = ToolInjectionStrategy.NONE,
            maxIterations = 4,
            toolDecorator = null,
            toolLoopInspectors = emptyList(),
            toolLoopTransformers = emptyList(),
            toolCallInspectors = emptyList(),
            toolCallContext = ToolCallContext.EMPTY,
        )

    /**
     * The request [GoogleGenAiChatModel.call] would send for [prompt], built but not sent, as in
     * [GoogleGenAiToolResponseRequestTest]. Both steps are private to Spring AI.
     */
    private fun geminiRequest(chatModel: GoogleGenAiChatModel, prompt: Prompt): GoogleGenAiChatModel.GeminiRequest {
        fun invoke(method: String, argument: Prompt): Any =
            try {
                GoogleGenAiChatModel::class.java
                    .getDeclaredMethod(method, Prompt::class.java)
                    .apply { isAccessible = true }
                    .invoke(chatModel, argument)
            } catch (e: InvocationTargetException) {
                throw e.targetException
            }
        return invoke("createGeminiRequest", invoke("buildRequestPrompt", prompt) as Prompt)
            as GoogleGenAiChatModel.GeminiRequest
    }

    private companion object {
        /** The metadata key that [GoogleGenAiChatModel] puts the candidate of each generation under. */
        const val CANDIDATE = "candidateIndex"
    }
}

/** The Gemini service the auto-configuration registers, with the real [GoogleGenAiChatModel]. Nothing is sent. */
internal fun autoConfiguredGemini(): SpringAiLlmService {
    val beanFactory = DefaultListableBeanFactory()
    GoogleGenAiModelsConfig(
        apiKey = "test-key",
        projectId = "",
        location = "",
        properties = GoogleGenAiProperties(),
        observationRegistry = ObjectProviders.empty(),
        configurableBeanFactory = beanFactory,
    ).googleGenAiModelsInitializer()
    return beanFactory.getBeansOfType(SpringAiLlmService::class.java).values
        .single { it.name == GoogleGenAiModels.GEMINI_3_8_FLASH }
}
