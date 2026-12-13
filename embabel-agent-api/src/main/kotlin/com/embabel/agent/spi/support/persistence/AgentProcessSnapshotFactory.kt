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
package com.embabel.agent.spi.support.persistence

import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.support.AbstractAgentProcess
import com.embabel.agent.core.AgentProcessStatusCode
import com.embabel.agent.core.hitl.Awaitable
import com.embabel.agent.core.persistence.AgentProcessPersistenceException
import com.embabel.agent.core.support.InMemoryBlackboard

/**
 * Creates structured snapshots from agent processes at supported persistence boundaries.
 *
 * This factory supports [AgentProcessStatusCode.WAITING] processes, used for
 * durable HITL resume, and finished processes, used to advance durable state
 * after resumed work reaches a terminal lifecycle state. The repository
 * checkpoint policy decides when this factory is invoked.
 */
internal class AgentProcessSnapshotFactory(
    private val blackboardSnapshotter: InMemoryBlackboardSnapshotter,
) {

    /**
     * @param liveChildren children of a process that are already in memory; never loads from storage.
     */
    fun snapshot(
        agentProcess: AgentProcess,
        version: Long,
        liveChildren: (String) -> List<AgentProcess> = { emptyList() },
    ): AgentProcessSnapshot {
        require(agentProcess.status == AgentProcessStatusCode.WAITING || agentProcess.finished) {
            "Only WAITING or finished agent processes can be snapshotted by the persistence factory: " +
                    "process [${agentProcess.id}] is [${agentProcess.status}]"
        }
        val blackboard = agentProcess.blackboard as? InMemoryBlackboard
            ?: throw AgentProcessPersistenceException(
                "Only InMemoryBlackboard is supported by the persistence factory: " +
                        "process [${agentProcess.id}] uses [${agentProcess.blackboard.javaClass.name}]"
            )
        val pendingAwaitableId =
            when (agentProcess.status) {
                AgentProcessStatusCode.WAITING -> {
                    val pendingAwaitables = blackboard.objects.filterIsInstance<Awaitable<*, *>>()
                    when (pendingAwaitables.size) {
                        1 -> pendingAwaitables.single().id
                        0 -> throw AgentProcessPersistenceException(
                            "Cannot create snapshot for WAITING agent process [${agentProcess.id}]: " +
                                    "no pending Awaitable found"
                        )
                        else -> throw AgentProcessPersistenceException(
                            "Cannot create snapshot for WAITING agent process [${agentProcess.id}]: " +
                                    "expected exactly one pending Awaitable but found [${pendingAwaitables.size}]"
                        )
                    }
                }

                else -> null
            }

        return AgentProcessSnapshot(
            processId = agentProcess.id,
            parentId = agentProcess.parentId,
            agentName = agentProcess.agent.name,
            processImplementationClassName = agentProcess.javaClass.name,
            status = agentProcess.status,
            version = version,
            timestamp = agentProcess.timestamp,
            processOptions = ProcessOptionsSnapshot.from(agentProcess.processOptions),
            blackboard = blackboardSnapshotter.snapshot(
                blackboard = blackboard,
                processId = agentProcess.id,
            ),
            pendingAwaitableId = pendingAwaitableId,
            history = agentProcess.history,
            // Only processes already in memory: saving must not load or restore other processes.
            unpricedLlmModels = inMemory(agentProcess, liveChildren, MAX_DEPTH) { process ->
                (process as? AbstractAgentProcess)?.unpricedModelTracker?.ownLlmModels()
                    ?: process.llmInvocations.filter { !it.costKnown }.map { it.llmMetadata.name }.toSet()
            },
            unpricedEmbeddingModels = inMemory(agentProcess, liveChildren, MAX_DEPTH) { process ->
                (process as? AbstractAgentProcess)?.unpricedModelTracker?.ownEmbeddingModels()
                    ?: process.embeddingInvocations.filter { !it.costKnown }.map { it.embeddingMetadata.name }.toSet()
            },
            warnedUnpricedModels = (agentProcess as? AbstractAgentProcess)?.unpricedModelTracker?.warnedModels?.toSet() ?: emptySet(),
        )
    }

    /** [own] of [process] and of its children already in memory. */
    private fun inMemory(
        process: AgentProcess,
        liveChildren: (String) -> List<AgentProcess>,
        depth: Int,
        own: (AgentProcess) -> Set<String>,
    ): Set<String> {
        if (depth == 0) return own(process)
        return own(process) + liveChildren(process.id).flatMap { inMemory(it, liveChildren, depth - 1, own) }
    }

    private companion object {
        // Guards against a parent cycle in a corrupt repository.
        const val MAX_DEPTH = 1000
    }
}
