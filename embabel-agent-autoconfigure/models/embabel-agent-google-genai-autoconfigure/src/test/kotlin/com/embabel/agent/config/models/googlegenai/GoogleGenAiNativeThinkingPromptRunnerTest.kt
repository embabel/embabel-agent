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
import com.embabel.agent.autoconfigure.models.googlegenai.AgentGoogleGenAiAutoConfiguration
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.Thinking
import com.embabel.common.core.thinking.ThinkingOrigin
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.google.genai.GoogleGenAiChatModel
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles

/**
 * #1813 was reported through `thinking().createObject()`. This makes that call on a platform
 * booted with the Google GenAI auto-configuration, against a Gemini stub that answers the way
 * Gemini does with thoughts included: a thought part, then the JSON.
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
) {

    data class MonthItem(
        val name: String,
        val temperature: Int,
    )

    @Test
    fun `thinking createObject returns the typed answer and the thought as a native block`() {
        val response = ai.withLlm(LlmOptions(STUB).withThinking(Thinking.withExtraction()))
            .thinking()
            .createObject("Which month is hottest in Florida?", MonthItem::class.java)

        assertEquals(MonthItem("July", 98), response.result)
        assertEquals(
            listOf(THOUGHT),
            response.thinkingBlocks.filter { it.origin == ThinkingOrigin.NATIVE }.map { it.content },
        )
    }

    /** Imported, not scanned, so the ITs that scan this package do not get the stub. */
    class ThinkingGemini {

        @Bean
        fun thinkingGemini(): SpringAiLlmService =
            autoConfiguredGemini().copy(
                name = STUB,
                chatModel = object : ChatModel {
                    override fun call(prompt: Prompt): ChatResponse =
                        ChatResponse(
                            listOf(
                                part(THOUGHT, isThought = true),
                                part("""{"name":"July","temperature":98}""", isThought = false),
                            ).map { Generation(it) }
                        )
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
        const val THOUGHT = "The user wants the hottest month in Florida. That is July."
    }
}
