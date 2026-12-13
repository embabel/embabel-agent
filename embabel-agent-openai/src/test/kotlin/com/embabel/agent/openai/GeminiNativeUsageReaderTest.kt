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
package com.embabel.agent.openai

import com.embabel.agent.api.models.GeminiModels
import com.embabel.agent.api.models.GoogleGenAiModels
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.common.ai.model.NativeUsage
import com.embabel.common.ai.model.PricingModel
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.ai.chat.metadata.DefaultUsage

/**
 * Gemini's OpenAI-compatible endpoint leaves thinking out of `completion_tokens` but keeps it in
 * `total_tokens`, with no `reasoning_tokens` detail (#2249).
 */
class GeminiNativeUsageReaderTest {

    @Test
    fun `thinking is what the total holds beyond the prompt and the completion, billed as output`() {
        // Measured on gemini-3.8-flash: prompt 44, completion 1, total 179.
        assertEquals(
            NativeUsage(inputTokens = 44, outputTokens = 1 + 134, thinkingTokens = 134),
            GeminiNativeUsageReader.read(DefaultUsage(44, 1, 179)),
        )
    }

    @Test
    fun `a total of prompt and completion alone reads no thinking`() {
        assertEquals(
            NativeUsage(inputTokens = 44, outputTokens = 10),
            GeminiNativeUsageReader.read(DefaultUsage(44, 10, 54)),
        )
    }

    @Test
    fun `a tool call keeps the tool definitions in the input and the call in the output`() {
        // Measured on gemini-3.8-flash with one function tool: prompt 54 (12 without the tool), completion 16
        // (the call's arguments), total 116.
        assertEquals(
            NativeUsage(inputTokens = 54, outputTokens = 16 + 46, thinkingTokens = 46),
            GeminiNativeUsageReader.read(DefaultUsage(54, 16, 116)),
        )
    }

    @Test
    fun `cache reads are taken out of the uncached input`() {
        assertEquals(
            NativeUsage(inputTokens = 30, outputTokens = 15, cacheReadInputTokens = 70, thinkingTokens = 5),
            GeminiNativeUsageReader.read(DefaultUsage(100, 10, 115, null, 70L, null)),
        )
    }

    @Test
    fun `a usage without counts reads as zero`() {
        // Spring AI turns missing counts into 0.
        assertEquals(NativeUsage(), GeminiNativeUsageReader.read(DefaultUsage(null, null, null)))
    }

    /** Gemini usage measured on gemini-3.8-flash: prompt 44, completion 1, total 179. */
    private val geminiUsage = DefaultUsage(44, 1, 179)

    private val factory = OpenAiCompatibleModelFactory(baseUrl = null, apiKey = "test-key")

    @ParameterizedTest
    @ValueSource(strings = [GeminiModels.PROVIDER, GoogleGenAiModels.PROVIDER])
    fun `every Gemini service counts thinking, also when built from a user's own key`(provider: String) {
        // GeminiModelsConfig names the provider "Google"; the BYOK endpoint names it "GoogleGenAI".
        val direct = factory.openAiCompatibleLlm(
            model = GoogleGenAiModels.GEMINI_3_8_FLASH, pricingModel = PricingModel.ALL_YOU_CAN_EAT,
            provider = provider, knowledgeCutoffDate = null,
        ) as SpringAiLlmService
        val byok = factory.llm(GoogleGenAiModels.GEMINI_3_8_FLASH, PricingModel.ALL_YOU_CAN_EAT, provider) as SpringAiLlmService

        listOf(direct, byok).forEach { assertEquals(134, it.nativeUsageReader.read(geminiUsage)?.thinkingTokens) }
    }

    @Test
    fun `other OpenAI-compatible providers keep the OpenAI reader`() {
        val llm = factory.openAiCompatibleLlm(
            model = "foo", pricingModel = PricingModel.ALL_YOU_CAN_EAT, provider = "LM Studio", knowledgeCutoffDate = null,
        ) as SpringAiLlmService

        assertSame(OpenAiNativeUsageReader, llm.nativeUsageReader)
    }
}
