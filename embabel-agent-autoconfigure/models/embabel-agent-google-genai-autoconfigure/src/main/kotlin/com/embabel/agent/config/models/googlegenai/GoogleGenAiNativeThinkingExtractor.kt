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
 * When thoughts are included, [GoogleGenAiChatModel] makes a generation of each part of Gemini's
 * response, and sets [GoogleGenAiChatModel.THOUGHT_METADATA_KEY] (`isThought`) to true on the
 * thought parts. Those generations become native thinking blocks and are never used as the answer.
 */
internal object GoogleGenAiNativeThinkingExtractor : ReasoningGenerationThinkingExtractor(
    { it.metadata[GoogleGenAiChatModel.THOUGHT_METADATA_KEY] == true },
) {

    /** The metadata key [GoogleGenAiChatModel] puts the candidate of each generation under. */
    private const val CANDIDATE_INDEX = "candidateIndex"

    /**
     * Gemini can split one answer into several text parts. Spring AI makes a generation of each
     * part and gives them all the same `candidateIndex`. So a generation with the answer's
     * `candidateIndex` is the next part of the answer, and its text is added to it. A generation
     * with another `candidateIndex` is a different answer to the same prompt, and is left out.
     */
    override fun continuesAnswer(answer: AssistantMessage, next: AssistantMessage): Boolean =
        answer.metadata[CANDIDATE_INDEX] == next.metadata[CANDIDATE_INDEX]
}
