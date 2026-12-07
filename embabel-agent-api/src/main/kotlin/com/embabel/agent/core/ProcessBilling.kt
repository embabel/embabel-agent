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

import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import com.embabel.common.ai.model.EmbeddingServiceMetadata
import com.embabel.common.ai.model.LlmMetadata
import com.embabel.common.ai.model.ModelMetadata
import com.fasterxml.jackson.annotation.JsonIgnore

/**
 * Serializable, versioned snapshot of a process's own billing state.
 *
 * Captures the totals, caveats, and warning history needed to preserve spend and
 * budget enforcement across persistence boundaries without serializing full
 * invocation lists.
 */
data class BillingState(
    val version: Int = CURRENT_VERSION,
    val llmCost: Double = 0.0,
    val embeddingCost: Double = 0.0,
    val costEstimated: Boolean = false,
    val unpricedLlmModels: Set<String> = emptySet(),
    val unpricedEmbeddingModels: Set<String> = emptySet(),
    val warnedModels: Set<String> = emptySet(),
) {
    init {
        require(version in 1..CURRENT_VERSION) {
            "Unsupported billing state version: $version (supported: 1..$CURRENT_VERSION)"
        }
        require(llmCost.isFinite() && llmCost >= 0.0) {
            "llmCost must be finite and non-negative, got $llmCost"
        }
        require(embeddingCost.isFinite() && embeddingCost >= 0.0) {
            "embeddingCost must be finite and non-negative, got $embeddingCost"
        }
    }

    @get:JsonIgnore
    val totalCost: Double
        get() = llmCost + embeddingCost

    @get:JsonIgnore
    val unpricedModels: Set<String>
        get() = unpricedLlmModels + unpricedEmbeddingModels

    @get:JsonIgnore
    val hasUnpricedModels: Boolean
        get() = unpricedLlmModels.isNotEmpty() || unpricedEmbeddingModels.isNotEmpty()

    companion object {
        const val CURRENT_VERSION: Int = 1

        @JvmStatic
        val EMPTY: BillingState = BillingState()
    }
}

/**
 * Point-in-time roll-up of billing totals for a process or process subtree.
 */
data class BillingTotals(
    val llmCost: Double = 0.0,
    val embeddingCost: Double = 0.0,
    val llmUsage: Usage = Usage(0, 0, null),
    val embeddingUsage: Usage = Usage(0, null, null),
    val llmInvocationCount: Int = 0,
    val embeddingInvocationCount: Int = 0,
    val costEstimated: Boolean = false,
    val unpricedLlmModels: Set<String> = emptySet(),
    val unpricedEmbeddingModels: Set<String> = emptySet(),
) {
    val totalCost: Double
        get() = llmCost + embeddingCost

    val totalUsage: Usage
        get() = llmUsage + embeddingUsage

    val unpricedModels: Set<String>
        get() = unpricedLlmModels + unpricedEmbeddingModels

    val hasUnpricedModels: Boolean
        get() = unpricedLlmModels.isNotEmpty() || unpricedEmbeddingModels.isNotEmpty()

    operator fun plus(other: BillingTotals): BillingTotals = BillingTotals(
        llmCost = llmCost + other.llmCost,
        embeddingCost = embeddingCost + other.embeddingCost,
        llmUsage = llmUsage + other.llmUsage,
        embeddingUsage = Usage(
            promptTokens = (embeddingUsage.promptTokens ?: 0) + (other.embeddingUsage.promptTokens ?: 0),
            completionTokens = null,
            nativeUsage = null,
        ),
        llmInvocationCount = llmInvocationCount + other.llmInvocationCount,
        embeddingInvocationCount = embeddingInvocationCount + other.embeddingInvocationCount,
        costEstimated = costEstimated || other.costEstimated,
        unpricedLlmModels = unpricedLlmModels + other.unpricedLlmModels,
        unpricedEmbeddingModels = unpricedEmbeddingModels + other.unpricedEmbeddingModels,
    )

    companion object {
        @JvmStatic
        val ZERO: BillingTotals = BillingTotals()
    }
}

