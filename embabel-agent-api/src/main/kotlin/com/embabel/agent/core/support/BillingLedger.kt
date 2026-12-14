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
 * methods; writers call [record] and readers call [totals]. Roll-ups follow [childProcesses], normally the
 * agent process repository's children of an id. A child that is not a standard [SimpleAgentProcess] or
 * [ConcurrentAgentProcess] may override its cost, usage, model, count or flag methods without recording
 * into the ledger, so its contribution is read through those methods, as the legacy roll-ups always did.
 *
 * Lifetime: a process that is not ephemeral adopts the entry for its id when it first needs
 * a collector, so processes the repository never keeps (ephemeral ones) are never retained here. The
 * repository removes the entry by id when it deletes or evicts the process. A process still holding its collector after that keeps
 * reporting its own spend. Reads for an id with no entry create nothing: its own figures are empty, and totals still sums its children.
 *
 * @param childProcesses direct child processes of a process id, resolved on every roll-up
 * so children spawned later are included
 */
@ThreadSafe
class BillingLedger(
    private val childProcesses: (String) -> List<AgentProcess> = { emptyList() },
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
                        weakRepository.get()?.findByParentId(parentId) ?: emptyList()
                    }.also { entries += Entry(weakRepository, it) }
                }
        }
    }

    /** Collector for [processId], created for an explicit write when the id has no entry yet. */
    internal fun collector(processId: String): InvocationCostCollector =
        collectors.computeIfAbsent(processId) { newCollector(processId) }

    /** A collector that rolls up this ledger's registered children of [processId]. */
    internal fun newCollector(processId: String): InvocationCostCollector =
        InvocationCostCollector(children = {
            childProcesses(processId).mapNotNull { child ->
                if (child.javaClass == SimpleAgentProcess::class.java ||
                    child.javaClass == ConcurrentAgentProcess::class.java
                ) {
                    collectors[child.id]
                } else {
                    InvocationCostCollector.readingLegacyMethodsOf(child)
                }
            }
        })

    /** The entry for [processId], if any; never creates one. */
    internal fun peek(processId: String): InvocationCostCollector? = collectors[processId]

    /** The entry for [processId], which is [candidate] when the id has none yet; never replaces an entry. */
    internal fun adopt(processId: String, candidate: InvocationCostCollector): InvocationCostCollector =
        collectors.putIfAbsent(processId, candidate) ?: candidate

    internal val size: Int get() = collectors.size

    fun record(processId: String, invocation: LlmInvocation) =
        collector(processId).recordLlmInvocation(invocation)

    fun record(processId: String, invocation: EmbeddingInvocation) =
        collector(processId).recordEmbeddingInvocation(invocation)

    /**
     * Totals for [processId] and all its registered descendants. An id with no entry of its own still
     * sums its children, through a collector that is not kept.
     */
    fun totals(processId: String): BillingTotals =
        (collectors[processId] ?: newCollector(processId)).totals()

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

    /** Forgets [processId]; the repository calls it when it deletes or evicts the process. */
    fun remove(processId: String) {
        collectors.remove(processId)
    }
}
