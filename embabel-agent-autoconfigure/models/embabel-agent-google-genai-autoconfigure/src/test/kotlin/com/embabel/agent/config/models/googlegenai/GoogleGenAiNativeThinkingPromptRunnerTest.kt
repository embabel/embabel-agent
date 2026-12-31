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

import com.embabel.agent.api.common.Ai
import com.embabel.agent.api.common.streaming.asStreamingWithValidation
import com.embabel.agent.autoconfigure.models.googlegenai.AgentGoogleGenAiAutoConfiguration
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.ReasoningEffort
import com.embabel.common.ai.model.Thinking
import com.embabel.common.core.streaming.StreamingEvent
import com.embabel.common.core.thinking.ThinkingOrigin
import com.embabel.common.core.thinking.ThinkingResponse
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.google.genai.GoogleGenAiChatModel
import org.springframework.ai.google.genai.GoogleGenAiChatOptions
import org.springframework.ai.google.genai.common.GoogleGenAiThinkingLevel
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import reactor.core.publisher.Flux
import java.util.concurrent.CopyOnWriteArrayList

/**
 * #1813 was reported through `thinking().createObject()`. This makes that call on a platform
 * booted with the Google GenAI auto-configuration, against a Gemini stub that answers the way
 * Gemini does with thoughts included: a thought part, then the JSON. The stub keeps the requests
 * it gets, so the tests also check how the budget or the effort is sent. It also streams the way
 * Gemini does (#2411), so `createObjectStreamWithThinking()` is checked through the same wiring.
 */
@SpringBootTest(
    properties = [
        "embabel.models.default-llm=gemini-3.8-flash",
        "embabel.agent.platform.models.googlegenai.api-key=test-key",
    ]
)
@ActiveProfiles("google-genai-chat-test")
@Import(
    GoogleGenAiChatTestConfig::class,
    AgentGoogleGenAiAutoConfiguration::class,
    GoogleGenAiNativeThinkingPromptRunnerTest.ThinkingGemini::class,
)
class GoogleGenAiNativeThinkingPromptRunnerTest(
    @param:Autowired private val ai: Ai,
    @param:Autowired private val requests: GeminiRequests,
) {

    data class MonthItem(
        val name: String,
        val temperature: Int,
    )

    @Test
    fun `thinking with a token budget sends the budget and returns the answer and the thought`() {
        val response = ai.withLlm(LlmOptions(STUB).withThinking(Thinking.withTokenBudget(1024)))
            .thinking()
            .createObject("Which month is hottest in Florida?", MonthItem::class.java)

        val sent = requests.lastOptions()
        assertEquals(1024, sent.thinkingBudget)
        assertNull(sent.thinkingLevel)
        assertEquals(true, sent.includeThoughts)
        assertAnswerAndThought(response)
    }

    @Test
    fun `thinking with a reasoning effort sends the thinking level and returns the answer and the thought`() {
        val response = ai.withLlm(LlmOptions(STUB).withReasoningEffort(ReasoningEffort.LOW))
            .thinking()
            .createObject("Which month is hottest in Florida?", MonthItem::class.java)

        val sent = requests.lastOptions()
        assertEquals(GoogleGenAiThinkingLevel.LOW, sent.thinkingLevel)
        assertNull(sent.thinkingBudget)
        assertEquals(true, sent.includeThoughts)
        assertAnswerAndThought(response)
    }

    @Test
    fun `streaming with thinking streams the thought and builds the object from the other parts`() {
        val events = ai.withLlm(LlmOptions(STUB).withThinking(Thinking.withTokenBudget(1024)))
            .asStreamingWithValidation()
            .withPrompt("Which month is hottest in Florida?")
            .createObjectStreamWithThinking(MonthItem::class.java)
            .collectList()
            .block()!!

        assertEquals(listOf(MonthItem("July", 98)), events.mapNotNull { it.getObject() })
        assertEquals(THOUGHT, events.filterIsInstance<StreamingEvent.Thinking>().joinToString("") { it.content })
    }

    private fun assertAnswerAndThought(response: ThinkingResponse<MonthItem>) {
        assertEquals(MonthItem("July", 98), response.result)
        assertEquals(
            listOf(THOUGHT),
            response.thinkingBlocks.filter { it.origin == ThinkingOrigin.NATIVE }.map { it.content },
        )
    }

    /** The requests the Gemini stub got, newest last. */
    class GeminiRequests {

        private val prompts = CopyOnWriteArrayList<Prompt>()

        fun record(prompt: Prompt) {
            prompts += prompt
        }

        fun lastOptions(): GoogleGenAiChatOptions = prompts.last().options as GoogleGenAiChatOptions
    }

    /** Imported, not scanned, so the ITs that scan this package do not get the stub. */
    class ThinkingGemini {

        @Bean
        fun geminiRequests(): GeminiRequests = GeminiRequests()

        @Bean
        fun thinkingGemini(requests: GeminiRequests): SpringAiLlmService =
            autoConfiguredGemini().copy(
                name = STUB,
                chatModel = object : ChatModel {
                    override fun call(prompt: Prompt): ChatResponse {
                        requests.record(prompt)
                        return ChatResponse(
                            listOf(
                                part(THOUGHT, isThought = true),
                                part("""{"name":"July","temperature":98}""", isThought = false),
                            ).map { Generation(it) }
                        )
                    }

                    // A thought-only chunk, then the last thought with the start of the JSON, then
                    // the rest of the JSON: Google GenAI makes a generation of each part of a chunk.
                    override fun stream(prompt: Prompt): Flux<ChatResponse> {
                        requests.record(prompt)
                        return Flux.just(
                            listOf(part(THOUGHT_START, isThought = true)),
                            listOf(part(THOUGHT_END, isThought = true), part("""{"name":"Ju""", isThought = false)),
                            listOf(part("""ly","temperature":98}""", isThought = false)),
                        ).map { chunk -> ChatResponse(chunk.map { Generation(it) }) }
                    }
                },
            )

        private fun part(text: String, isThought: Boolean): AssistantMessage =
            AssistantMessage.builder()
                .content(text)
                .properties(mapOf(GoogleGenAiChatModel.THOUGHT_METADATA_KEY to isThought, "candidateIndex" to 0))
                .build()
    }

    private companion object {
        const val STUB = "gemini-thinking-stub"
        const val THOUGHT_START = "The user wants the hottest month in Florida. "
        const val THOUGHT_END = "That is July."
        const val THOUGHT = THOUGHT_START + THOUGHT_END
    }
}
