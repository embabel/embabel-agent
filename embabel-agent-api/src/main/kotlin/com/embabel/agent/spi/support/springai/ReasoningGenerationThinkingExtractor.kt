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
import com.embabel.common.core.thinking.ThinkingOrigin
import com.embabel.common.core.thinking.ThinkingTagType
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.ChatResponse

/**
 * A [SpringAiNativeThinkingExtractor] for providers that return their reasoning as generations
 * of their own, next to the answer or the tool calls (for example Google GenAI with thoughts
 * included). One classifier decides both which generations become thinking blocks and which
 * generations [SpringAiLlmMessageSender] skips when it selects the answer.
 *
 * @param reasoning true for a generation that holds only reasoning. Provider details, such as
 *        the metadata key that marks it, stay in the provider module that supplies this.
 */
open class ReasoningGenerationThinkingExtractor(
    private val reasoning: (AssistantMessage) -> Boolean,
) : SpringAiNativeThinkingExtractor {

    override fun isReasoning(output: AssistantMessage): Boolean = reasoning(output)

    override fun extract(response: ChatResponse): List<ThinkingBlock> =
        response.results
            .map { it.output }
            .filter { isReasoning(it) }
            .mapNotNull { it.text?.takeIf(String::isNotBlank) }
            .map {
                ThinkingBlock(
                    content = it,
                    tagType = ThinkingTagType.NO_PREFIX,
                    tagValue = "",
                    origin = ThinkingOrigin.NATIVE,
                )
            }
}
