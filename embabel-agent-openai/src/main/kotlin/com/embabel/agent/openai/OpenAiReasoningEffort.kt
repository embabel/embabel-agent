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

import com.embabel.agent.api.models.OpenAiModels
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.OptionsConverter
import com.embabel.common.ai.model.ReasoningEffort
import com.embabel.common.ai.model.spi.InternalExtensionApi
import org.jetbrains.annotations.ApiStatus
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.openai.OpenAiChatOptions
import java.util.Locale

private const val OPENAI_REASONING_EFFORT_EXTENSION = "openai.reasoningEffort"

/**
 * Set the OpenAI reasoning effort without changing other LLM options. Takes precedence over
 * [LlmOptions.reasoningEffort] (including when merged from role defaults via [LlmOptions.withDefaultsFrom],
 * since extensions merge independently of the neutral effort); use this for an OpenAI-specific level
 * that [ReasoningEffort] lacks.
 */
@OptIn(InternalExtensionApi::class)
fun LlmOptions.withOpenAiReasoningEffort(effort: String): LlmOptions =
    withExtension(OPENAI_REASONING_EFFORT_EXTENSION, effort)

/** Return the OpenAI reasoning effort, or null when the provider default applies. */
@OptIn(InternalExtensionApi::class)
fun LlmOptions.getOpenAiReasoningEffort(): String? =
    getExtension(OPENAI_REASONING_EFFORT_EXTENSION)

/**
 * Adds the configured reasoning effort to what [delegate] converts. Wraps only converters for
 * servers known to accept the field - OpenAI's own endpoint, and the OpenAI-compatible providers
 * that opt in (see `OpenAiCompatibleModelFactory.openAiCompatibleLlm`): other compatible servers
 * share the delegates and may reject it.
 *
 * Precedence and compatibility rules:
 * - An explicit [withOpenAiReasoningEffort] value wins over [LlmOptions.reasoningEffort] (even when
 *   inherited through role default merging) and is forwarded verbatim.
 * - [ReasoningEffort.MAX] is rejected with [UnsupportedOperationException] because OpenAI only offers
 *   levels up to `xhigh`.
 * - Non-reasoning OpenAI GPT-4 and GPT-3.5 models (e.g. `gpt-4.1`, `gpt-4o`) omit the neutral effort
 *   so role-level defaults do not trigger HTTP 400 errors.
 */
@ApiStatus.Internal
data class OpenAiReasoningEffortOptionsConverter(private val delegate: OptionsConverter) : OptionsConverter {

    override fun convertOptions(options: LlmOptions, model: String): ChatOptions {
        val converted = delegate.convertOptions(options, model)
        val explicitOpenAiEffort = options.getOpenAiReasoningEffort()
        val effort = if (explicitOpenAiEffort != null) {
            explicitOpenAiEffort
        } else {
            val neutralEffort = options.reasoningEffort ?: return converted
            if (neutralEffort == ReasoningEffort.MAX) {
                throw UnsupportedOperationException(
                    "Reasoning effort MAX is unsupported on OpenAI model '$model': OpenAI supports levels up to xhigh",
                )
            }
            if (!supportsNeutralReasoningEffort(model)) {
                return converted
            }
            neutralEffort.value
        }
        return (converted as? OpenAiChatOptions)?.mutate()?.reasoningEffort(effort)?.build() ?: converted
    }

    private fun supportsNeutralReasoningEffort(model: String): Boolean {
        val catalogEntry = OpenAiCompatibleModelFactory.catalogDefinitionFor(OpenAiModels.PROVIDER, model)
        if (catalogEntry != null) {
            return catalogEntry.specialHandling?.usesMaxCompletionTokens == true
        }
        val normalized = model.trim().lowercase(Locale.ROOT).removePrefix("ft:")
        return !(normalized.startsWith("gpt-4") ||
            normalized.startsWith("gpt-3.5") ||
            normalized.startsWith("chatgpt-4o"))
    }
}
