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
package com.embabel.agent.anthropic

import com.anthropic.models.messages.OutputConfig
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

/**
 * Outcome of [ClaudeCapabilities.resolveThinking]: what the converter should send
 * for the thinking field given this model and the requested budget.
 */
sealed class ThinkingMode {
    /**
     * Claude 5.1+ without a thinking budget: omit the thinking field entirely, so Anthropic's
     * adaptive default applies. Also used when the caller opted out on a model that rejects
     * thinking.type="disabled" (see [ClaudeCapabilities.Companion.rejectsThinkingDisabled]).
     */
    data object Omit : ThinkingMode()

    /**
     * Old models without a thinking budget, or an explicit opt-out on a model that accepts it
     * (e.g. Claude Haiku 5.5, see [ClaudeCapabilities.Companion.rejectsThinkingDisabled]): send thinking.type="disabled".
     */
    data object Disabled : ThinkingMode()

    /**
     * Claude ≥4.7: adaptive thinking. The model decides when and how much to think.
     * [effort] maps the user's budget hint to LOW/MEDIUM/HIGH/XHIGH/MAX effort.
     *
     * [ThinkingConfigAdaptive.Display] controls how thinking content is surfaced in the response.
     * It is always set to [ThinkingConfigAdaptive.Display.SUMMARIZED] — the only option that
     * returns visible reasoning. The default on 5.x is `OMITTED` (empty thinking fields), so
     * SUMMARIZED must be set explicitly. The returned text is a summarized representation of the
     * actual chain of thought; the full reasoning is encrypted in the "signature" field.
     *
     * Billing comes from usage.output_tokens_details.thinking_tokens, not the summary length.
     */
    data class Adaptive(val effort: OutputConfig.Effort) : ThinkingMode()

    /**
     * User provided an explicit token budget → send "thinking": {"type": "enabled", "budget_tokens": N}.
     * Works on all Claude versions including 5.x.
     */
    data class BudgetBased(val budgetTokens: Long) : ThinkingMode()
}

/**
 * Derives API capability flags from a Claude model ID string.
 *
 * Version is encoded as major * 10 + minor, parsed from the last one or two 1–2-digit numeric
 * segments of the model ID; a missing minor is zero. Date-snapshot suffixes are ignored:
 *   "claude-sonnet-4-5"          → 45
 *   "claude-sonnet-4-5-20250929" → 45  (date suffix stripped)
 *   "claude-fable-5-1"           → 51
 *   "claude-opus-5"              → 50
 * An unrecognised model ID yields version 0 — treated as an old model that accepts
 * the disabled flag and temperature/topP/topK sampling parameters.
 * Capabilities depend on the version only; the family exceptions are resolved by model ID
 * in [Companion.rejectsThinkingDisabled].
 */
data class ClaudeCapabilities(val version: Int) {

    /** Claude ≥4.7 uses the adaptive thinking API — reserved for Thinking.adaptive() (not yet exposed). */
    val usesAdaptiveThinking: Boolean = version >= 47

    /**
     * Generation rule: Claude 5.1+ rejects thinking.type="disabled" with HTTP 400 — the "thinking" key must be
     * omitted entirely. The Haiku family is the exception (Haiku 5.5 accepts it at effort high or below); the
     * version alone cannot tell, so callers holding a model ID use [Companion.rejectsThinkingDisabled].
     */
    val rejectsThinkingDisabled: Boolean = version >= 51

    /**
     * Claude <4.7 accepts temperature, topP and topK. Claude ≥4.7 rejects non-default values of
     * all three on every request, whatever the thinking mode.
     */
    val acceptsSampling: Boolean = version < 47

    /**
     * Resolves the thinking configuration to send for a given token budget when the caller did not
     * explicitly opt out. An explicit opt-out is resolved by the converter against [Companion.rejectsThinkingDisabled].
     *
     * @param budget null — thinking not requested (not enabled or no budget set); non-null positive Int — requested token budget.
     * @return the [ThinkingMode] the converter should act on.
     */
    fun resolveThinking(budget: Int?): ThinkingMode = when {
        budget == null && rejectsThinkingDisabled -> ThinkingMode.Omit
        // Claude 5.1+: send no "thinking" key in the request JSON at all, so Anthropic's adaptive default applies.
        // Most 5.1+ models reject "thinking": {"type": "disabled"} with HTTP 400; Haiku accepts it,
        // but only an explicit opt-out sends it there.

        budget == null                            -> ThinkingMode.Disabled
        // Claude ≤5.0: send "thinking": {"type": "disabled"} in the request JSON.
        // These models require the field to confirm thinking is intentionally off.

        usesAdaptiveThinking                      -> ThinkingMode.Adaptive(mapBudgetToEffort(budget))
        // Claude ≥4.7: thinkingEnabled(budget_tokens) is rejected by 5.x with HTTP 400.
        // Map budget to effort; thinkingAdaptive() (no Display) returns full thinking blocks.

        else                                      -> ThinkingMode.BudgetBased(budget.toLong())
        // Claude ≤4.6: send "thinking": {"type": "enabled", "budget_tokens": N}.
    }

