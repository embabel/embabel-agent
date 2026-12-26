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

import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.ReasoningEffort
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.ai.openai.OpenAiChatOptions

class OpenAiReasoningEffortTest {

    private val reasoningConverter = OpenAiReasoningEffortOptionsConverter(Gpt5ChatOptionsConverter)
    private val standardConverter = OpenAiReasoningEffortOptionsConverter(StandardOpenAiOptionsConverter)

    @Test
    fun `neutral reasoning effort MAX is rejected on OpenAI models`() {
        val ex = assertThrows(UnsupportedOperationException::class.java) {
            reasoningConverter.convertOptions(
                LlmOptions().withReasoningEffort(ReasoningEffort.MAX),
                "gpt-6.2-astra",
            )
        }
        assertTrue(ex.message!!.contains("MAX"))
    }

    @Test
    fun `supported neutral reasoning efforts map to OpenAI wire values on reasoning models`() {
        val expected = mapOf(
            ReasoningEffort.NONE to "none",
            ReasoningEffort.LOW to "low",
            ReasoningEffort.MEDIUM to "medium",
            ReasoningEffort.HIGH to "high",
            ReasoningEffort.XHIGH to "xhigh",
        )
        for ((effort, wire) in expected) {
            val converted = reasoningConverter.convertOptions(
                LlmOptions().withReasoningEffort(effort),
                "gpt-5.5",
            ) as OpenAiChatOptions
            assertEquals(wire, converted.reasoningEffort)
        }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "gpt-4.1",
            "gpt-4.1-mini",
            "gpt-4.1-nano",
            "gpt-4o",
            "gpt-4o-mini",
            "gpt-4o-2024-11-20",
            "gpt-3.5-turbo",
            "ft:gpt-4.1-mini-2025-04-14:acme::123",
            "ft:gpt-4o-2024-08-06:acme:custom:123",
            "ft:gpt-3.5-turbo-0125:acme::123",
        ]
    )
    fun `neutral reasoning effort is omitted for non-reasoning OpenAI models`(model: String) {
        val converted = standardConverter.convertOptions(
            LlmOptions().withReasoningEffort(ReasoningEffort.MEDIUM),
            model,
        ) as OpenAiChatOptions

        assertNull(
            converted.reasoningEffort,
            "Neutral reasoningEffort should not be sent to non-reasoning model $model",
        )
    }

    @Test
    fun `explicit withOpenAiReasoningEffort override still wins and forwards verbatim`() {
        val options = LlmOptions()
            .withReasoningEffort(ReasoningEffort.LOW)
            .withOpenAiReasoningEffort("high")

        val converted = reasoningConverter.convertOptions(options, "gpt-5.5") as OpenAiChatOptions
        assertEquals("high", converted.reasoningEffort)

        val explicitOnStandard = standardConverter.convertOptions(
            LlmOptions().withOpenAiReasoningEffort("low"),
            "gpt-4o-mini",
        ) as OpenAiChatOptions
        assertEquals("low", explicitOnStandard.reasoningEffort)
    }
}
