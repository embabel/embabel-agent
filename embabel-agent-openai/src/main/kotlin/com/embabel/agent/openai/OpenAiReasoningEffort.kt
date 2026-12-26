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
@file:JvmName("OpenAiReasoningEffort")

package com.embabel.agent.openai

import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.OptionsConverter
import com.embabel.common.ai.model.ReasoningEffort
import com.embabel.common.ai.model.spi.InternalExtensionApi
import org.jetbrains.annotations.ApiStatus
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.openai.OpenAiChatOptions

private const val OPENAI_REASONING_EFFORT_EXTENSION = "openai.reasoningEffort"

/**
 * Set an OpenAI-specific reasoning effort string without changing other LLM options.
 *
 * On the same [LlmOptions], this overrides the common [LlmOptions.reasoningEffort]; use it for a
 * provider-specific value that [ReasoningEffort] does not model. When options are merged with role
 * defaults via [LlmOptions.withDefaultsFrom], an explicit caller choice ([LlmOptions.withReasoningEffort],
 * [withOpenAiReasoningEffort], [LlmOptions.withoutThinking], or a thinking budget) takes precedence
 * over a role default.
 */
@OptIn(InternalExtensionApi::class)
fun LlmOptions.withOpenAiReasoningEffort(effort: String): LlmOptions =
    withExtension(OPENAI_REASONING_EFFORT_EXTENSION, effort)

/** Return the OpenAI-specific reasoning effort, or null when the provider default applies. */
@OptIn(InternalExtensionApi::class)
fun LlmOptions.getOpenAiReasoningEffort(): String? =
    getExtension(OPENAI_REASONING_EFFORT_EXTENSION)

/**
 * Copies the configured reasoning effort onto [OpenAiChatOptions] produced by [delegate].
 *
 * Wraps converters for endpoints that accept `reasoning.effort` / `reasoning_effort` — OpenAI's own
 * Responses and Chat Completions endpoints, plus OpenAI-compatible providers that opt in (such as
 * LM Studio and Docker Model Runner; see `OpenAiCompatibleModelFactory.openAiCompatibleLlm`).
 * [withOpenAiReasoningEffort] takes precedence over the common [LlmOptions.reasoningEffort] when
 * both are present on [options].
 */
@ApiStatus.Internal
data class OpenAiReasoningEffortOptionsConverter(private val delegate: OptionsConverter) : OptionsConverter {

    override fun convertOptions(options: LlmOptions, model: String): ChatOptions {
        val converted = delegate.convertOptions(options, model)
        val commonEffort = options.reasoningEffort?.value
        val effort = options.getOpenAiReasoningEffort() ?: commonEffort ?: return converted
        return (converted as? OpenAiChatOptions)?.mutate()?.reasoningEffort(effort)?.build() ?: converted
    }
}
