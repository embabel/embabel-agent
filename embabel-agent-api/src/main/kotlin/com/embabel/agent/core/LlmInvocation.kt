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
package com.embabel.agent.core

import com.embabel.agent.api.common.ToolsStats
import com.embabel.common.ai.model.LlmMetadata
import com.embabel.common.core.types.Timed
import com.embabel.common.core.types.Timestamped
import org.springframework.ai.chat.metadata.DefaultUsage
import java.time.Duration
import java.time.Instant

/**
 * History of LLM invocations made during an agent process.
 *
 * Methods on this interface report LLM-only figures.
 * For the aggregate including other invocation types (e.g. embeddings),
 * see [AgentProcess.totalCost], [AgentProcess.totalUsage], etc.
 */
interface LlmInvocationHistory {

    val llmInvocations: List<LlmInvocation>

    val toolsStats: ToolsStats

    fun cost(): Double {
        return llmInvocations.sumOf { it.cost() }
    }

    /**
     * Distinct list of LLMs used, sorted by name.
     */
    fun modelsUsed(): List<LlmMetadata> {
        return llmInvocations.map { it.llmMetadata }
            .distinctBy { it.name }
            .sortedBy { it.name }
    }

    /**
     * Note that this is not apples to apples: The usage
     * may be across different LLMs, and the cost may be different.
     * Cost will correctly reflect this.
     * Look in the list for more details about what tokens were spent where.
     */
    fun usage(): Usage =
        llmInvocations.fold(Usage(0, 0, null)) { total, invocation -> total + invocation.usage }

    /** True when any call's cost is an upper-bound estimate ([LlmInvocation.costEstimated]). */
    fun anyCostEstimated(): Boolean = llmInvocations.any { it.costEstimated }

    /** Names of LLMs called without a price, whose calls [cost] counts as $0. */
    fun unpricedLlmModels(): Set<String> =
        llmInvocations.filter { !it.costKnown }.map { it.llmMetadata.name }.toSet()

    /** Total LLM call count. Default = own; overridable for subtree aggregation. */
    fun llmInvocationCount(): Int = llmInvocations.size

    fun costInfoString(verbose: Boolean): String {
        val usage = usage()
        return formatInvocationSummary(
            label = "LLMs",
            modelNames = modelsUsed().map { it.name },
            callCount = llmInvocationCount(),
            promptTokens = usage.promptTokens ?: 0,
            completionTokens = usage.completionTokens,
            estimated = anyCostEstimated(),
            unpricedModels = unpricedLlmModels().sorted(),
            cost = cost(),
            verbose = verbose,
        )
    }
}

/**
 * Invocation we made to an LLM
 * @param agentName name of the agent, if known
 */
data class LlmInvocation(
    val llmMetadata: LlmMetadata,
    val usage: Usage,
    val agentName: String? = null,
    override val timestamp: Instant,
    override val runningTime: Duration,
) : Timestamped, Timed {

    /**
     * True when [cost] is an upper bound rather than exact, such as Anthropic stream cache writes of unknown TTL.
     * False for an unpriced call: its $0 is not a bound.
     */
    val costEstimated: Boolean
        get() = costKnown && (usage.billableUsage?.cacheWriteUnknownTtlInputTokens ?: 0) > 0

    /** False when the model has no price, so [cost] counts this call as $0. */
    val costKnown: Boolean
        get() = llmMetadata.pricingModel != null

    /**
     * Dollar cost of this interaction. [Usage.billableUsage] travels as the Spring AI native usage,
     * so a [com.embabel.common.ai.model.PricingModel] that overrides `costOf(Usage)` still prices every call.
     */
    fun cost(): Double = llmMetadata.pricingModel?.costOf(
        DefaultUsage(
            usage.promptTokens ?: 0,
            usage.completionTokens ?: 0,
            (usage.promptTokens ?: 0) + (usage.completionTokens ?: 0),
            usage.billableUsage,
            usage.cacheReadInputTokens?.toLong(),
            usage.cacheWriteInputTokens?.toLong(),
        )
    ) ?: 0.0
}
