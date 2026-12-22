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
package com.embabel.agent.config.models.anthropic

import com.embabel.agent.anthropic.AnthropicModelFactory
import com.embabel.agent.anthropic.AnthropicNativeThinkingExtractor
import com.embabel.agent.anthropic.AnthropicNativeUsageReader
import com.embabel.agent.anthropic.AnthropicOptionsConverter
import com.embabel.agent.anthropic.ClaudeCapabilities
import com.anthropic.models.messages.ThinkingConfigAdaptive
import com.embabel.agent.anthropic.ThinkingMode
import com.embabel.agent.api.models.AnthropicModels
import com.embabel.agent.config.models.anthropic.AnthropicProperties.Companion.PREFIX
import com.embabel.agent.spi.LlmService
import com.embabel.agent.spi.common.RetryProperties
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.agent.spi.support.springai.SpringAiNativeStructuredOutputConfigurer
import com.embabel.common.ai.autoconfig.LlmAutoConfigMetadataLoader
import com.embabel.common.ai.autoconfig.ProviderInitialization
import com.embabel.common.ai.autoconfig.RegisteredModel
import com.embabel.common.ai.model.withAnthropicCacheRateDefaults
import com.embabel.common.util.ExcludeFromJacocoGeneratedReport
import com.embabel.common.util.resolveApiKey
import io.micrometer.observation.ObservationRegistry
import org.springframework.ai.anthropic.AnthropicChatModel
import org.springframework.ai.anthropic.AnthropicChatOptions
import org.springframework.ai.model.tool.ToolCallingManager
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.beans.factory.config.ConfigurableBeanFactory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.client.RestClient


/**
 * Configuration properties for Anthropic models.
 * These properties are bound from the Spring configuration with the prefix
 * "embabel.agent.platform.models.anthropic" and control retry behavior
 * when calling Anthropic APIs.
 */
@ConfigurationProperties(prefix = PREFIX)
class AnthropicProperties : RetryProperties {
    /**
     * Base URL for Anthropic API requests.
     */
    var baseUrl: String? = null

    /**
     * API key for authenticating with Anthropic services.
     */
    var apiKey: String? = null

    /**
     * Workspace to use, for an API key that is not scoped to one.
     */
    var workspaceId: String? = null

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
        const val PREFIX  = "embabel.agent.platform.models.anthropic"
    }
}


