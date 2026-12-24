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
 * A [SpringAiNativeThinkingExtractor] for providers that send their reasoning as generations of
 * their own, before the answer or the tool calls. Google GenAI does this when thoughts are
 * included: a Gemini response then has results like these (metadata trimmed).
 *
 * ```json
 * [
 *   { "text": "The user wants the hottest month in Florida...",
 *     "metadata": { "isThought": true, "candidateIndex": 0 } },
 *   { "text": "{\"name\":\"July\",\"temperature\":98}",
 *     "metadata": { "isThought": false, "candidateIndex": 0 } }
 * ]
 * ```
 *
 * With `{ it.metadata["isThought"] == true }` as [reasoning], the first generation becomes a
 * thinking block, and [SpringAiLlmMessageSender] reads the answer from the second. The same check
 * decides both, so a generation is never a thinking block and part of the answer at once.
 *
 * @param reasoning returns true for a generation that holds only reasoning. The provider module
 *        passes it in, so provider details such as the metadata key stay there.
 */
open class ReasoningGenerationThinkingExtractor(
    private val reasoning: (AssistantMessage) -> Boolean,
) : SpringAiNativeThinkingExtractor {

    /** True when [reasoning] says that [output] holds only reasoning. */
    override fun isReasoningGeneration(output: AssistantMessage): Boolean = reasoning(output)

    /**
     * One [ThinkingOrigin.NATIVE] block for each reasoning generation, in the order of the
     * response. A reasoning generation without text gives no block.
     */
    override fun extract(response: ChatResponse): List<ThinkingBlock> =
        response.results
            .map { it.output }
            .filter { isReasoningGeneration(it) }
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
