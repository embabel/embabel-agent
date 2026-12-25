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

import com.embabel.common.util.loggerFor
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.ChatResponse

/**
 * Picks the answer that [SpringAiLlmMessageSender] returns from the generations of a [ChatResponse].
 *
 * Some providers send their reasoning as generations of their own, next to the answer. Gemini
 * with thoughts included, for example, returns results like these (metadata trimmed):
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
 * Anthropic does the same with the answer first: after it, Spring AI adds a generation for each
 * thinking block, marked by a `signature` key in its metadata.
 *
 * [SpringAiNativeThinkingExtractor.isReasoningGeneration] tells them apart, so how a provider
 * marks its reasoning stays in that provider's extractor. In the example, the first generation is
 * reasoning, which the extractor returns as a thinking block. The second is the answer:
 * JacksonOutputConverter parses its text into the typed result.
 */
internal class SpringAiAnswerSelector(
    private val nativeThinkingExtractor: SpringAiNativeThinkingExtractor,
) {

    private val logger = loggerFor<SpringAiAnswerSelector>()

    /**
     * The answer of [response].
     *
     * @throws IllegalStateException if [response] has no generations
     */
    fun select(response: ChatResponse): AssistantMessage {
        // The answer is picked in this order, and the first step that applies wins:
        //   [A0] No generations: fail, as there is nothing to read.
        //   [A1] A generation has tool calls: one message with all the tool calls, the text of the
        //        generations that are not reasoning, and the metadata of every generation. Some
        //        Bedrock models put the tool calls in a later generation, and Gemini needs its
        //        thoughtSignatures back in the next request.
        //   [A2] The answer: the first generation with text that is not reasoning, joined with the
        //        later generations that continue it (Gemini can split one answer into parts). If no
        //        such generation has text, the first one that is not reasoning, which is blank.
        //   [A3] Only reasoning came back, for example when the model ran out of output tokens while
        //        thinking: a blank answer that keeps the metadata. The tool loop's EmptyResponsePolicy
        //        then sees an empty turn, instead of the thought being parsed as the answer.
        check(response.results.isNotEmpty()) {                       // [A0]
            "ChatResponse has no generations (model returned no content blocks)"
        }
        return findGenerationWithToolCalls(response)                  // [A1]
            ?: findAnswer(response)                                   // [A2]
            ?: blankAnswer(response)                                  // [A3]
    }

    /**
     * Find the best generation to use from the response.
     *
     * Some providers (e.g., Bedrock) may return multiple generations where
     * the first is empty and a subsequent one contains tool calls.
     *
     * Strategy:
     * 1. Collect all tool calls from all generations
     * 2. Collect the text content of all generations that are not reasoning
     * 3. If there are tool calls, create a merged AssistantMessage with all tool calls and combined text
     * 4. If no tool calls, return null to fall back to [findAnswer]
     *
     * This ensures we don't lose valuable content (text or tool calls) from any generation.
     *
     * @return A merged AssistantMessage with all tool calls and text, or null if no tool calls found
     */
    private fun findGenerationWithToolCalls(response: ChatResponse): AssistantMessage? {
        val allOutputs = response.results.map { it.output }

        // Collect all tool calls from all generations
        val allToolCalls = allOutputs
            .flatMap { it.toolCalls ?: emptyList() }

        if (allToolCalls.isEmpty()) {
            return null // No tool calls found, let caller use findAnswer
        }

        // Collect all metadata from all generations
        val allMetaData = mergedMetadata(allOutputs)

        // Collect all non-empty text from all generations, except reasoning: that reaches the
        // caller as thinking blocks, and must not become part of the answer. Metadata above is
        // still merged from every generation, so provider state such as thoughtSignatures is kept.
        val allText = allOutputs
            .filterNot { nativeThinkingExtractor.isReasoningGeneration(it) }
            .mapNotNull { it.text?.takeIf { text -> text.isNotBlank() } }
            .joinToString("\n")

        // Log if we're merging content from multiple generations
        val generationsWithToolCalls = allOutputs.count { !it.toolCalls.isNullOrEmpty() }
        val generationsWithText = allOutputs.count { !it.text.isNullOrBlank() }
        if (generationsWithToolCalls > 1 || generationsWithText > 1) {
            logger.debug(
                "Merging content from multiple generations: {} with tool calls, {} with text",
                generationsWithToolCalls,
                generationsWithText
            )
        }

        return AssistantMessage.builder()
            .content(allText)
            .toolCalls(allToolCalls)
            .properties(allMetaData)
            .build()
    }

    /**
     * The answer of a response without tool calls: the first generation with text that is not
     * reasoning, joined with the later generations that
     * [SpringAiNativeThinkingExtractor.continuesAnswer] says continue it. If no such generation has
     * text, the first one that is not reasoning.
     *
     * @return the answer, or null if every generation is reasoning
     */
    private fun findAnswer(response: ChatResponse): AssistantMessage? {
        val answers = response.results.map { it.output }.filterNot { nativeThinkingExtractor.isReasoningGeneration(it) }
        val start = answers.indexOfFirst { !it.text.isNullOrBlank() }
        if (start < 0) {
            return answers.firstOrNull()
        }
        val first = answers[start]
        val parts = listOf(first) + answers.drop(start + 1).filter { nativeThinkingExtractor.continuesAnswer(first, it) }
        if (parts.size == 1) {
            return first
        }
        return AssistantMessage.builder()
            .content(parts.joinToString("") { it.text.orEmpty() })
            .properties(first.metadata)
            .build()
    }

    /**
     * A blank answer for a response of reasoning only, for example from a model that ran out of
     * output tokens while thinking. It keeps the metadata of every generation, so provider state
     * such as thoughtSignatures is not lost.
     */
    private fun blankAnswer(response: ChatResponse): AssistantMessage =
        AssistantMessage.builder()
            .content("")
            .properties(mergedMetadata(response.results.map { it.output }))
            .build()

    private fun mergedMetadata(outputs: List<AssistantMessage>): Map<String, Any> =
        outputs
            .mapNotNull { it.metadata }
            .fold(emptyMap()) { acc, metadata -> acc + metadata }
}
