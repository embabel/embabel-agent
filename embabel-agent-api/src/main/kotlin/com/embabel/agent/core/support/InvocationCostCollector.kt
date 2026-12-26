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

import com.embabel.agent.core.AgentProcess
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
 * child collectors resolved by [children] on demand. Obtained from a [BillingLedger].
 */
@ThreadSafe
internal class InvocationCostCollector(
    private val children: () -> List<InvocationCostCollector> = { emptyList() },
    private val legacy: AgentProcess? = null,
) : ProcessBilling {

    /** Every LLM invocation recorded on this process, in order; copy-on-write so readers never block recording. */
    private val _llmInvocations: CopyOnWriteArrayList<LlmInvocation> = CopyOnWriteArrayList()

    /** Every embedding invocation recorded on this process, in order. */
    private val _embeddingInvocations: CopyOnWriteArrayList<EmbeddingInvocation> = CopyOnWriteArrayList()

    /**
     * Running own-process totals, replaced atomically on every record, restore or warning
     * so a reader always sees counts, flags and warned models from the same moment.
     */
    private val ownState: AtomicReference<OwnState> = AtomicReference(OwnState())

    /**
     * Mutable-[MutableSet] view over `ownState.warnedModels`, kept so the legacy
     * [UnpricedModelTracker.warnedModels] set still reads and writes the collector's warned models.
     * Every write goes through a compare-and-set on [ownState]; iteration works on a snapshot.
     */
    private val warnedModelsView: MutableSet<String> = object : AbstractMutableSet<String>() {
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

    /** Snapshot of the LLM invocations recorded on this process only (not children). */
    override val llmInvocations: List<LlmInvocation>
        get() = _llmInvocations.toList()

    /** Snapshot of the embedding invocations recorded on this process only (not children). */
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

    // The overrides below are documented on ProcessBilling.
    // own* methods read only this process; the unprefixed ones add all descendants.

    override fun ownTotals(): BillingTotals = ownState.get().toBillingTotals()

    override fun totals(): BillingTotals =
        walkSubtree(BillingTotals.ZERO, BillingTotals::plus, { it.toBillingTotals() })

    override fun ownCost(): Double = ownState.get().llmCost

    override fun ownUsage(): Usage = ownState.get().llmUsage

    override fun ownModelsUsed(): List<LlmMetadata> =
        ownState.get().llmModelsByName.values.sortedBy { it.name }

    override fun cost(): Double =
        walkSubtree(0.0, Double::plus, { it.llmCost })

    override fun usage(): Usage =
        walkSubtree(Usage(0, 0, null), Usage::plus, { it.llmUsage })

    override fun modelsUsed(): List<LlmMetadata> =
        walkSubtree(
            emptyMap(),
            ::mergeFirst,
            { it.llmModelsByName },
        ).values.sortedBy { it.name }

    override fun embeddingCost(): Double =
        walkSubtree(0.0, Double::plus, { it.embeddingCost })

    override fun embeddingUsage(): Usage =
        Usage(
            walkSubtree(
                0,
                Int::plus,
                { it.embeddingPromptTokens },
            ),
            null,
            null,
        )

    override fun embeddingModelsUsed(): List<EmbeddingServiceMetadata> =
        walkSubtree(
            emptyMap(),
            ::mergeFirst,
            { it.embeddingModelsByName },
        ).values.sortedBy { it.name }

    override fun llmInvocationCount(): Int =
        walkSubtree(0, Int::plus, { it.llmInvocationCount })

    override fun embeddingInvocationCount(): Int =
        walkSubtree(0, Int::plus, { it.embeddingInvocationCount })

    override fun anyCostEstimated(): Boolean =
        walkSubtree(
            false,
            Boolean::or,
            { it.costEstimated },
            shortCircuit = { it },
        )

    override fun unpricedLlmModels(): Set<String> =
        walkSubtree(emptySet(), Set<String>::plus, { it.unpricedLlmModels })

    override fun unpricedEmbeddingModels(): Set<String> =
        walkSubtree(
            emptySet(),
            Set<String>::plus,
            { it.unpricedEmbeddingModels },
        )

    override fun unpricedModels(): Set<String> =
        walkSubtree(
            emptySet(),
            Set<String>::plus,
            { it.unpricedLlmModels + it.unpricedEmbeddingModels },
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

    /** Unpriced LLM models of this process only; used by [UnpricedModelTracker]. */
    internal fun ownUnpricedLlmModels(): Set<String> = ownState.get().unpricedLlmModels

    /** Unpriced embedding models of this process only; used by [UnpricedModelTracker]. */
    internal fun ownUnpricedEmbeddingModels(): Set<String> = ownState.get().unpricedEmbeddingModels

    /** Unpriced LLM and embedding models of this process only; used by [UnpricedModelTracker]. */
    internal fun ownUnpricedModels(): Set<String> {
        val current = ownState.get()
        return combineUnmodifiable(current.unpricedLlmModels, current.unpricedEmbeddingModels)
    }

    /** The live warned-models set, mutable through [markModelWarned] semantics; see [warnedModelsView]. */
    internal fun warnedModelSet(): MutableSet<String> = warnedModelsView

    /** Restores unpriced and warned model names from the legacy [UnpricedModelTracker] snapshot, merging with current warnings. */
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

    /**
     * Folds [own] over this collector and every descendant reachable through [children].
     * [shortCircuit] stops the walk early once the accumulated value cannot change.
     *
     * The walk's visited collectors are kept on the calling thread for the whole traversal, child
     * lookup included, so a parent cycle ends, and a [children] supplier that reads these totals
     * again gets the identity instead of recursing.
     */
    private fun <T> walkSubtree(
        identity: T,
        combine: (T, T) -> T,
        own: (Figures) -> T,
        shortCircuit: (T) -> Boolean = { false },
    ): T {
        val existing = activeWalk.get()
        val walk = existing ?: WalkPath().also { activeWalk.set(it) }
        try {
            return walkSubtree(walk, identity, combine, own, shortCircuit)
        } finally {
            if (existing == null) activeWalk.remove()
        }
    }

    private fun <T> walkSubtree(
        walk: WalkPath,
        identity: T,
        combine: (T, T) -> T,
        own: (Figures) -> T,
        shortCircuit: (T) -> Boolean,
    ): T {
        if (!walk.enter(this)) return identity
        try {
            var acc = own(legacy?.let(::LegacyFigures) ?: ownState.get())
            if (shortCircuit(acc)) return acc
            for (child in children()) {
                acc = combine(acc, child.walkSubtree(walk, identity, combine, own, shortCircuit))
                if (shortCircuit(acc)) return acc
            }
            return acc
        } finally {
            walk.leave(this)
        }
    }

    /** Collectors on the current walk's path; one thread's walk is the only user, so it needs no locking. */
    private class WalkPath {
        private val visiting = HashSet<InvocationCostCollector>()

        fun enter(collector: InvocationCostCollector): Boolean = visiting.add(collector)

        fun leave(collector: InvocationCostCollector) {
            visiting.remove(collector)
        }
    }

    /** Union of two name-keyed maps; the first map wins on a duplicate name. */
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

    companion object {
        /**
         * A childless collector whose figures are [process]'s own cost, usage, model, count and flag
         * methods, each read only when a roll-up asks for it. Those methods already include the
         * process's descendants, so a chain of such children is read once per level, not once per figure.
         * For child processes that are not the standard concrete classes and so may override those methods
         * without recording into a ledger.
         */
        internal fun readingLegacyMethodsOf(process: AgentProcess): InvocationCostCollector =
            InvocationCostCollector(legacy = process)

        private val activeWalk: ThreadLocal<WalkPath?> = ThreadLocal()

        private fun immutableCopy(models: Set<String>): Set<String> =
            if (models.isEmpty()) emptySet() else Collections.unmodifiableSet(LinkedHashSet(models))

        private fun combineUnmodifiable(
            first: Set<String>,
            second: Set<String>,
        ): Set<String> = when {
            first.isEmpty() -> second
            second.isEmpty() -> first
            else -> immutableCopy(first + second)
        }
    }

    /** The figures a roll-up folds, read from a collector's own state or from a custom child's methods. */
    private interface Figures {
        val llmCost: Double
        val embeddingCost: Double
        val llmUsage: Usage
        val embeddingPromptTokens: Int
        val llmInvocationCount: Int
        val embeddingInvocationCount: Int
        val costEstimated: Boolean
        val unpricedLlmModels: Set<String>
        val unpricedEmbeddingModels: Set<String>
        val llmModelsByName: Map<String, LlmMetadata>
        val embeddingModelsByName: Map<String, EmbeddingServiceMetadata>

        fun toBillingTotals(): BillingTotals = BillingTotals(
            llmCost = llmCost,
            embeddingCost = embeddingCost,
            llmUsage = llmUsage,
            embeddingUsage = Usage(embeddingPromptTokens, null, null),
            llmInvocationCount = llmInvocationCount,
            embeddingInvocationCount = embeddingInvocationCount,
            costEstimated = costEstimated,
            unpricedLlmModels = unpricedLlmModels,
            unpricedEmbeddingModels = unpricedEmbeddingModels,
        )
    }

    /** [Figures] that call [process]'s legacy methods on demand, one method per figure asked for. */
    private class LegacyFigures(private val process: AgentProcess) : Figures {
        override val llmCost get() = process.cost()
        override val embeddingCost get() = process.embeddingCost()
        override val llmUsage get() = process.usage()
        override val embeddingPromptTokens get() = process.embeddingUsage().promptTokens ?: 0
        override val llmInvocationCount get() = process.llmInvocationCount()
        override val embeddingInvocationCount get() = process.embeddingInvocationCount()
        override val costEstimated get() = process.anyCostEstimated()
        override val unpricedLlmModels get() = process.unpricedLlmModels()
        override val unpricedEmbeddingModels get() = process.unpricedEmbeddingModels()
        override val llmModelsByName get() = process.modelsUsed().associateBy { it.name }
        override val embeddingModelsByName get() = process.embeddingModelsUsed().associateBy { it.name }
    }

    /**
     * Immutable own-process billing figures. [restored] carries the spend, estimated flag and unpriced
     * models brought back by [restore]; usage, models used and invocation counts are not restored, so
     * they cover only invocations recorded since. The cost, estimated and unpriced getters sum both.
     */
    private data class OwnState(
        val recordedLlmCost: Double = 0.0,
        val recordedEmbeddingCost: Double = 0.0,
        override val llmUsage: Usage = Usage(0, 0, null),
        override val embeddingPromptTokens: Int = 0,
        override val llmInvocationCount: Int = 0,
        override val embeddingInvocationCount: Int = 0,
        val recordedCostEstimated: Boolean = false,
        val recordedUnpricedLlmModels: Set<String> = emptySet(),
        val recordedUnpricedEmbeddingModels: Set<String> = emptySet(),
        override val llmModelsByName: Map<String, LlmMetadata> = emptyMap(),
        override val embeddingModelsByName: Map<String, EmbeddingServiceMetadata> = emptyMap(),
        val restored: BillingState = BillingState.EMPTY,
        val warnedModels: Set<String> = emptySet(),
    ) : Figures {
        override val llmCost: Double get() = restored.llmCost + recordedLlmCost
        override val embeddingCost: Double get() = restored.embeddingCost + recordedEmbeddingCost
        override val costEstimated: Boolean get() = restored.costEstimated || recordedCostEstimated
        override val unpricedLlmModels: Set<String>
            get() = combineUnmodifiable(restored.unpricedLlmModels, recordedUnpricedLlmModels)
        override val unpricedEmbeddingModels: Set<String>
            get() = combineUnmodifiable(restored.unpricedEmbeddingModels, recordedUnpricedEmbeddingModels)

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
    }
}
