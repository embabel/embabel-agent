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
package com.embabel.agent.config.models.openai

import com.embabel.agent.api.models.OpenAiModels
import com.embabel.common.ai.autoconfig.AbstractYamlModelLoader
import com.embabel.common.ai.autoconfig.LlmAutoConfigMetadata
import com.embabel.common.ai.autoconfig.LlmAutoConfigProvider
import com.embabel.common.ai.autoconfig.NativeSupport
import com.embabel.common.ai.model.PerTokenPricingModel
import com.fasterxml.jackson.annotation.JsonAlias
import org.springframework.core.io.DefaultResourceLoader
import org.springframework.core.io.ResourceLoader
import java.time.LocalDate

/**
 * Container for OpenAI model definitions loaded from YAML.
 *
 * Implements [LlmAutoConfigProvider] to supply OpenAI-specific model metadata
 * for auto-configuration purposes.
 *
 * @property models list of OpenAI LLM model definitions
 * @property embeddingModels list of OpenAI embedding model definitions
 */
data class OpenAiModelDefinitions(
    override val models: List<OpenAiModelDefinition> = emptyList(),
    val embeddingModels: List<OpenAiEmbeddingModelDefinition> = emptyList(),
    val nativeSupportDefaults: NativeSupport? = null,
) : LlmAutoConfigProvider<OpenAiModelDefinition> {
    fun effectiveModels(): List<OpenAiModelDefinition> {
        return models.map { model ->
            model.copy(
                nativeSupport = model.nativeSupport?.merge(nativeSupportDefaults) ?: nativeSupportDefaults,
            )
        }
    }
}

/**
 * OpenAI-specific LLM model definition.
 *
 * Implements [LlmAutoConfigMetadata] with OpenAI-specific features
 * like temperature control and max tokens configuration.
 *
 * @property name the unique name of the model
 * @property modelId the OpenAI API model identifier
 * @property displayName optional human-readable name
 * @property knowledgeCutoffDate optional knowledge cutoff date
 * @property pricingModel optional per-token pricing information
 * @property maxTokens maximum tokens for completion (default 16384)
 * @property temperature sampling temperature (default 1.0)
 * @property topP nucleus sampling parameter
 * @property specialHandling optional sampling-parameter support flags (YAML `special_handling`)
 * @property apiFormat wire format this model is served over (Chat Completions vs Responses)
 * @property nativeSupport optional provider-native support metadata
 */
data class OpenAiModelDefinition(
    override val name: String,
    override val modelId: String,
    override val displayName: String? = null,
    override val knowledgeCutoffDate: LocalDate? = null,
    override val pricingModel: PerTokenPricingModel? = null,
    val maxTokens: Int = 16384,
    val temperature: Double = 1.0,
    val topP: Double? = null,
    /**
     * YAML key remains `special_handling` (Jackson property name). Type is
     * [SupportFeaturesConfiguration] — which sampling parameters this model accepts.
     */
    val specialHandling: SupportFeaturesConfiguration? = null,
    val apiFormat: OpenAiApiFormat = OpenAiApiFormat.CHAT_COMPLETIONS,
    @param:JsonAlias("native-support")
    override val nativeSupport: NativeSupport? = null,
) : LlmAutoConfigMetadata

/**
 * Wire format an OpenAI model is served over.
 *
 * OpenAI exposes text models over two mutually incompatible APIs. Almost all are served over
 * `/v1/chat/completions`, but the `*-pro` models are served *only* over `/v1/responses` and
 * reject Chat Completions requests outright.
 *
 * Declared per model rather than inferred from the model id: OpenAI decides which models are
 * Responses-only, and a naming convention is not a contract.
 *
 * @see <a href="https://github.com/embabel/embabel-agent/issues/1758">Issue 1758</a>
 */
enum class OpenAiApiFormat {
    CHAT_COMPLETIONS,
    RESPONSES,
}

