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

import com.embabel.agent.core.AgentProcessRepository
import com.embabel.agent.core.BillingState
import com.embabel.agent.core.BillingTotals
import com.embabel.agent.core.EmbeddingInvocation
import com.embabel.agent.core.LlmInvocation
import com.embabel.agent.core.ProcessBilling
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import javax.annotation.concurrent.ThreadSafe

/**
 * Platform-level record of what the agent processes of one repository have spent, keyed by process id.
 *
 * [com.embabel.agent.core.AgentProcess] carries no billing API of its own beyond its released cost
 * methods; writers call [record] and readers call [totals]. Roll-ups follow [childIds], normally the
 * agent process repository's children of an id.
 *
 * Lifetime: a process registers its collector when the repository saves it, so processes the
 * repository never keeps (ephemeral ones) are never retained here, and the repository removes the
 * entry when it deletes or evicts the process. A process still holding its collector after that keeps
 * reporting its own spend. Reads for an id with no entry return empty figures and create nothing.
 *
 * @param childIds ids of the direct child processes of a process id, resolved on every roll-up
 * so children spawned later are included
 */
@ThreadSafe
class BillingLedger(
    private val childIds: (String) -> List<String> = { emptyList() },
) {

    private val collectors = ConcurrentHashMap<String, InvocationCostCollector>()

    companion object {
        private class Entry(val repository: WeakReference<AgentProcessRepository>, val ledger: BillingLedger)

        private val entries = ArrayList<Entry>()

        /**
         * The one ledger for [repository], following its parent links. Matched by repository identity
         * and held weakly, so a replaced repository gets its own ledger and none is retained for it.
         */
        @JvmStatic
        fun of(repository: AgentProcessRepository): BillingLedger = synchronized(entries) {
            entries.removeIf { it.repository.get() == null }
            entries.firstOrNull { it.repository.get() === repository }?.ledger
                ?: run {
                    val weakRepository = WeakReference(repository)
                    BillingLedger { parentId ->
                        weakRepository.get()?.findByParentId(parentId)?.map { it.id } ?: emptyList()
                    }.also { entries += Entry(weakRepository, it) }
                }
        }
    }

    /** Collector for [processId], created for an explicit write when the id has no entry yet. */
    internal fun collector(processId: String): InvocationCostCollector =
        collectors.computeIfAbsent(processId) { newCollector(processId) }

    /** A collector that rolls up this ledger's registered children of [processId]. */
    internal fun newCollector(processId: String): InvocationCostCollector =
        InvocationCostCollector(children = { childIds(processId).mapNotNull(collectors::get) })

    /** Makes [collector] the entry for [processId]; called when the repository saves the process. */
    internal fun register(processId: String, collector: InvocationCostCollector) {
        collectors[processId] = collector
    }

    /** Removes the entry for [processId] only while it is still [collector], never a replacement. */
    internal fun forget(processId: String, collector: InvocationCostCollector) {
        collectors.remove(processId, collector)
    }

    internal val size: Int get() = collectors.size

    fun record(processId: String, invocation: LlmInvocation) =
        collector(processId).recordLlmInvocation(invocation)

    fun record(processId: String, invocation: EmbeddingInvocation) =
        collector(processId).recordEmbeddingInvocation(invocation)

    /** Totals for [processId] and all its registered descendants; empty when it has no entry. */
    fun totals(processId: String): BillingTotals = collectors[processId]?.totals() ?: BillingTotals.ZERO

    /** Totals for [processId] alone; empty when it has no entry. */
    fun ownTotals(processId: String): BillingTotals = collectors[processId]?.ownTotals() ?: BillingTotals.ZERO

    /** Serializable own state of [processId], without loading child processes; empty when it has no entry. */
    fun state(processId: String): BillingState = collectors[processId]?.state() ?: BillingState.EMPTY

    /**
     * Restores [state] onto [processId], which must not have recorded invocations yet.
     *
     * @throws IllegalStateException if it has
     */
    fun restore(processId: String, state: BillingState) = collector(processId).restore(state)

    /** Unpriced model names already warned about for [processId]. */
    fun warnedModels(processId: String): Set<String> = collectors[processId]?.warnedModels ?: emptySet()

    /** Records that [modelName] was warned about for [processId]; true only the first time. */
    fun markModelWarned(processId: String, modelName: String): Boolean =
        collector(processId).markModelWarned(modelName)

    /** Forgets [processId]. Prefer the repository's delete or eviction, which retire the exact entry. */
    fun remove(processId: String) {
        collectors.remove(processId)
    }
}
