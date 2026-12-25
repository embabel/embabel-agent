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

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation

/**
 * How [SpringAiAnswerSelector] picks the answer when some generations are reasoning (#1813).
 * Which generations are reasoning is the extractor's call: here a `kind` key marks them.
 */
class SpringAiAnswerSelectorTest {

    private val markedReasoning = ReasoningGenerationThinkingExtractor { it.metadata["kind"] == "reasoning" }

    private fun output(text: String, vararg metadata: Pair<String, Any>) =
        AssistantMessage.builder().content(text).properties(mapOf(*metadata)).build()

    private fun toolCallOutput() = AssistantMessage.builder()
        .content("")
        .toolCalls(listOf(AssistantMessage.ToolCall("call-1", "function", "get_weather", "{}")))
        .build()

    private fun answerOf(
        vararg outputs: AssistantMessage,
        extractor: SpringAiNativeThinkingExtractor = SpringAiNativeThinkingExtractor.NOOP,
    ): AssistantMessage = SpringAiAnswerSelector(extractor).select(ChatResponse(outputs.map { Generation(it) }))

    @Test
    fun `the answer is the first generation that the extractor does not classify as reasoning`() {
        val answer = answerOf(
            output("Let me think about July", "kind" to "reasoning"),
            output("""{"name":"July"}"""),
            extractor = markedReasoning,
        )

        assertThat(answer.text).isEqualTo("""{"name":"July"}""")
    }

    @Test
    fun `reasoning text stays out of a merged tool-call message`() {
        val answer = answerOf(
            output("Let me think about the weather", "kind" to "reasoning"),
            toolCallOutput(),
            extractor = markedReasoning,
        )

        assertThat(answer.toolCalls).hasSize(1)
        assertThat(answer.text).doesNotContain("Let me think")
    }

    @Test
    fun `by default a generation with a signature is reasoning, also in a tool-call turn`() {
        val answer = answerOf(
            output("Let me think about the weather", "signature" to "sig-1"),
            toolCallOutput(),
        )

        assertThat(answer.toolCalls).hasSize(1)
        assertThat(answer.text).doesNotContain("Let me think")
    }

    @Test
    fun `a thought followed by a blank answer gives the blank answer, not the thought`() {
        val answer = answerOf(
            output("Let me think about July", "kind" to "reasoning"),
            output(""),
            extractor = markedReasoning,
        )

        assertThat(answer.text).isBlank()
    }

    @Test
    fun `a response of reasoning only gives a blank answer that keeps the metadata`() {
        val signatures = listOf(byteArrayOf(1, 2))
        val answer = answerOf(
            output("Let me think about July", "kind" to "reasoning", "thoughtSignatures" to signatures),
            extractor = markedReasoning,
        )

        assertThat(answer.text).isBlank()
        assertThat(answer.metadata["thoughtSignatures"]).isSameAs(signatures)
    }

    @Test
    fun `a blank generation before the JSON answer is skipped`() {
        val answer = answerOf(
            output(""),
            output("""{"name":"July"}"""),
        )

        assertThat(answer.text).isEqualTo("""{"name":"July"}""")
    }

    @Test
    fun `generations that continue the answer are joined, others are left out`() {
        val sameCandidate = object : ReasoningGenerationThinkingExtractor({ it.metadata["kind"] == "reasoning" }) {
            override fun continuesAnswer(answer: AssistantMessage, next: AssistantMessage) =
                answer.metadata["candidate"] == next.metadata["candidate"]
        }
        val answer = answerOf(
            output("Let me think about July", "kind" to "reasoning", "candidate" to 0),
            output("""{"name":""", "candidate" to 0),
            output(""""July"}""", "candidate" to 0),
            output("""{"name":"August"}""", "candidate" to 1),
            extractor = sameCandidate,
        )

        assertThat(answer.text).isEqualTo("""{"name":"July"}""")
    }

    @Test
    fun `a response without generations fails`() {
        val selector = SpringAiAnswerSelector(SpringAiNativeThinkingExtractor.NOOP)

        assertThatThrownBy { selector.select(ChatResponse(emptyList())) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("no generations")
    }
}
