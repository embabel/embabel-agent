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

import com.embabel.common.core.thinking.ThinkingOrigin
import com.embabel.common.core.thinking.ThinkingTagType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation

class ReasoningGenerationThinkingExtractorTest {

    private val extractor = ReasoningGenerationThinkingExtractor { it.metadata["kind"] == "reasoning" }

    private fun output(text: String, reasoning: Boolean) = AssistantMessage.builder()
        .content(text)
        .properties(if (reasoning) mapOf("kind" to "reasoning") else emptyMap())
        .build()

    @Test
    fun `reasoning generations become native thinking blocks, in order`() {
        val blocks = extractor.extract(
            ChatResponse(
                listOf(
                    Generation(output("first thought", reasoning = true)),
                    Generation(output("the answer", reasoning = false)),
                    Generation(output("second thought", reasoning = true)),
                )
            )
        )

        assertThat(blocks.map { it.content }).containsExactly("first thought", "second thought")
        assertThat(blocks).allSatisfy {
            assertThat(it.origin).isEqualTo(ThinkingOrigin.NATIVE)
            assertThat(it.tagType).isEqualTo(ThinkingTagType.NO_PREFIX)
        }
    }

    @Test
    fun `a blank reasoning generation gives no block`() {
        val blocks = extractor.extract(ChatResponse(listOf(Generation(output(" ", reasoning = true)))))

        assertThat(blocks).isEmpty()
    }

    @Test
    fun `isReasoning is the classifier the extractor was built with`() {
        assertThat(extractor.isReasoningGeneration(output("x", reasoning = true))).isTrue()
        assertThat(extractor.isReasoningGeneration(output("x", reasoning = false))).isFalse()
    }
}
