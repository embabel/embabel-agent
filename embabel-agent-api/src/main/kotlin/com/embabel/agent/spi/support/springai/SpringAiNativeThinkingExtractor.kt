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

import com.embabel.common.core.thinking.ThinkingBlock
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.ChatResponse

/**
 * SPI for extracting native thinking blocks from a Spring AI [ChatResponse].
 *
 * Providers that expose reasoning natively (e.g. Anthropic thinking blocks,
 * OpenAI reasoningContent) wire a concrete implementation; others use [NOOP].
 *
 * Follows the same injected-collaborator pattern as [SpringAiNativeStructuredOutputConfigurer].
 */
fun interface SpringAiNativeThinkingExtractor {

    fun extract(response: ChatResponse): List<ThinkingBlock>

    /**
     * Whether [output] is a generation that holds only the model's reasoning.
     * [SpringAiLlmMessageSender] never takes such a generation as the answer, and leaves its
     * text out when it merges the generations of a tool-call turn.
     *
     * The default recognises the separate reasoning generation that Anthropic models returned
     * through Spring AI 1.x, by its `signature` metadata. Providers that mark reasoning
     * generations differently override this, for example with [ReasoningGenerationThinkingExtractor].
     *
     * A provider that attaches its reasoning as metadata of the answer generation itself must
     * return false here, or the answer is skipped. [extract] can still return that reasoning as
     * native thinking blocks when no generation is classified as reasoning.
     */
    fun isReasoning(output: AssistantMessage): Boolean = output.metadata.containsKey("signature")

    /**
     * Whether [next], a later generation that is not reasoning, continues the answer that
     * [answer] starts. Some providers split one answer over several generations: their text is
     * joined to the answer in order. The default is false, so the answer is one generation.
     */
    fun continuesAnswer(answer: AssistantMessage, next: AssistantMessage): Boolean = false

    companion object {
        val NOOP = SpringAiNativeThinkingExtractor { emptyList() }
    }
}