/**
 * Billing collector owned by an [AgentProcess].
 *
 * Holds the process's LLM and embedding invocations, own and subtree roll-up totals,
 * unpriced and estimated cost flags, warned unpriced models, and snapshot [state]/[restore]
 * support.
 */
interface ProcessBilling {

    val llmInvocations: List<LlmInvocation>

    val embeddingInvocations: List<EmbeddingInvocation>

    fun recordLlmInvocation(invocation: LlmInvocation)

    fun recordEmbeddingInvocation(invocation: EmbeddingInvocation)

    /** Roll-up totals for this process alone, excluding child processes. */
    fun ownTotals(): BillingTotals

    /** Roll-up totals across this process and its child processes in a single pass. */
    fun totals(): BillingTotals

    fun ownCost(): Double = ownTotals().llmCost

    fun ownUsage(): Usage = ownTotals().llmUsage

    fun ownModelsUsed(): List<LlmMetadata>

    fun cost(): Double = totals().llmCost

    fun usage(): Usage = totals().llmUsage

    fun modelsUsed(): List<LlmMetadata>

    fun embeddingCost(): Double = totals().embeddingCost

    fun embeddingUsage(): Usage = totals().embeddingUsage

    fun embeddingModelsUsed(): List<EmbeddingServiceMetadata>

    fun llmInvocationCount(): Int = totals().llmInvocationCount

    fun embeddingInvocationCount(): Int = totals().embeddingInvocationCount

    fun totalCost(): Double = totals().totalCost

    fun totalUsage(): Usage = totals().totalUsage

    fun totalModelsUsed(): List<ModelMetadata> =
        (modelsUsed() + embeddingModelsUsed())
            .distinctBy { it.name }
            .sortedBy { it.name }

    fun anyCostEstimated(): Boolean = totals().costEstimated

    fun unpricedLlmModels(): Set<String> = totals().unpricedLlmModels

    fun unpricedEmbeddingModels(): Set<String> = totals().unpricedEmbeddingModels

    fun unpricedModels(): Set<String> = totals().unpricedModels

    fun hasUnpricedModels(): Boolean = unpricedModels().isNotEmpty()

    /** Snapshot of unpriced model names this process has already logged a warning for. */
    val warnedModels: Set<String>

    /**
     * Record [modelName] as warned for this process.
     * Returns true if this call was the first to record it, false if it was already warned.
     */
    fun markModelWarned(modelName: String): Boolean

    /** Capture this process's own serializable billing state without loading child processes. */
    fun state(): BillingState

    /**
     * Restore previously captured billing state onto a fresh process that has not yet
     * recorded any invocations.
     *
     * @throws IllegalStateException if this collector has already recorded invocations
     */
    fun restore(state: BillingState)
}

/**
 * Fallback [ProcessBilling] view over an [AgentProcess] that does not provide its own
 * [com.embabel.agent.core.support.InvocationCostCollector] or that overrides cost/usage
 * aggregation methods on a subclass.
 */