/**
 * Configuration class for Anthropic models.
 * Extends [AnthropicModelFactory] so that the API client construction is shared
 * with the BYOK path. This class adds the Spring autoconfigure wiring on top:
 * loading model definitions from YAML, registering them as beans, and applying
 * the retry policy from [AnthropicProperties].
 *
 * @param envWorkspaceId Workspace ID from `ANTHROPIC_WORKSPACE_ID`. A nonblank value
 * takes precedence over `embabel.agent.platform.models.anthropic.workspace-id`.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AnthropicProperties::class)
@ExcludeFromJacocoGeneratedReport(reason = "Anthropic configuration can't be unit tested")
class AnthropicModelsConfig(
    @param:Value("\${ANTHROPIC_BASE_URL:#{null}}")
    private val envBaseUrl: String?,
    @param:Value("\${ANTHROPIC_API_KEY:#{null}}")
    private val envApiKey: String?,
    private val properties: AnthropicProperties,
    observationRegistry: ObjectProvider<ObservationRegistry>,
    @Qualifier("aiModelRestClientBuilder")
    restClientBuilder: ObjectProvider<RestClient.Builder>,
    private val configurableBeanFactory: ConfigurableBeanFactory,
    private val modelLoader: LlmAutoConfigMetadataLoader<AnthropicModelDefinitions> = AnthropicModelLoader(),
    private val nativeStructuredOutputConfigurer: SpringAiNativeStructuredOutputConfigurer =
        SpringAiNativeStructuredOutputConfigurer.NOOP,
    @param:Value("\${ANTHROPIC_WORKSPACE_ID:#{null}}")
    private val envWorkspaceId: String? = null,
) : AnthropicModelFactory(
    apiKey = resolveApiKey(
        envApiKey = envApiKey,
        propertyApiKey = properties.apiKey,
        missingKeyMessage = "Anthropic API key required: set ANTHROPIC_API_KEY env var or embabel.agent.platform.models.anthropic.api-key",
    ),
    baseUrl = envBaseUrl ?: properties.baseUrl,
    observationRegistry = observationRegistry.getIfUnique { ObservationRegistry.NOOP },
    restClientBuilder = restClientBuilder,
    workspaceId = envWorkspaceId?.takeIf { it.isNotBlank() } ?: properties.workspaceId,
) {

    init {
        logger.info("Anthropic models are available: {}", properties)
    }

    @Bean
    fun anthropicModelsInitializer(): ProviderInitialization {
        val definitions = modelLoader.loadAutoConfigMetadata()
        val effectiveModels = definitions.effectiveModels()
        val registeredLlms = buildList {
            effectiveModels.forEach { modelDef ->
                try {
                    val llm = createAnthropicLlm(modelDef)

                        // Register as singleton bean with the configured bean name
                        configurableBeanFactory.registerSingleton(modelDef.name, llm)
                        add(RegisteredModel(beanName = modelDef.name, modelId = modelDef.modelId))

                        logger.info(
                            "Registered Anthropic model bean: {} -> {}",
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
            provider = AnthropicModels.PROVIDER,
            registeredLlms = registeredLlms,
        ).also { logger.info(it.summary()) }
    }

    /**
     * Creates an individual Anthropic model from configuration, applying full model
     * definition settings (thinking mode, token budgets, pricing, etc.) that are not
     * needed in the BYOK path.
     *
     * Spring AI 2.0 dropped the spring-retry `RetryTemplate` parameter on the chat model
     * builder; retries are wrapped at the ChatClientLlmOperations layer instead.
     */
    private fun createAnthropicLlm(modelDef: AnthropicModelDefinition): LlmService<*> {
        val defaultOptions = createDefaultOptions(modelDef)
        val chatModel = AnthropicChatModel
            .builder()
            .options(defaultOptions)
            .anthropicClient(syncClient())
            .anthropicClientAsync(asyncClient())
            .toolCallingManager(
                ToolCallingManager.builder()
                    .observationRegistry(observationRegistry)
                    .build()
            )
            .observationRegistry(observationRegistry)
            .build()

        return SpringAiLlmService(
            name = modelDef.modelId,
            chatModel = chatModel,
            provider = AnthropicModels.PROVIDER,
            optionsConverter = AnthropicOptionsConverter.declaring(modelDef.thinking?.canBeDisabled, defaultOptions.outputConfig),
            thinkingSupported = true,
            knowledgeCutoffDate = modelDef.knowledgeCutoffDate,
            pricingModel = modelDef.pricingModel?.withAnthropicCacheRateDefaults(),
            nativeStructuredOutputConfigurer = nativeStructuredOutputConfigurer,
            nativeThinkingExtractor = AnthropicNativeThinkingExtractor,
            nativeSupport = modelDef.nativeSupport,
            // Since Spring AI 2.0.3, AnthropicChatModel's promptTokens already includes cache reads and writes.
            promptTokensExcludeCache = false,
            nativeUsageReader = AnthropicNativeUsageReader,
        )
    }

    /**
     * Creates default options for a model based on YAML configuration.
     *
     * Spring AI 2.0 replaced the `AnthropicApi.ChatCompletionRequest.ThinkingConfig`
     * constructor with first-class `thinkingEnabled(tokenBudget)` / `thinkingDisabled()`
     * / `thinkingAdaptive()` methods on the options builder.
     */
    private fun createDefaultOptions(modelDef: AnthropicModelDefinition): AnthropicChatOptions {
        val caps = ClaudeCapabilities.of(modelDef.modelId)
        val tokenBudget = modelDef.thinking?.tokenBudget?.takeIf { it > 0 }
        val thinkingModeDecision = ClaudeCapabilities.resolveThinking(modelDef.modelId, tokenBudget)
        return AnthropicChatOptions.builder()
            .model(modelDef.modelId)
            .maxTokens(modelDef.maxTokens)
            .apply {
                when (thinkingModeDecision) {
                    is ThinkingMode.Omit        -> Unit // do not set "thinking" — Claude 5.1+, Fable 5 and Mythos 5 reject thinking.type="disabled" with HTTP 400
                    is ThinkingMode.Disabled    -> thinkingDisabled()
                    is ThinkingMode.Adaptive    -> { thinkingAdaptive(ThinkingConfigAdaptive.Display.SUMMARIZED); effort(thinkingModeDecision.effort) }
                    is ThinkingMode.BudgetBased -> thinkingEnabled(thinkingModeDecision.budgetTokens)
                }
                // Claude ≥4.7 rejects non-default temperature, topP and topK whatever the thinking mode.
                if (caps.acceptsSampling) { // Claude <4.7
                    modelDef.topK?.let { topK(it) }
                    modelDef.topP?.let { topP(it) }
                    temperature(modelDef.temperature)
                } else { // Claude ≥4.7
                    // Warns only for non-default values; runs once per model at startup.
                    ClaudeCapabilities.warnAboutIgnoredSampling(modelDef.modelId, modelDef.temperature, modelDef.topP, modelDef.topK)
                }
            }
            .build()
    }
}
