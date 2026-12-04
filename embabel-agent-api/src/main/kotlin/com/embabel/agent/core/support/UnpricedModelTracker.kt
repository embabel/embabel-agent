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
import java.util.concurrent.ConcurrentHashMap

/** Unpriced-model state of one process. Visits no other process. */
internal class UnpricedModelTracker(private val process: AgentProcess) {

    // Invocations are not saved in snapshots; these carry what the budget check and summaries need across a restore.
    @Volatile
    private var restoredLlmModels: Set<String> = emptySet()

    @Volatile
    private var restoredEmbeddingModels: Set<String> = emptySet()

    /** Unpriced models already logged for this process's run, as this process knows them; saved in snapshots. */
    val warnedModels: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Unpriced LLM models this process called, plus, after a restore, those its subtree had at the save. */
    fun ownLlmModels(): Set<String> =
        process.llmInvocations.filter { !it.costKnown }.map { it.llmMetadata.name }.toSet() + restoredLlmModels

    /** Unpriced embedding models, covering the same processes as [ownLlmModels]. */
    fun ownEmbeddingModels(): Set<String> =
        process.embeddingInvocations.filter { !it.costKnown }.map { it.embeddingMetadata.name }.toSet() +
            restoredEmbeddingModels

    fun ownModels(): Set<String> = ownLlmModels() + ownEmbeddingModels()

    fun restore(llmModels: Set<String>, embeddingModels: Set<String>, warned: Set<String>) {
        restoredLlmModels = llmModels
        restoredEmbeddingModels = embeddingModels
        warnedModels.addAll(warned)
    }
}