internal class AgentProcessBillingView(
    private val process: AgentProcess,
) : ProcessBilling {

    override val llmInvocations: List<LlmInvocation>
        get() = process.llmInvocations

    override val embeddingInvocations: List<EmbeddingInvocation>
        get() = process.embeddingInvocations

    override fun recordLlmInvocation(invocation: LlmInvocation) {
        process.recordLlmInvocation(invocation)
    }

    override fun recordEmbeddingInvocation(invocation: EmbeddingInvocation) {
        process.recordEmbeddingInvocation(invocation)
    }

    override fun ownTotals(): BillingTotals {
        val ownLlms = process.llmInvocations
        val ownEmbeddings = process.embeddingInvocations
        return BillingTotals(
            llmCost = process.ownCost(),
            embeddingCost = ownEmbeddings.sumOf { it.cost() },
            llmUsage = process.ownUsage(),
            embeddingUsage = Usage(ownEmbeddings.sumOf { it.usage.promptTokens ?: 0 }, null, null),
            llmInvocationCount = ownLlms.size,
            embeddingInvocationCount = ownEmbeddings.size,
            costEstimated = ownLlms.any { it.costEstimated },
            unpricedLlmModels = ownLlms.filter { !it.costKnown }.map { it.llmMetadata.name }.toSet(),
            unpricedEmbeddingModels = ownEmbeddings.filter { !it.costKnown }.map { it.embeddingMetadata.name }.toSet(),
        )
    }

    override fun totals(): BillingTotals = BillingTotals(
        llmCost = process.cost(),
        embeddingCost = process.embeddingCost(),
        llmUsage = process.usage(),
        embeddingUsage = process.embeddingUsage(),
        llmInvocationCount = process.llmInvocationCount(),
        embeddingInvocationCount = process.embeddingInvocationCount(),
        costEstimated = process.anyCostEstimated(),
        unpricedLlmModels = process.unpricedLlmModels(),
        unpricedEmbeddingModels = process.unpricedEmbeddingModels(),
    )

    override fun ownCost(): Double = process.ownCost()

    override fun ownUsage(): Usage = process.ownUsage()

    override fun ownModelsUsed(): List<LlmMetadata> = process.ownModelsUsed()

    override fun cost(): Double = process.cost()

    override fun usage(): Usage = process.usage()

    override fun modelsUsed(): List<LlmMetadata> = process.modelsUsed()

    override fun embeddingCost(): Double = process.embeddingCost()

    override fun embeddingUsage(): Usage = process.embeddingUsage()

    override fun embeddingModelsUsed(): List<EmbeddingServiceMetadata> = process.embeddingModelsUsed()

    override fun llmInvocationCount(): Int = process.llmInvocationCount()

    override fun embeddingInvocationCount(): Int = process.embeddingInvocationCount()

    override fun totalCost(): Double = process.totalCost()

    override fun totalUsage(): Usage = process.totalUsage()

    override fun totalModelsUsed(): List<ModelMetadata> = process.totalModelsUsed()

    override fun anyCostEstimated(): Boolean = process.anyCostEstimated()

    override fun unpricedLlmModels(): Set<String> = process.unpricedLlmModels()

    override fun unpricedEmbeddingModels(): Set<String> = process.unpricedEmbeddingModels()

    override fun unpricedModels(): Set<String> = process.unpricedModels()

    override val warnedModels: Set<String>
        get() = warnedByProcess(process).toSet()

    override fun markModelWarned(modelName: String): Boolean =
        warnedByProcess(process).add(modelName)

    override fun state(): BillingState {
        val own = ownTotals()
        return BillingState(
            version = BillingState.CURRENT_VERSION,
            llmCost = own.llmCost,
            embeddingCost = own.embeddingCost,
            costEstimated = own.costEstimated,
            unpricedLlmModels = own.unpricedLlmModels,
            unpricedEmbeddingModels = own.unpricedEmbeddingModels,
            warnedModels = warnedModels,
        )
    }

    override fun restore(state: BillingState) {
        throw UnsupportedOperationException(
            "Process ${process.id} uses the default billing view; override AgentProcess.billing with an " +
                "InvocationCostCollector to support restore()",
        )
    }

    // Identity-based equality lets subtree cycle detection recognize repeated views of the same process.
    override fun equals(other: Any?): Boolean =
        other is AgentProcessBillingView && process === other.process

    override fun hashCode(): Int = System.identityHashCode(process)

    companion object {
        private val warnedLock = Any()
        private val warnedByForeignProcess = WeakHashMap<AgentProcess, MutableSet<String>>()

        internal fun warnedByProcess(process: AgentProcess): MutableSet<String> =
            synchronized(warnedLock) {
                warnedByForeignProcess.getOrPut(process) { ConcurrentHashMap.newKeySet() }
            }
    }
}