    companion object {

        // \d{1,2} caps each component at 2 digits so a date suffix like -20250929 is never mistaken for a version.
        // (?:-\d+)? absorbs the optional date suffix (e.g. claude-sonnet-4-5-20250929 → major=4, minor=5).
        private val VERSION_REGEX = Regex("""(\d{1,2})-(\d{1,2})(?:-\d+)?$""")

        // IDs with a major number only, such as claude-opus-5 or claude-sonnet-4-20250514.
        // The "claude-<family>-" prefix keeps other trailing numbers from being read as a version.
        private val MAJOR_ONLY_REGEX = Regex("""claude-[a-z]+-(\d{1,2})(?:-\d{8})?$""")

        // Fable 5 and Mythos 5 reject thinking.type="disabled", unlike Opus 5 and Sonnet 5.
        private val ALWAYS_THINKS_REGEX = Regex("""claude-(?:fable|mythos)-5(?:-\d{8})?$""")

        fun of(model: String): ClaudeCapabilities {
            val match = VERSION_REGEX.find(model) ?: MAJOR_ONLY_REGEX.find(model)
            val version = if (match != null) {
                val major = match.groupValues[1].toInt()
                val minor = match.groupValues.getOrNull(2)?.toInt() ?: 0
                major * 10 + minor
            } else {
                0
            }
            return ClaudeCapabilities(version)
        }

        /** Effort starts at Claude 4.6; Opus 4.5 is the only 4.5 model that supports it. */
        internal fun supportsEffort(model: String): Boolean {
            val version = of(model).version
            // shortcut: versionless IDs stay permissive; add an ID exception if Anthropic ships one without effort support.
            return version == 0 || version >= 46 || (version == 45 && model.contains("-opus-"))
        }

        /**
         * [ClaudeCapabilities.rejectsThinkingDisabled] with the family exceptions applied: Haiku accepts
         * thinking.type="disabled" where its 5.1+ siblings reject it, though only at effort high or below;
         * Fable 5 and Mythos 5 reject it although their version is below 5.1.
         */
        internal fun rejectsThinkingDisabled(model: String): Boolean =
            (of(model).rejectsThinkingDisabled && !model.contains("haiku")) ||
                    ALWAYS_THINKS_REGEX.containsMatchIn(model)

        /**
         * Thinking configuration for [model] when the caller did not explicitly opt out, with the family
         * exceptions applied. Use this instead of the instance method when a model ID is at hand.
         */
        fun resolveThinking(model: String, budget: Int?): ThinkingMode =
            // Without a budget, a model that rejects "disabled" must get no thinking field. The version
            // alone does not say that about Fable 5 and Mythos 5.
            if (budget == null && rejectsThinkingDisabled(model)) ThinkingMode.Omit
            else of(model).resolveThinking(budget)

        private val logger = LoggerFactory.getLogger(ClaudeCapabilities::class.java)

        /** Anthropic's default temperature. A model that rejects sampling uses it anyway, so it is never reported. */
        private const val DEFAULT_TEMPERATURE = 1.0

        /** Keyed by model and dropped parameter names, not values, so varying a value per request cannot grow it. */
        internal val warnedIgnoredSampling = ConcurrentHashMap.newKeySet<String>()

        /**
         * Logs which sampling values a Claude ≥4.7 model will not get. Callers drop them and still make the
         * call, because failing a request over a temperature or topP setting would be worse for the caller.
         * Logs once per model and combination of dropped names; unset values and the default temperature
         * are never reported.
         */
        fun warnAboutIgnoredSampling(model: String, temperature: Double?, topP: Double?, topK: Int?) {
            val ignored = listOfNotNull(
                temperature?.takeIf { it != DEFAULT_TEMPERATURE }?.let { "temperature" to it }, // skip the default
                topP?.let { "topP" to it },
                topK?.let { "topK" to it },
            )
            if (ignored.isNotEmpty() && warnedIgnoredSampling.add("$model|${ignored.joinToString(",") { it.first }}")) {
                logger.warn(
                    "Model '{}' rejects sampling parameters, so the following are ignored rather than sent: {}",
                    model,
                    ignored.joinToString(", ") { "${it.first}=${it.second}" },
                )
            }
        }

        fun mapBudgetToEffort(budget: Int): OutputConfig.Effort = when {
            budget < 1024  -> OutputConfig.Effort.LOW
            budget < 4096  -> OutputConfig.Effort.MEDIUM
            budget < 16384 -> OutputConfig.Effort.HIGH
            budget < 32768 -> OutputConfig.Effort.XHIGH
            else           -> OutputConfig.Effort.MAX
        }
    }
}
