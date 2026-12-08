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
import java.util.Collections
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

    private val ownState: AtomicReference<OwnState> = AtomicReference(OwnState.EMPTY)

    private val warnedBridge: MutableSet<String> = object : AbstractMutableSet<String>() {
        override val size: Int
            get() = ownState.get().warnedModels.size

        override fun add(element: String): Boolean = markModelWarned(element)

        override fun contains(element: String): Boolean = element in ownState.get().warnedModels

        override fun iterator(): MutableIterator<String> {
            val snapshot = ownState.get().warnedModels.iterator()
            return object : MutableIterator<String> {
                private var last: String? = null
                override fun hasNext(): Boolean = snapshot.hasNext()
                override fun next(): String = snapshot.next().also { last = it }
                override fun remove() {
                    val target = checkNotNull(last) { "next() has not been called" }
                    ownState.updateAndGet { it.copy(warnedModels = immutableCopy(it.warnedModels - target)) }
                }
            }
        }
    }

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

    override fun totals(): BillingTotals =
        walkSubtree(BillingTotals.ZERO, BillingTotals::plus, { it.toBillingTotals() }, ProcessBilling::totals)

    override fun ownCost(): Double = ownState.get().llmCost

    override fun ownUsage(): Usage = ownState.get().llmUsage

    override fun ownModelsUsed(): List<LlmMetadata> =
        ownState.get().llmModelsByName.values.sortedBy { it.name }

    override fun cost(): Double =
        walkSubtree(0.0, Double::plus, { it.llmCost }, ProcessBilling::cost)

    override fun usage(): Usage =
        walkSubtree(Usage(0, 0, null), Usage::plus, { it.llmUsage }, ProcessBilling::usage)

    override fun modelsUsed(): List<LlmMetadata> =
        walkSubtree(
            emptyMap(),
            ::mergeFirst,
            { it.llmModelsByName },
            { firstByName(it.modelsUsed(), LlmMetadata::name) },
        ).values.sortedBy { it.name }

    override fun embeddingCost(): Double =
        walkSubtree(0.0, Double::plus, { it.embeddingCost }, ProcessBilling::embeddingCost)

    override fun embeddingUsage(): Usage =
        Usage(
            walkSubtree(
                0,
                Int::plus,
                { it.embeddingPromptTokens },
                { it.embeddingUsage().promptTokens ?: 0 },
            ),
            null,
            null,
        )

    override fun embeddingModelsUsed(): List<EmbeddingServiceMetadata> =
        walkSubtree(
            emptyMap(),
            ::mergeFirst,
            { it.embeddingModelsByName },
            { firstByName(it.embeddingModelsUsed(), EmbeddingServiceMetadata::name) },
        ).values.sortedBy { it.name }

    override fun llmInvocationCount(): Int =
        walkSubtree(0, Int::plus, { it.llmInvocationCount }, ProcessBilling::llmInvocationCount)

    override fun embeddingInvocationCount(): Int =
        walkSubtree(0, Int::plus, { it.embeddingInvocationCount }, ProcessBilling::embeddingInvocationCount)

    override fun anyCostEstimated(): Boolean =
        walkSubtree(
            false,
            Boolean::or,
            { it.costEstimated },
            ProcessBilling::anyCostEstimated,
            shortCircuit = { it },
        )

    override fun unpricedLlmModels(): Set<String> =
        walkSubtree(emptySet(), Set<String>::plus, { it.unpricedLlmModels }, ProcessBilling::unpricedLlmModels)

    override fun unpricedEmbeddingModels(): Set<String> =
        walkSubtree(
            emptySet(),
            Set<String>::plus,
            { it.unpricedEmbeddingModels },
            ProcessBilling::unpricedEmbeddingModels,
        )

    override fun unpricedModels(): Set<String> =
        walkSubtree(
            emptySet(),
            Set<String>::plus,
            { it.unpricedLlmModels + it.unpricedEmbeddingModels },
            ProcessBilling::unpricedModels,
        )

    override val warnedModels: Set<String>
        get() = ownState.get().warnedModels

    override fun markModelWarned(modelName: String): Boolean {
        while (true) {
            val current = ownState.get()
            if (modelName in current.warnedModels) return false
            val updated = immutableCopy(current.warnedModels + modelName)
            if (ownState.compareAndSet(current, current.copy(warnedModels = updated))) {
                return true
            }
        }
    }

    override fun state(): BillingState {
        val current = ownState.get()
        return BillingState(
            version = BillingState.CURRENT_VERSION,
            llmCost = current.llmCost,
            embeddingCost = current.embeddingCost,
            costEstimated = current.costEstimated,
            unpricedLlmModels = current.unpricedLlmModels,
            unpricedEmbeddingModels = current.unpricedEmbeddingModels,
            warnedModels = current.warnedModels,
        )
    }

    override fun restore(state: BillingState) {
        val defensiveState = state.copy(
            unpricedLlmModels = immutableCopy(state.unpricedLlmModels),
            unpricedEmbeddingModels = immutableCopy(state.unpricedEmbeddingModels),
            warnedModels = immutableCopy(state.warnedModels),
        )
        ownState.updateAndGet { current ->
            check(current.llmInvocationCount == 0 && current.embeddingInvocationCount == 0) {
                "Cannot restore billing state after invocations have been recorded " +
                    "(llm=${current.llmInvocationCount}, embedding=${current.embeddingInvocationCount})"
            }
            current.copy(restored = defensiveState, warnedModels = defensiveState.warnedModels)
        }
    }

    internal fun ownUnpricedLlmModels(): Set<String> = ownState.get().unpricedLlmModels

    internal fun ownUnpricedEmbeddingModels(): Set<String> = ownState.get().unpricedEmbeddingModels

    internal fun ownUnpricedModels(): Set<String> {
        val current = ownState.get()
        return combineUnmodifiable(current.unpricedLlmModels, current.unpricedEmbeddingModels)
    }

    internal fun warnedModelSet(): MutableSet<String> = warnedBridge

    internal fun restoreUnpriced(
        llmModels: Set<String>,
        embeddingModels: Set<String>,
        warned: Set<String>,
    ) {
        val copiedLlm = immutableCopy(llmModels)
        val copiedEmbedding = immutableCopy(embeddingModels)
        val copiedWarned = immutableCopy(warned)
        ownState.updateAndGet { current ->
            current.copy(
                restored = current.restored.copy(
                    unpricedLlmModels = copiedLlm,
                    unpricedEmbeddingModels = copiedEmbedding,
                ),
                warnedModels = combineUnmodifiable(current.warnedModels, copiedWarned),
            )
        }
    }

    private fun <T> walkSubtree(
        identity: T,
        combine: (T, T) -> T,
        own: (OwnState) -> T,
        foreign: (ProcessBilling) -> T,
        shortCircuit: (T) -> Boolean = { false },
    ): T {
        val existing = activePath.get()
        val ownsPath = existing == null
        val path = existing ?: HashSet<ProcessBilling>().also { activePath.set(it) }
        return try {
            walkSubtree(path, identity, combine, own, foreign, shortCircuit)
        } finally {
            if (ownsPath) {
                activePath.remove()
            }
        }
    }

    private fun <T> walkSubtree(
        path: MutableSet<ProcessBilling>,
        identity: T,
        combine: (T, T) -> T,
        own: (OwnState) -> T,
        foreign: (ProcessBilling) -> T,
        shortCircuit: (T) -> Boolean = { false },
    ): T {
        if (!path.add(this)) return identity
        return try {
            var acc = own(ownState.get())
            if (shortCircuit(acc)) return acc
            for (child in children()) {
                val childValue = when (child) {
                    is InvocationCostCollector ->
                        child.walkSubtree(path, identity, combine, own, foreign, shortCircuit)
                    else -> if (path.add(child)) {
                        try {
                            foreign(child)
                        } finally {
                            path.remove(child)
                        }
                    } else {
                        identity
                    }
                }
                acc = combine(acc, childValue)
                if (shortCircuit(acc)) return acc
            }
            acc
        } finally {
            path.remove(this)
        }
    }

    private fun <V> mergeFirst(
        first: Map<String, V>,
        second: Map<String, V>,
    ): Map<String, V> {
        if (second.isEmpty()) return first
        if (first.isEmpty()) return second
        return LinkedHashMap<String, V>(first.size + second.size).apply {
            putAll(first)
            second.forEach { (key, value) -> putIfAbsent(key, value) }
        }
    }

    private fun <V> firstByName(
        items: List<V>,
        nameOf: (V) -> String,
    ): Map<String, V> {
        if (items.isEmpty()) return emptyMap()
        return LinkedHashMap<String, V>(items.size).apply {
            items.forEach { item -> putIfAbsent(nameOf(item), item) }
        }
    }

    private companion object {
        // Active recursion path on the current thread, shared across AgentProcessBillingView callbacks
        // so cycles containing custom subclasses terminate without blocking sequential view calls.
        val activePath: ThreadLocal<MutableSet<ProcessBilling>?> = ThreadLocal()

        fun immutableCopy(models: Set<String>): Set<String> =
            if (models.isEmpty()) emptySet() else Collections.unmodifiableSet(LinkedHashSet(models))

        fun combineUnmodifiable(
            first: Set<String>,
            second: Set<String>,
        ): Set<String> = when {
            first.isEmpty() -> second
            second.isEmpty() -> first
            else -> immutableCopy(first + second)
        }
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
        val warnedModels: Set<String> = emptySet(),
    ) {
        val llmCost: Double get() = restored.llmCost + recordedLlmCost
        val embeddingCost: Double get() = restored.embeddingCost + recordedEmbeddingCost
        val costEstimated: Boolean get() = restored.costEstimated || recordedCostEstimated
        val unpricedLlmModels: Set<String>
            get() = combineUnmodifiable(restored.unpricedLlmModels, recordedUnpricedLlmModels)
        val unpricedEmbeddingModels: Set<String>
            get() = combineUnmodifiable(restored.unpricedEmbeddingModels, recordedUnpricedEmbeddingModels)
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
                immutableCopy(recordedUnpricedLlmModels + unpricedModel)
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
                immutableCopy(recordedUnpricedEmbeddingModels + unpricedModel)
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
