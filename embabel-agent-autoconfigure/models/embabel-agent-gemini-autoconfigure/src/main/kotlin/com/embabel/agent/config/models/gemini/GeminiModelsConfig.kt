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
package com.embabel.agent.config.models.gemini

import com.embabel.agent.api.models.GeminiModels
import com.embabel.agent.config.models.gemini.GeminiProperties.Companion.PREFIX
import com.embabel.agent.openai.OpenAiChatOptionsConverter
import com.embabel.agent.openai.OpenAiCompatibleClientProperties
import com.embabel.agent.openai.OpenAiCompatibleModelFactory
import com.embabel.agent.spi.LlmService
import com.embabel.agent.spi.common.RetryProperties
import com.embabel.common.ai.autoconfig.LlmAutoConfigMetadataLoader
import com.embabel.common.ai.autoconfig.ProviderInitialization
import com.embabel.common.ai.autoconfig.RegisteredModel
import com.embabel.common.ai.model.PerTokenPricingModel
import com.embabel.common.ai.model.PricingModel
import com.embabel.common.util.ExcludeFromJacocoGeneratedReport
import com.embabel.common.util.resolveApiKey
import io.micrometer.observation.ObservationRegistry
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.beans.factory.config.ConfigurableBeanFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.client.RestClient
import org.springframework.web.reactive.function.client.WebClient

/**
 * Configuration properties for Gemini models.
 * These properties are bound from the Spring configuration with the prefix
 * "embabel.agent.platform.models.gemini" and control retry behavior
 * when calling Google Gemini APIs.
 */
@ConfigurationProperties(prefix = PREFIX)
class GeminiProperties : OpenAiCompatibleClientProperties(), RetryProperties {
    /**
     * Base URL for Gemini API requests.
     */
    var baseUrl: String? = null

    /**
     * API key for authenticating with Gemini services.
     */
    var apiKey: String? = null

    /**
     *  Maximum number of attempts.
     */
    override var maxAttempts: Int = 10

    /**
     * Initial backoff interval (in milliseconds).
     */
    override var backoffMillis: Long = 5000L

    /**
     * Backoff interval multiplier.
     */
    override var backoffMultiplier: Double = 5.0

    /**
     * Maximum backoff interval (in milliseconds).
     */
    override var backoffMaxInterval: Long = 180000L

    override val propertyPrefix: String = PREFIX
    companion object {
        const val PREFIX  = "embabel.agent.platform.models.gemini"
    }
}

/**
 * Configuration class for Google Gemini models.
 * This class dynamically loads and registers Gemini models from YAML configuration,
 * using OpenAI-compatible API endpoints for seamless integration.
 *
 * Models are loaded from `classpath:models/gemini-models.yml` and registered
 * as Spring beans at startup via @PostConstruct.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(GeminiProperties::class)
@ExcludeFromJacocoGeneratedReport(reason = "Gemini configuration can't be unit tested")
class GeminiModelsConfig(
    @param:Value("\${GEMINI_BASE_URL:#{null}}")
    private val envBaseUrl: String?,
    @param:Value("\${GEMINI_API_KEY:#{null}}")
    private val envApiKey: String?,
    observationRegistry: ObjectProvider<ObservationRegistry>,
    private val properties: GeminiProperties,
    private val configurableBeanFactory: ConfigurableBeanFactory,
    private val modelLoader: LlmAutoConfigMetadataLoader<GeminiModelDefinitions> = GeminiModelLoader(),
    @Qualifier("aiModelRestClientBuilder")
    restClientBuilder: ObjectProvider<RestClient.Builder>,
    @Qualifier("aiModelWebClientBuilder")
    webClientBuilder: ObjectProvider<WebClient.Builder>,
) : OpenAiCompatibleModelFactory(
    baseUrl = envBaseUrl ?: properties.baseUrl ?: DEFAULT_BASE_URL,
    apiKey = resolveApiKey(
        envApiKey = envApiKey,
        propertyApiKey = properties.apiKey,
        missingKeyMessage = "Gemini API key required: set GEMINI_API_KEY env var or embabel.agent.platform.models.gemini.api-key",
    ),
    completionsPath = null,
    embeddingsPath = null,
    observationRegistry = observationRegistry.getIfUnique { ObservationRegistry.NOOP },
    restClientBuilder = restClientBuilder,
    webClientBuilder = webClientBuilder,
    timeouts = properties.clientTimeouts(),
) {

    init {
        logger.info("Google Gemini models are available: {}", properties)
    }

    companion object {
        private const val DEFAULT_BASE_URL = "https://generativelanguage.googleapis.com/v1beta/openai"
    }

    @Bean
    fun geminiModelsInitializer(): ProviderInitialization {
        val registeredLlms = buildList {
            modelLoader
                .loadAutoConfigMetadata().models.forEach { modelDef ->
                    try {
                        val llm = createGeminiLlm(modelDef)

                        // Register as singleton bean with the configured bean name
                        configurableBeanFactory.registerSingleton(modelDef.name, llm)
                        add(RegisteredModel(beanName = modelDef.name, modelId = modelDef.modelId))

                        logger.info(
                            "Registered Gemini model bean: {} -> {}",
                            modelDef.name, modelDef.modelId
                        )
                    } catch (e: Exception) {
                        logger.error(
                            "Failed to create model: {} ({})",
                            modelDef.name, modelDef.modelId, e
                        )
                        throw e
                    }
                }
        }

        return ProviderInitialization(
            provider = GeminiModels.PROVIDER,
            registeredLlms = registeredLlms,
        ).also { logger.info(it.summary()) }
    }

    /**
     * Creates an individual Gemini LLM from configuration.
     * Uses OpenAI-compatible API format via the parent factory.
     */
    private fun createGeminiLlm(modelDef: GeminiModelDefinition): LlmService<*> {
        return openAiCompatibleLlm(
            modelDef.modelId,
            modelDef.pricingModel?.let {
                PerTokenPricingModel(
                    usdPer1mInputTokens = it.usdPer1mInputTokens,
                    usdPer1mOutputTokens = it.usdPer1mOutputTokens,
                )
            } as PricingModel,
            provider = GeminiModels.PROVIDER,
            knowledgeCutoffDate = modelDef.knowledgeCutoffDate,
            optionsConverter = OpenAiChatOptionsConverter,
            retryTemplate = properties.retryTemplate(modelDef.modelId)
        )
    }
}
