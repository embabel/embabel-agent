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

import com.embabel.agent.spi.support.springai.ReasoningGenerationThinkingExtractor
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.google.genai.GoogleGenAiChatModel

/**
 * With thoughts included, [GoogleGenAiChatModel] returns one generation per response part and
 * marks each thought part with [GoogleGenAiChatModel.THOUGHT_METADATA_KEY]. Those parts are the
 * model's reasoning: they become native thinking blocks and are never taken as the answer.
 */
internal object GoogleGenAiNativeThinkingExtractor : ReasoningGenerationThinkingExtractor(
    { it.metadata[GoogleGenAiChatModel.THOUGHT_METADATA_KEY] == true },
) {

    /** The metadata key [GoogleGenAiChatModel] puts the candidate of each generation under. */
    private const val CANDIDATE_INDEX = "candidateIndex"

    /**
     * The text parts of one candidate make one answer, joined as the Google GenAI SDK's own
     * `GenerateContentResponse.text()` joins them. Parts of another candidate are left out.
     */
    override fun continuesAnswer(answer: AssistantMessage, next: AssistantMessage): Boolean =
        answer.metadata[CANDIDATE_INDEX] == next.metadata[CANDIDATE_INDEX]
}
