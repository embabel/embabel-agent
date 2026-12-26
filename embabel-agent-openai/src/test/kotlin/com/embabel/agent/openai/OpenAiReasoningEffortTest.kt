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
import com.embabel.common.ai.model.Thinking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.springframework.ai.openai.OpenAiChatOptions

class OpenAiReasoningEffortTest {

    private val reasoningConverter = OpenAiReasoningEffortOptionsConverter(Gpt5ChatOptionsConverter)
    private val compatibleConverter = OpenAiReasoningEffortOptionsConverter(OpenAiChatOptionsConverter)

    @Test
    fun `common reasoning effort levels map to OpenAI wire values`() {
        val expected = mapOf(
            ReasoningEffort.NONE to "none",
            ReasoningEffort.LOW to "low",
            ReasoningEffort.MEDIUM to "medium",
            ReasoningEffort.HIGH to "high",
            ReasoningEffort.XHIGH to "xhigh",
            ReasoningEffort.MAX to "max",
        )
        for ((effort, wire) in expected) {
            val converted = reasoningConverter.convertOptions(
                LlmOptions().withReasoningEffort(effort),
                "gpt-6.2-astra",
            ) as OpenAiChatOptions
            assertEquals(wire, converted.reasoningEffort)
        }
    }

    @Test
    fun `OpenAI-compatible providers forward common reasoning effort including MAX`() {
        for (effort in listOf(ReasoningEffort.NONE, ReasoningEffort.MEDIUM, ReasoningEffort.MAX)) {
            val converted = compatibleConverter.convertOptions(
                LlmOptions().withReasoningEffort(effort),
                "ai/qwen3",
            ) as OpenAiChatOptions
            assertEquals(effort.value, converted.reasoningEffort)
        }
    }

    @Test
    fun `withOpenAiReasoningEffort overrides common reasoningEffort on the same options`() {
        val options = LlmOptions()
            .withReasoningEffort(ReasoningEffort.LOW)
            .withOpenAiReasoningEffort("high")

        val converted = reasoningConverter.convertOptions(options, "gpt-6.2-astra") as OpenAiChatOptions
        assertEquals("high", converted.reasoningEffort)
    }

    @Test
    fun `caller common reasoningEffort overrides role default withOpenAiReasoningEffort`() {
        val roleDefaults = LlmOptions.withModel("gpt-6.2-astra").withOpenAiReasoningEffort("high")
        val merged = LlmOptions().withReasoningEffort(ReasoningEffort.LOW).withDefaultsFrom(roleDefaults)

        assertNull(merged.getOpenAiReasoningEffort())
        val converted = reasoningConverter.convertOptions(merged, "gpt-6.2-astra") as OpenAiChatOptions
        assertEquals("low", converted.reasoningEffort)
    }

    @Test
    fun `caller withoutThinking or token budget suppresses role default withOpenAiReasoningEffort`() {
        val roleDefaults = LlmOptions.withModel("gpt-6.2-astra").withOpenAiReasoningEffort("high")

        val optedOut = LlmOptions().withoutThinking().withDefaultsFrom(roleDefaults)
        assertNull(optedOut.getOpenAiReasoningEffort())
        assertNull((reasoningConverter.convertOptions(optedOut, "gpt-6.2-astra") as OpenAiChatOptions).reasoningEffort)

        val budgeted = LlmOptions().withThinking(Thinking.withTokenBudget(2048)).withDefaultsFrom(roleDefaults)
        assertNull(budgeted.getOpenAiReasoningEffort())
        assertNull((reasoningConverter.convertOptions(budgeted, "gpt-6.2-astra") as OpenAiChatOptions).reasoningEffort)
    }

    @Test
    fun `caller withOpenAiReasoningEffort overrides role default common reasoningEffort`() {
        val roleDefaults = LlmOptions.withModel("gpt-6.2-astra").withReasoningEffort(ReasoningEffort.LOW)
        val merged = LlmOptions().withOpenAiReasoningEffort("high").withDefaultsFrom(roleDefaults)

        val converted = reasoningConverter.convertOptions(merged, "gpt-6.2-astra") as OpenAiChatOptions
        assertEquals("high", converted.reasoningEffort)
    }

    @Test
    fun `extraction-only thinking inherits role default withOpenAiReasoningEffort`() {
        val roleDefaults = LlmOptions.withModel("gpt-6.2-astra").withOpenAiReasoningEffort("medium")
        val merged = LlmOptions().withThinking(Thinking.withExtraction()).withDefaultsFrom(roleDefaults)

        assertEquals("medium", merged.getOpenAiReasoningEffort())
        val converted = reasoningConverter.convertOptions(merged, "gpt-6.2-astra") as OpenAiChatOptions
        assertEquals("medium", converted.reasoningEffort)
    }
}
