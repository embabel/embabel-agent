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
package com.embabel.agent.spi.loop

/**
 * Finish reasons that mean the model stopped before it finished its answer.
 *
 * Providers report them in their own words, so they are compared ignoring case.
 */
object FinishReasons {

    private val STOPPED_EARLY = setOf(
        // Output token limit: OpenAI, Mistral, Ollama, OpenAI-compatible servers
        "length",
        // Output token limit: Anthropic, Bedrock, Gemini
        "max_tokens",
        // Refused or filtered: Anthropic, OpenAI, Bedrock, Gemini
        "refusal",
        "content_filter",
        "content_filtered",
        "guardrail_intervened",
        "safety",
        // Anthropic strict tools or native structured output: discard the response
        "schema_enforcement_failed",
        // Other incomplete response: embabel OpenAiResponsesChatModel
        "incomplete",
    )

    /**
     * Whether [finishReason] means the response stopped early, so its tool calls must not run.
     */
    @JvmStatic
    fun isStoppedEarly(finishReason: String?): Boolean =
        finishReason != null && finishReason.lowercase() in STOPPED_EARLY
}
