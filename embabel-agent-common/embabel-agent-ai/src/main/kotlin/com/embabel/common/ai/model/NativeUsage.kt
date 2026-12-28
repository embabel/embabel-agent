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
package com.embabel.common.ai.model

import kotlin.jvm.internal.DefaultConstructorMarker

/**
 * Billable token counts of one or more LLM calls, as the provider reported them.
 * Provider adapters fill it per call, before Spring AI merges usage, so no token kind is lost.
 * The kinds are disjoint: prompt tokens are [inputTokens] plus every cache count.
 *
 * @param inputTokens input tokens neither read from nor written to the prompt cache
 * @param outputTokens all output tokens, including [thinkingTokens]
 * @param cacheReadInputTokens input tokens read from the prompt cache
 * @param cacheWriteInputTokens input tokens written to the prompt cache at the short TTL (Anthropic 5m, OpenAI 30m)
 * @param cacheWriteLongInputTokens input tokens written at the long TTL (Anthropic 1h, OpenAI 12h)
 * @param cacheWriteUnknownTtlInputTokens writes with no TTL split; priced at the higher write rate
 * @param thinkingTokens reasoning tokens, already counted in [outputTokens]
 */
data class NativeUsage @JvmOverloads constructor(
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val cacheReadInputTokens: Int = 0,
    val cacheWriteInputTokens: Int = 0,
    val cacheWriteLongInputTokens: Int = 0,
    val thinkingTokens: Int = 0,
    val cacheWriteUnknownTtlInputTokens: Int = 0,
) {

    /** Keeps Kotlin's default-argument bridge of the six-count constructor; omitted counts already arrive as 0. */
    @Suppress("UNUSED_PARAMETER")
    @Deprecated("Binary compatibility only", level = DeprecationLevel.HIDDEN)
    constructor(
        inputTokens: Int, outputTokens: Int, cacheReadInputTokens: Int, cacheWriteInputTokens: Int,
        cacheWriteLongInputTokens: Int, thinkingTokens: Int, mask: Int, marker: DefaultConstructorMarker?,
    ) : this(inputTokens, outputTokens, cacheReadInputTokens, cacheWriteInputTokens, cacheWriteLongInputTokens, thinkingTokens, 0)

    /** Keeps the original copy and copy$default descriptors for already compiled clients. */
    @JvmName("copy")
    internal fun copyLegacy(
        inputTokens: Int = this.inputTokens, outputTokens: Int = this.outputTokens,
        cacheReadInputTokens: Int = this.cacheReadInputTokens, cacheWriteInputTokens: Int = this.cacheWriteInputTokens,
        cacheWriteLongInputTokens: Int = this.cacheWriteLongInputTokens, thinkingTokens: Int = this.thinkingTokens,
    ): NativeUsage = copy(inputTokens, outputTokens, cacheReadInputTokens, cacheWriteInputTokens,
        cacheWriteLongInputTokens, thinkingTokens, cacheWriteUnknownTtlInputTokens)

    val totalCacheWriteInputTokens: Int
        get() = cacheWriteInputTokens + cacheWriteLongInputTokens + cacheWriteUnknownTtlInputTokens

    val promptTokens: Int
        get() = inputTokens + cacheReadInputTokens + totalCacheWriteInputTokens

    operator fun plus(other: NativeUsage): NativeUsage = NativeUsage(
        inputTokens = inputTokens + other.inputTokens,
        outputTokens = outputTokens + other.outputTokens,
        cacheReadInputTokens = cacheReadInputTokens + other.cacheReadInputTokens,
        cacheWriteInputTokens = cacheWriteInputTokens + other.cacheWriteInputTokens,
        cacheWriteLongInputTokens = cacheWriteLongInputTokens + other.cacheWriteLongInputTokens,
        thinkingTokens = thinkingTokens + other.thinkingTokens,
        cacheWriteUnknownTtlInputTokens = cacheWriteUnknownTtlInputTokens + other.cacheWriteUnknownTtlInputTokens,
    )
}
