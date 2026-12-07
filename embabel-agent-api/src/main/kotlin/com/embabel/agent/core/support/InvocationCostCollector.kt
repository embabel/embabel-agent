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
package com.embabel.agent.core.support

import com.embabel.agent.core.BillingState
import com.embabel.agent.core.BillingTotals
import com.embabel.agent.core.EmbeddingInvocation
import com.embabel.agent.core.LlmInvocation
import com.embabel.agent.core.ProcessBilling
import com.embabel.agent.core.Usage
import com.embabel.common.ai.model.EmbeddingServiceMetadata
import com.embabel.common.ai.model.LlmMetadata
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import javax.annotation.concurrent.ThreadSafe

/**
 * Thread-safe [ProcessBilling] implementation owned by an [com.embabel.agent.core.AgentProcess].
 *
 * Maintains incremental own-process totals as invocations are recorded and rolls up
 * child processes resolved by [children] on demand.
 */
@ThreadSafe
class InvocationCostCollector(
    private val children: () -> List<ProcessBilling> = { emptyList() },
) : ProcessBilling {

    private val _llmInvocations: CopyOnWriteArrayList<LlmInvocation> = CopyOnWriteArrayList()

    private val _embeddingInvocations: CopyOnWriteArrayList<EmbeddingInvocation> = CopyOnWriteArrayList()

    private val _warnedModels: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val ownState: AtomicReference<OwnState> = AtomicReference(OwnState.EMPTY)

    override val llmInvocations: List<LlmInvocation>
        get() = _llmInvocations.toList()

    override val embeddingInvocations: List<EmbeddingInvocation>
        get() = _embeddingInvocations.toList()

    override fun recordLlmInvocation(invocation: LlmInvocation) {
        val cost = invocation.cost()
        val estimated = invocation.costEstimated
        val unpricedModel = if (!invocation.costKnown) invocation.llmMetadata.name else null
        _llmInvocations.add(invocation)
        ownState.updateAndGet { it.withLlm(invocation, cost, estimated, unpricedModel) }
    }

    override fun recordEmbeddingInvocation(invocation: EmbeddingInvocation) {
        val cost = invocation.cost()
        val unpricedModel = if (!invocation.costKnown) invocation.embeddingMetadata.name else null
        _embeddingInvocations.add(invocation)
        ownState.updateAndGet { it.withEmbedding(invocation, cost, unpricedModel) }
    }

    override fun ownTotals(): BillingTotals = ownState.get().toBillingTotals()

    override fun totals(): BillingTotals = totals(HashSet())

    internal fun totals(visited: MutableSet<ProcessBilling>): BillingTotals {
        if (!visited.add(this)) return BillingTotals.ZERO
        var acc = ownState.get().toBillingTotals()
        for (child in children()) {
            acc += when (child) {
                is InvocationCostCollector -> child.totals(visited)
                else -> if (visited.add(child)) child.totals() else BillingTotals.ZERO
            }
        }
        return acc
    }

    override fun ownCost(): Double = ownState.get().llmCost

    override fun ownUsage(): Usage = ownState.get().llmUsage

    override fun ownModelsUsed(): List<LlmMetadata> =
        ownState.get().llmModelsByName.values.sortedBy { it.name }

    override fun cost(): Double = cost(HashSet())

    internal fun cost(visited: MutableSet<ProcessBilling>): Double {
        if (!visited.add(this)) return 0.0
        var total = ownState.get().llmCost
        for (child in children()) {
            total += when (child) {
                is InvocationCostCollector -> child.cost(visited)
                else -> if (visited.add(child)) child.cost() else 0.0
            }
        }
        return total
    }

    override fun usage(): Usage = usage(HashSet())

    internal fun usage(visited: MutableSet<ProcessBilling>): Usage {
        if (!visited.add(this)) return Usage(0, 0, null)
        var total = ownState.get().llmUsage
        for (child in children()) {
            total += when (child) {
                is InvocationCostCollector -> child.usage(visited)
                else -> if (visited.add(child)) child.usage() else Usage(0, 0, null)
            }
        }
        return total
    }

    override fun modelsUsed(): List<LlmMetadata> =
        collectLlmModels(HashSet(), LinkedHashMap()).values.sortedBy { it.name }

    internal fun collectLlmModels(
        visited: MutableSet<ProcessBilling>,
        out: MutableMap<String, LlmMetadata>,
    ): MutableMap<String, LlmMetadata> {
        if (!visited.add(this)) return out
        ownState.get().llmModelsByName.forEach { (name, meta) -> out.putIfAbsent(name, meta) }
        for (child in children()) {
            when (child) {
                is InvocationCostCollector -> child.collectLlmModels(visited, out)
                else -> if (visited.add(child)) {
                    child.modelsUsed().forEach { out.putIfAbsent(it.name, it) }
                }
            }
        }
        return out
    }

    override fun embeddingCost(): Double = embeddingCost(HashSet())

    internal fun embeddingCost(visited: MutableSet<ProcessBilling>): Double {
        if (!visited.add(this)) return 0.0
        var total = ownState.get().embeddingCost
        for (child in children()) {
            total += when (child) {
                is InvocationCostCollector -> child.embeddingCost(visited)
                else -> if (visited.add(child)) child.embeddingCost() else 0.0
            }
        }
        return total
    }

    override fun embeddingUsage(): Usage =
        Usage(embeddingPromptTokens(HashSet()), null, null)

    internal fun embeddingPromptTokens(visited: MutableSet<ProcessBilling>): Int {
        if (!visited.add(this)) return 0
        var total = ownState.get().embeddingPromptTokens
        for (child in children()) {
            total += when (child) {
                is InvocationCostCollector -> child.embeddingPromptTokens(visited)
                else -> if (visited.add(child)) child.embeddingUsage().promptTokens ?: 0 else 0
            }
        }
        return total
    }

    override fun embeddingModelsUsed(): List<EmbeddingServiceMetadata> =
        collectEmbeddingModels(HashSet(), LinkedHashMap()).values.sortedBy { it.name }

    internal fun collectEmbeddingModels(
        visited: MutableSet<ProcessBilling>,
        out: MutableMap<String, EmbeddingServiceMetadata>,
    ): MutableMap<String, EmbeddingServiceMetadata> {
        if (!visited.add(this)) return out
        ownState.get().embeddingModelsByName.forEach { (name, meta) -> out.putIfAbsent(name, meta) }
        for (child in children()) {
            when (child) {
                is InvocationCostCollector -> child.collectEmbeddingModels(visited, out)
                else -> if (visited.add(child)) {
                    child.embeddingModelsUsed().forEach { out.putIfAbsent(it.name, it) }
                }
            }
        }
        return out
    }

    override fun llmInvocationCount(): Int = llmInvocationCount(HashSet())

    internal fun llmInvocationCount(visited: MutableSet<ProcessBilling>): Int {
        if (!visited.add(this)) return 0
        var total = ownState.get().llmInvocationCount
        for (child in children()) {
            total += when (child) {
                is InvocationCostCollector -> child.llmInvocationCount(visited)
                else -> if (visited.add(child)) child.llmInvocationCount() else 0
            }
        }
        return total
    }

    override fun embeddingInvocationCount(): Int = embeddingInvocationCount(HashSet())

    internal fun embeddingInvocationCount(visited: MutableSet<ProcessBilling>): Int {
        if (!visited.add(this)) return 0
        var total = ownState.get().embeddingInvocationCount
        for (child in children()) {
            total += when (child) {
                is InvocationCostCollector -> child.embeddingInvocationCount(visited)
                else -> if (visited.add(child)) child.embeddingInvocationCount() else 0
            }
        }
        return total
    }

    override fun anyCostEstimated(): Boolean = anyCostEstimated(HashSet())

    internal fun anyCostEstimated(visited: MutableSet<ProcessBilling>): Boolean {
        if (!visited.add(this)) return false
        if (ownState.get().costEstimated) return true
        for (child in children()) {
            val estimated = when (child) {
                is InvocationCostCollector -> child.anyCostEstimated(visited)
                else -> if (visited.add(child)) child.anyCostEstimated() else false
            }
            if (estimated) return true
        }
        return false
    }

    override fun unpricedLlmModels(): Set<String> =
        collectUnpricedLlmModels(HashSet(), LinkedHashSet())

    internal fun collectUnpricedLlmModels(
        visited: MutableSet<ProcessBilling>,
        out: MutableSet<String>,
    ): Set<String> {
        if (!visited.add(this)) return out
        out.addAll(ownState.get().unpricedLlmModels)
        for (child in children()) {
            when (child) {
                is InvocationCostCollector -> child.collectUnpricedLlmModels(visited, out)
                else -> if (visited.add(child)) out.addAll(child.unpricedLlmModels())
            }
        }
        return out
    }

    override fun unpricedEmbeddingModels(): Set<String> =
        collectUnpricedEmbeddingModels(HashSet(), LinkedHashSet())

    internal fun collectUnpricedEmbeddingModels(
        visited: MutableSet<ProcessBilling>,
        out: MutableSet<String>,
    ): Set<String> {
        if (!visited.add(this)) return out
        out.addAll(ownState.get().unpricedEmbeddingModels)
        for (child in children()) {
            when (child) {
                is InvocationCostCollector -> child.collectUnpricedEmbeddingModels(visited, out)
                else -> if (visited.add(child)) out.addAll(child.unpricedEmbeddingModels())
            }
        }
        return out
    }

    override fun unpricedModels(): Set<String> =
        collectUnpricedModels(HashSet(), LinkedHashSet())

    internal fun collectUnpricedModels(
        visited: MutableSet<ProcessBilling>,
        out: MutableSet<String>,
    ): Set<String> {
        if (!visited.add(this)) return out
        val current = ownState.get()
        out.addAll(current.unpricedLlmModels)
        out.addAll(current.unpricedEmbeddingModels)
        for (child in children()) {
            when (child) {
                is InvocationCostCollector -> child.collectUnpricedModels(visited, out)
                else -> if (visited.add(child)) out.addAll(child.unpricedModels())
            }
        }
        return out
    }

    override val warnedModels: Set<String>
        get() = _warnedModels.toSet()

    override fun markModelWarned(modelName: String): Boolean = _warnedModels.add(modelName)

    override fun state(): BillingState {
        val current = ownState.get()
        return BillingState(
            version = BillingState.CURRENT_VERSION,
            llmCost = current.llmCost,
            embeddingCost = current.embeddingCost,
            costEstimated = current.costEstimated,
            unpricedLlmModels = current.unpricedLlmModels,
            unpricedEmbeddingModels = current.unpricedEmbeddingModels,
            warnedModels = _warnedModels.toSet(),
        )
    }

    override fun restore(state: BillingState) {
        ownState.updateAndGet { it.copy(restored = state) }
        // Retain before adding so models already in state.warnedModels are never transiently absent.
        _warnedModels.retainAll(state.warnedModels)
        _warnedModels.addAll(state.warnedModels)
    }

    internal fun ownUnpricedLlmModels(): Set<String> = ownState.get().unpricedLlmModels

    internal fun ownUnpricedEmbeddingModels(): Set<String> = ownState.get().unpricedEmbeddingModels

    internal fun ownUnpricedModels(): Set<String> {
        val current = ownState.get()
        return current.unpricedLlmModels + current.unpricedEmbeddingModels
    }

    internal fun warnedModelSet(): MutableSet<String> = _warnedModels

    internal fun restoreUnpriced(
        llmModels: Set<String>,
        embeddingModels: Set<String>,
        warned: Set<String>,
    ) {
        ownState.updateAndGet {
            it.copy(
                restored = it.restored.copy(
                    unpricedLlmModels = llmModels,
                    unpricedEmbeddingModels = embeddingModels,
                ),
            )
        }
        _warnedModels.addAll(warned)
    }

    private data class OwnState(
        val recordedLlmCost: Double = 0.0,
        val recordedEmbeddingCost: Double = 0.0,
        val llmUsage: Usage = Usage(0, 0, null),
        val embeddingPromptTokens: Int = 0,
        val llmInvocationCount: Int = 0,
        val embeddingInvocationCount: Int = 0,
        val recordedCostEstimated: Boolean = false,
        val recordedUnpricedLlmModels: Set<String> = emptySet(),
        val recordedUnpricedEmbeddingModels: Set<String> = emptySet(),
        val llmModelsByName: Map<String, LlmMetadata> = emptyMap(),
        val embeddingModelsByName: Map<String, EmbeddingServiceMetadata> = emptyMap(),
        val restored: BillingState = BillingState.EMPTY,
    ) {
        val llmCost: Double get() = restored.llmCost + recordedLlmCost
        val embeddingCost: Double get() = restored.embeddingCost + recordedEmbeddingCost
        val costEstimated: Boolean get() = restored.costEstimated || recordedCostEstimated
        val unpricedLlmModels: Set<String> get() = restored.unpricedLlmModels + recordedUnpricedLlmModels
        val unpricedEmbeddingModels: Set<String> get() = restored.unpricedEmbeddingModels + recordedUnpricedEmbeddingModels
        val embeddingUsage: Usage get() = Usage(embeddingPromptTokens, null, null)

        fun toBillingTotals(): BillingTotals = BillingTotals(
            llmCost = llmCost,
            embeddingCost = embeddingCost,
            llmUsage = llmUsage,
            embeddingUsage = embeddingUsage,
            llmInvocationCount = llmInvocationCount,
            embeddingInvocationCount = embeddingInvocationCount,
            costEstimated = costEstimated,
            unpricedLlmModels = unpricedLlmModels,
            unpricedEmbeddingModels = unpricedEmbeddingModels,
        )

        fun withLlm(
            invocation: LlmInvocation,
            cost: Double,
            estimated: Boolean,
            unpricedModel: String?,
        ): OwnState = copy(
            recordedLlmCost = recordedLlmCost + cost,
            llmUsage = llmUsage + invocation.usage,
            llmInvocationCount = llmInvocationCount + 1,
            recordedCostEstimated = recordedCostEstimated || estimated,
            recordedUnpricedLlmModels = if (unpricedModel != null && unpricedModel !in recordedUnpricedLlmModels) {
                recordedUnpricedLlmModels + unpricedModel
            } else {
                recordedUnpricedLlmModels
            },
            llmModelsByName = if (invocation.llmMetadata.name in llmModelsByName) {
                llmModelsByName
            } else {
                llmModelsByName + (invocation.llmMetadata.name to invocation.llmMetadata)
            },
        )

        fun withEmbedding(
            invocation: EmbeddingInvocation,
            cost: Double,
            unpricedModel: String?,
        ): OwnState = copy(
            recordedEmbeddingCost = recordedEmbeddingCost + cost,
            embeddingPromptTokens = embeddingPromptTokens + (invocation.usage.promptTokens ?: 0),
            embeddingInvocationCount = embeddingInvocationCount + 1,
            recordedUnpricedEmbeddingModels = if (unpricedModel != null && unpricedModel !in recordedUnpricedEmbeddingModels) {
                recordedUnpricedEmbeddingModels + unpricedModel
            } else {
                recordedUnpricedEmbeddingModels
            },
            embeddingModelsByName = if (invocation.embeddingMetadata.name in embeddingModelsByName) {
                embeddingModelsByName
            } else {
                embeddingModelsByName + (invocation.embeddingMetadata.name to invocation.embeddingMetadata)
            },
        )

        companion object {
            val EMPTY = OwnState()
        }
    }
}
