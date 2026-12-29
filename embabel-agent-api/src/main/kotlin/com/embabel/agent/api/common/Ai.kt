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
package com.embabel.agent.api.common

import com.embabel.agent.core.LlmVerbosity
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.spi.LlmService
import com.embabel.common.ai.classification.ClassificationService
import com.embabel.common.ai.decision.DecisionService
import com.embabel.common.ai.model.*
import org.jetbrains.annotations.ApiStatus

/**
 * A vector embedding. Defined in embabel-agent-data as [com.embabel.agent.data.embedding.Embedding];
 * this name is kept so existing users of `com.embabel.agent.api.common.Embedding` don't break.
 */
typealias Embedding = com.embabel.agent.data.embedding.Embedding


/**
 * Gateway to AI functionality in the context of an operation.
 * This includes both LLM and embedding models.
 */
interface Ai {

    /**
     * Return an embedding service with the given name
     */
    fun withEmbeddingService(model: String): EmbeddingService =
        withEmbeddingService(ModelSelectionCriteria.byName(model))

    /**
     * Return an embedding service matching the given criteria.
     */
    fun withEmbeddingService(criteria: ModelSelectionCriteria): EmbeddingService

    fun withDefaultEmbeddingService(): EmbeddingService =
        withEmbeddingService(DefaultModelSelectionCriteria)

    /**
     * Get a configurable PromptRunner for this context using
     * the given LLM. Allows full control over LLM options.
     */
    fun withLlm(llm: LlmOptions): PromptRunner

    /**
     * Get a configurable PromptRunner for this context choosing
     * the given model by name and the default LLM options.
     * Does not allow for any other LLM options to be set.
     */
    fun withLlm(model: String): PromptRunner {
        return withLlm(LlmOptions(model = model))
    }

    /**
     * Get a configurable PromptRunner for this context choosing
     * the given model by role and the default LLM options.
     * Does not allow for any other LLM options to be set.
     * Users must configure roles, for example in application.properties.
     */
    fun withLlmByRole(role: String): PromptRunner {
        return withLlm(LlmOptions(criteria = ModelSelectionCriteria.byRole(role)))
    }

    /**
     * Get a configurable PromptRunner for this context using
     * automatic model selection criteria. This may consider prompt
     * and tools, so is not the same as default.
     */
    fun withAutoLlm(): PromptRunner {
        return withLlm(LlmOptions(criteria = AutoModelSelectionCriteria))
    }

    /**
     * Get a configurable PromptRunner for this context using
     * the default model selection criteria.
     */
    fun withDefaultLlm(): PromptRunner {
        return withLlm(LlmOptions(criteria = DefaultModelSelectionCriteria))
    }

    fun withFirstAvailableLlmOf(vararg llms: String): PromptRunner {
        return withLlm(LlmOptions(criteria = FallbackByNameModelSelectionCriteria(llms.toList())))
    }

    /**
     * Get a configurable PromptRunner using a pre-resolved LLM service.
     * Bypasses ModelProvider resolution — useful for BYOK (bring your own per-user key) scenarios,
     * testing, or dynamic provider selection.
     */
    fun withLlmService(llmService: LlmService<*>): PromptRunner =
        withLlm(LlmOptions(modelSelectionCriteria = PreResolvedModelSelectionCriteria(llmService)))

    /**
     * Returns the selector for decision services.
     *
     * The selector offers four terminals: `defaultService()`, `named(name)`, `byRole(role)` and
     * `using(service)`. Inside a workflow operation each terminal returns a service bound to the
     * operation, so its provider calls run under the operation's observation. A name, role or default
     * that the platform's registry cannot resolve throws [ServiceSelectionException]. Selection does not
     * fall back to an LLM. This default body selects from an empty registry, where only `using(service)`
     * succeeds.
     *
     * @return the decision service selector
     */
    @ApiStatus.Experimental
    fun decisions(): ServiceSelector<DecisionService> = DecisionServiceRegistry.empty().decisions()

    /**
     * Returns the selector for classification services. Decision services are also classification
     * services, so this family includes them.
     *
     * The selector offers four terminals: `defaultService()`, `named(name)`, `byRole(role)` and
     * `using(service)`. Inside a workflow operation each terminal returns a service bound to the
     * operation, so its provider calls run under the operation's observation. A name, role or default
     * that the platform's registry cannot resolve throws [ServiceSelectionException]. Selection does not
     * fall back to an LLM. This default body selects from an empty registry, where only `using(service)`
     * succeeds.
     *
     * @return the classification service selector
     */
    @ApiStatus.Experimental
    fun classifications(): ServiceSelector<ClassificationService> =
        DecisionServiceRegistry.empty().classifications()
}

/**
 * Builder that can be injected into components
 * to obtain Ai instances.
 * Use when you want custom configuration.
 */
interface AiBuilder : LlmVerbosity {

    /**
     * Build an Ai instance according to the configuration.
     */
    fun ai(): Ai

    fun withProcessOptions(options: ProcessOptions): AiBuilder

    fun withShowPrompts(show: Boolean): AiBuilder

    fun withShowLlmResponses(show: Boolean): AiBuilder
}