/**
 * Which sampling / request parameters a model supports.
 *
 * Sourced from `special_handling` in model YAML (property [OpenAiModelDefinition.specialHandling]).
 * Defaults preserve historical "all parameters supported" behavior when a flag is omitted.
 * Mapped at registration time to [com.embabel.agent.openai.ModelCapabilities].
 *
 * Formerly named `SpecialHandlingConfiguration`; renamed for clarity (YAML key unchanged).
 *
 * @property supportsTemperature whether the model supports non-default temperature
 * @property supportsTopP whether the model supports top_p
 * @property supportsFrequencyPenalty whether the model supports frequency_penalty
 * @property supportsPresencePenalty whether the model supports presence_penalty
 * @property usesMaxCompletionTokens when true, map the token limit to `max_completion_tokens`
 *   (GPT-5 family rejects `max_tokens` for presence alone)
 */
data class SupportFeaturesConfiguration(
    val supportsTemperature: Boolean = true,
    val supportsTopP: Boolean = true,
    val supportsFrequencyPenalty: Boolean = true,
    val supportsPresencePenalty: Boolean = true,
    val usesMaxCompletionTokens: Boolean = false,
)

/**
 * OpenAI embedding model definition.
 *
 * @property name the unique name of the model
 * @property modelId the model identifier
 * @property displayName optional human-readable name
 * @property dimensions embedding vector dimensions
 * @property pricingModel optional pricing for embeddings
 */
data class OpenAiEmbeddingModelDefinition(
    val name: String,
    val modelId: String,
    val displayName: String? = null,
    val dimensions: Int? = null,
    val pricingModel: EmbeddingPricingModel? = null
)

/**
 * Pricing model for embedding models.
 *
 * @property usdPer1mTokens cost per 1 million tokens (USD)
 */
data class EmbeddingPricingModel(
    val usdPer1mTokens: Double
)

/**
 * Loader for OpenAI model definitions from YAML configuration.
 *
 * Reads model metadata from the configured resource path (default: `classpath:models/openai-models.yml`)
 * and deserializes it into [OpenAiModelDefinitions]. Validates loaded models to ensure data integrity.
 *
 * @property resourceLoader Spring resource loader for accessing classpath resources
 * @property configPath path to the YAML configuration file
 */
class OpenAiModelLoader(
    resourceLoader: ResourceLoader = DefaultResourceLoader(),
    configPath: String = DEFAULT_CONFIG_PATH
) : AbstractYamlModelLoader<OpenAiModelDefinitions>(resourceLoader, configPath) {

    override fun getProviderClass() = OpenAiModelDefinitions::class

    override fun createEmptyProvider() = OpenAiModelDefinitions()

    override fun getProviderName() = OpenAiModels.PROVIDER

    override fun validateModels(provider: OpenAiModelDefinitions) {
        // Validate LLM models
        provider.models.forEach { model ->
            validateCommonFields(model)
            require(model.maxTokens > 0) { "Max tokens must be positive for model ${model.name}" }
            require(model.temperature in 0.0..2.0) {
                "Temperature must be between 0 and 2 for model ${model.name}"
            }
            model.topP?.let {
                require(it in 0.0..1.0) { "Top P must be between 0 and 1 for model ${model.name}" }
            }
            model.pricingModel?.let {
                require(
                    listOf(it.usdPer1mInputTokens, it.usdPer1mOutputTokens).all { rate -> rate.isFinite() && rate >= 0 }
                ) {
                    "Pricing must be finite and non-negative for model ${model.name}"
                }
                listOfNotNull(
                    it.usdPer1mCacheReadInputTokens,
                    it.usdPer1mCacheWriteInputTokens,
                    it.usdPer1mCacheWriteLongInputTokens,
                ).forEach { rate ->
                    require(rate.isFinite() && rate >= 0) {
                        "Cache pricing must be finite and non-negative for model ${model.name}"
                    }
                }
            }
        }

        // Validate embedding models
        provider.embeddingModels.forEach { model ->
            require(model.name.isNotBlank()) { "Embedding model name cannot be blank" }
            require(model.modelId.isNotBlank()) { "Embedding model ID cannot be blank" }
            model.dimensions?.let {
                require(it > 0) { "Dimensions must be positive for embedding model ${model.name}" }
            }
            model.pricingModel?.let {
                require(it.usdPer1mTokens >= 0) {
                    "Pricing must be non-negative for embedding model ${model.name}"
                }
            }
        }
    }

    companion object {
        /**
         * Default path to the OpenAI models YAML configuration file.
         */
        private const val DEFAULT_CONFIG_PATH = "classpath:models/openai-models.yml"
    }
}
