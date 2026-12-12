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
 * Platform-level record of what every agent process has spent, keyed by process id.
 *
 * Holds one [ProcessBilling] collector per process so [com.embabel.agent.core.AgentProcess]
 * itself carries no billing state. Writers call [record]; readers call [totals].
 * Roll-ups follow [childIds], normally the agent process repository's children of an id.
 *
 * An entry stays until [remove] is called, which the repository does when it deletes or
 * evicts a process.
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
        private val byRepository = WeakHashMap<AgentProcessRepository, BillingLedger>()

        /**
         * The one ledger for [repository], following its parent links. Held weakly by repository, so
         * the platform services need no extra state and a replaced repository gets its own ledger.
         */
        @JvmStatic
        fun of(repository: AgentProcessRepository): BillingLedger = synchronized(byRepository) {
            byRepository.getOrPut(repository) {
                val weakRepository = WeakReference(repository)
                BillingLedger { parentId ->
                    weakRepository.get()?.findByParentId(parentId)?.map { it.id } ?: emptyList()
                }
            }
        }
    }

    /** The collector for [processId], created empty on first use. */
    fun billing(processId: String): ProcessBilling = collector(processId)

    internal fun collector(processId: String): InvocationCostCollector =
        collectors.computeIfAbsent(processId) {
            InvocationCostCollector(children = { childIds(processId).map(::collector) })
        }

    fun record(processId: String, invocation: LlmInvocation) =
        collector(processId).recordLlmInvocation(invocation)

    fun record(processId: String, invocation: EmbeddingInvocation) =
        collector(processId).recordEmbeddingInvocation(invocation)

    /** Totals for [processId] and all its descendants. */
    fun totals(processId: String): BillingTotals = collector(processId).totals()

    /** Totals for [processId] alone. */
    fun ownTotals(processId: String): BillingTotals = collector(processId).ownTotals()

    /** Serializable own state of [processId], without loading child processes. */
    fun state(processId: String): BillingState = collector(processId).state()

    /**
     * Restores [state] onto [processId], which must not have recorded invocations yet.
     *
     * @throws IllegalStateException if it has
     */
    fun restore(processId: String, state: BillingState) = collector(processId).restore(state)

    /** Forgets [processId]; call when the process is deleted or evicted from its repository. */
    fun remove(processId: String) {
        collectors.remove(processId)
    }
}
