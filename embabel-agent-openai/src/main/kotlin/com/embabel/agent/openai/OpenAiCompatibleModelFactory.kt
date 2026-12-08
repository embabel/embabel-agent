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
package com.embabel.agent.openai

import com.embabel.agent.api.models.AtlasCloudModels
import com.embabel.agent.api.models.DeepSeekModels
import com.embabel.agent.api.models.GeminiModels
import com.embabel.agent.api.models.GoogleGenAiModels
import com.embabel.agent.api.models.MistralAiModels
import com.embabel.agent.api.models.OpenAiModels
import com.embabel.agent.config.models.openai.OpenAiApiFormat
import com.embabel.agent.config.models.openai.OpenAiModelDefinition
import com.embabel.agent.config.models.openai.OpenAiModelLoader
import com.embabel.agent.config.models.openai.OpenAiNativeStructuredOutputConfigurer
import com.embabel.agent.config.models.openai.SupportFeaturesConfiguration
import com.embabel.agent.config.models.openai.OpenAiResponsesChatModel
import com.embabel.agent.config.models.openai.OpenAiResponsesOptions
import com.embabel.agent.spi.LlmService
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.agent.spi.support.springai.SpringAiNativeStructuredOutputConfigurer
import com.embabel.agent.spi.support.springai.SpringAiNativeUsageReader
import com.embabel.chat.UserMessage
import com.embabel.common.ai.autoconfig.NativeSupport
import com.embabel.common.ai.model.*
import com.embabel.common.byok.ByokFactory
import com.embabel.common.byok.InvalidApiKeyException
import com.embabel.common.byok.firstOfType
import com.embabel.common.byok.requireUsableApiKey
import com.embabel.common.byok.validatedEmbeddingService
import com.embabel.common.util.ObjectProviders
import com.fasterxml.jackson.databind.ObjectMapper
import com.openai.client.OpenAIClient
import com.openai.client.OpenAIClientAsync
import com.openai.client.OpenAIClientAsyncImpl
import com.openai.client.OpenAIClientImpl
import com.openai.client.okhttp.OpenAIOkHttpClient
import com.openai.client.okhttp.OpenAIOkHttpClientAsync
import com.openai.core.ClientOptions
import com.openai.errors.OpenAIServiceException
import io.micrometer.observation.ObservationRegistry
import org.jetbrains.annotations.ApiStatus
import org.springframework.ai.openai.http.okhttp.OpenAiHttpClientBuilderCustomizer
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.model.tool.ToolCallingManager
import org.springframework.ai.openai.OpenAiChatModel
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.openai.OpenAiChatOptions
import org.springframework.beans.factory.ObjectProvider
import org.springframework.retry.support.RetryTemplate
import org.springframework.web.client.RestClient
import org.springframework.web.reactive.function.client.WebClient
import java.net.URI
import java.time.LocalDate

/**
 * Generic support for OpenAI compatible models.
 * Use to register LLM beans.
 *
 * Spring AI 2.0 swapped its hand-rolled `OpenAiApi` for the official openai-java SDK
 * (`OpenAIClient`). The migration removes Spring's `RestClient`/`WebClient` from the
 * HTTP path entirely — the SDK uses OkHttp internally. The [restClientBuilder] and
 * [webClientBuilder] parameters are kept for source compatibility with the previous
 * constructor signature but are no longer wired into HTTP calls. Likewise, retries
 * are now wrapped at the ChatClientLlmOperations layer via spring-retry, so any
 * `retryTemplate` argument here is a no-op.
 *
 * @param baseUrl The base URL of the OpenAI API. Null for OpenAI default.
 * @param apiKey The API key for the OpenAI compatible provider, or null for no authentication.
 * @param completionsPath Custom completions endpoint path (no longer settable on the
 *   openai-java SDK; logged as a warning and ignored — bake the full path into [baseUrl]).
 * @param embeddingsPath Custom embeddings endpoint path (same caveat as [completionsPath]).
 * @param httpHeaders Extra headers sent on every request, applied via OpenAIClient builder.
 * @param observationRegistry Micrometer registry for Spring AI's chat model instrumentation.
 * @param restClientBuilder Unused since Spring AI 2.0; retained for source compatibility.
 * @param webClientBuilder Unused since Spring AI 2.0; retained for source compatibility.
 * @param httpClientCustomizers Zero-or-more [OpenAiHttpClientBuilderCustomizer] beans to apply
 *   to the OkHttp client (proxy, TLS, interceptors, Micrometer, etc.). When none are present the
 *   factory uses a plain [OpenAIOkHttpClient] builder, preserving existing behaviour.
 * @param timeouts Connect and read timeouts for every client this factory builds, chat and embedding.
 *   Required here, so that a call naming it reaches this constructor. A call that does not name it
 *   reaches the secondary constructor, which has the signature this class had before timeouts were
 *   configurable and passes [OpenAiClientTimeouts.DEFAULT].
 */
open class OpenAiCompatibleModelFactory(
    val baseUrl: String?,
    private val apiKey: String?,
    private val completionsPath: String? = null,
    private val embeddingsPath: String? = null,
    private val httpHeaders: Map<String, String> = emptyMap(),
    private val observationRegistry: ObservationRegistry = ObservationRegistry.NOOP,
    @Suppress("UNUSED_PARAMETER")
    restClientBuilder: ObjectProvider<RestClient.Builder> = ObjectProviders.empty(),
    @Suppress("UNUSED_PARAMETER")
    webClientBuilder: ObjectProvider<WebClient.Builder> = ObjectProviders.empty(),
    private val httpClientCustomizers: ObjectProvider<OpenAiHttpClientBuilderCustomizer> = ObjectProviders.empty(),
    protected val timeouts: OpenAiClientTimeouts,
) : AutoCloseable {

    /**
     * The constructor as it was before timeouts were configurable, kept so that code compiled
     * against it, Kotlin default arguments included, still links. Uses [OpenAiClientTimeouts.DEFAULT].
     */
    @JvmOverloads
    constructor(
        baseUrl: String?,
        apiKey: String?,
        completionsPath: String? = null,
        embeddingsPath: String? = null,
        httpHeaders: Map<String, String> = emptyMap(),
        observationRegistry: ObservationRegistry = ObservationRegistry.NOOP,
        restClientBuilder: ObjectProvider<RestClient.Builder> = ObjectProviders.empty(),
        webClientBuilder: ObjectProvider<WebClient.Builder> = ObjectProviders.empty(),
        httpClientCustomizers: ObjectProvider<OpenAiHttpClientBuilderCustomizer> = ObjectProviders.empty(),
    ) : this(
        baseUrl = baseUrl,
        apiKey = apiKey,
        completionsPath = completionsPath,
        embeddingsPath = embeddingsPath,
        httpHeaders = httpHeaders,
        observationRegistry = observationRegistry,
        restClientBuilder = restClientBuilder,
        webClientBuilder = webClientBuilder,
        httpClientCustomizers = httpClientCustomizers,
        timeouts = OpenAiClientTimeouts.DEFAULT,
    )

    companion object {

        /**
         * Binary compatibility: the `openAiCompatibleLlm$default` that Kotlin callers compiled before
         * `nativeUsageReader` link to. Bit `i` of [mask] set means argument `i` was omitted.
         */
        @Suppress("UNUSED_PARAMETER")
        @JvmStatic
        @JvmName("openAiCompatibleLlm\$default")
        @Deprecated("Binary compatibility only", level = DeprecationLevel.HIDDEN)
        fun openAiCompatibleLlmDefault(
            self: OpenAiCompatibleModelFactory, model: String, pricingModel: PricingModel, provider: String,
            knowledgeCutoffDate: LocalDate?, optionsConverter: OptionsConverter?, retryTemplate: RetryTemplate?,
            forwardsReasoningEffort: Boolean, mask: Int, marker: Any?,
        ): LlmService<*> = self.openAiCompatibleLlm(
            model = model,
            pricingModel = pricingModel,
            provider = provider,
            knowledgeCutoffDate = knowledgeCutoffDate,
            optionsConverter = if (mask and (1 shl 4) != 0) OpenAiChatOptionsConverter else optionsConverter!!,
            retryTemplate = retryTemplate,
            forwardsReasoningEffort = if (mask and (1 shl 6) != 0) {
                provider.equals(OpenAiModels.PROVIDER, ignoreCase = true)
            } else {
                forwardsReasoningEffort
            },
        )

        /**
         * Gemini's reader for Gemini, OpenAI's for every other provider. Gemini's own module names the
         * provider [GeminiModels.PROVIDER]; a user's own key reaches the same endpoint as [GoogleGenAiModels.PROVIDER].
         */
        private fun defaultNativeUsageReader(provider: String): SpringAiNativeUsageReader =
            if (provider.equals(GeminiModels.PROVIDER, ignoreCase = true) ||
                provider.equals(GoogleGenAiModels.PROVIDER, ignoreCase = true)
            ) GeminiNativeUsageReader else OpenAiNativeUsageReader

        private val RESPONSES_OBJECT_MAPPER = ObjectMapper()
        private const val OPENAI_API_HOST = "api.openai.com"
        private val OPEN_AI = ProviderEndpoint(OpenAiModels.PROVIDER, null)
        private val DEEP_SEEK = ProviderEndpoint(DeepSeekModels.PROVIDER, "https://api.deepseek.com")
        private val MISTRAL = ProviderEndpoint(MistralAiModels.PROVIDER, "https://api.mistral.ai/v1")
        private val GEMINI = ProviderEndpoint(
            GoogleGenAiModels.PROVIDER,
            "https://generativelanguage.googleapis.com/v1beta/openai",
        )
        private val ATLAS_CLOUD = ProviderEndpoint(AtlasCloudModels.PROVIDER, "https://api.atlascloud.ai/v1")

        private val ENDPOINTS_BY_PROVIDER: Map<String, ProviderEndpoint> =
            listOf(OPEN_AI, DEEP_SEEK, MISTRAL, GEMINI, ATLAS_CLOUD)
                .associateBy { it.provider.lowercase() }

        /** The shipped OpenAI catalog by model id, read once, with its native-support defaults merged. */
        private val CATALOG: Map<String, OpenAiModelDefinition> by lazy {
            OpenAiModelLoader().loadAutoConfigMetadata().effectiveModels().associateBy { it.modelId }
        }

        /** The catalog entry [llm] builds from, or null when [provider] is not OpenAI or [model] is not listed. */
        internal fun catalogDefinitionFor(provider: String, model: String): OpenAiModelDefinition? =
            if (provider.equals(OpenAiModels.PROVIDER, ignoreCase = true)) CATALOG[model] else null

        /**
         * The options converter a catalog model's `special_handling` calls for. Canonical DEFAULT and
         * GPT5_FAMILY map back to the shared objects so identity checks and equals-based wiring hold.
         */
        internal fun optionsConverterFor(capabilities: ModelCapabilities): OptionsConverter = when (capabilities) {
            ModelCapabilities.DEFAULT -> StandardOpenAiOptionsConverter
            ModelCapabilities.GPT5_FAMILY -> Gpt5ChatOptionsConverter
            else -> CapabilityAwareOpenAiOptionsConverter(capabilities)
        }

        internal fun SupportFeaturesConfiguration?.toModelCapabilities(): ModelCapabilities =
            this?.let {
                ModelCapabilities(
                    supportsTemperature = it.supportsTemperature,
                    supportsTopP = it.supportsTopP,
                    supportsFrequencyPenalty = it.supportsFrequencyPenalty,
                    supportsPresencePenalty = it.supportsPresencePenalty,
                    usesMaxCompletionTokens = it.usesMaxCompletionTokens,
                )
            } ?: ModelCapabilities.DEFAULT

        /**
         * The endpoint for [provider], or null if this module does not speak to it.
         *
         * Lets a caller holding only a provider name - a user's stored credential, say - build a
         * service for any provider this module supports, without repeating the base URLs. Every
         * such copy is a place to mistype a URL or fall behind one that changes.
         *
         * Null means "not one of ours", which is distinct from [ProviderEndpoint.baseUrl] being
         * null: OpenAI itself is supported and takes the SDK default.
         */
        @JvmStatic
        fun endpointFor(provider: String): ProviderEndpoint? =
            ENDPOINTS_BY_PROVIDER[provider.trim().lowercase()]

        /**
         * Returns a [ByokSpec] for OpenAI.
         * Validates against [OpenAiModels.GPT_41_MINI] by default.
         */
        fun openAi(apiKey: String): ByokSpec =
            ByokSpec(OPEN_AI.baseUrl, apiKey, OpenAiModels.GPT_41_MINI, OPEN_AI.provider)

        /**
         * Returns a [ByokSpec] for DeepSeek (OpenAI-compatible endpoint).
         * Validates against [DeepSeekModels.DEEPSEEK_V4_FLASH] by default.
         *
         * Note: uses the OpenAI wire protocol, not the native Spring AI DeepSeek client.
         */
        fun deepSeek(apiKey: String): ByokSpec =
            ByokSpec(DEEP_SEEK.baseUrl, apiKey, DeepSeekModels.DEEPSEEK_V4_FLASH, DEEP_SEEK.provider)

        /**
         * Returns a [ByokSpec] for Mistral AI (OpenAI-compatible endpoint).
         * Validates against [MistralAiModels.MINISTRAL_3_8B] by default.
         *
         * Note: uses the OpenAI wire protocol, not the native Spring AI Mistral client.
         */
        fun mistral(apiKey: String): ByokSpec =
            ByokSpec(MISTRAL.baseUrl, apiKey, MistralAiModels.MINISTRAL_3_8B, MISTRAL.provider)

        /**
         * Returns a [ByokSpec] for Google Gemini (OpenAI-compatible endpoint).
         * Validates against [GoogleGenAiModels.GEMINI_3_5_FLASH_LITE] by default.
         */
        fun gemini(apiKey: String): ByokSpec =
            ByokSpec(GEMINI.baseUrl, apiKey, GoogleGenAiModels.GEMINI_3_5_FLASH_LITE, GEMINI.provider)

        /**
         * Returns a [ByokSpec] for Atlas Cloud (OpenAI-compatible endpoint).
         * Validates against [AtlasCloudModels.QWEN3_5_FLASH] by default.
         */
        fun atlasCloud(apiKey: String): ByokSpec =
            ByokSpec(ATLAS_CLOUD.baseUrl, apiKey, AtlasCloudModels.QWEN3_5_FLASH, ATLAS_CLOUD.provider)

        /**
         * Returns a [ByokSpec] for a custom OpenAI-compatible provider.
         *
         * Both [validationModel] and [validationProvider] are required — there is no
         * sensible default for an arbitrary endpoint.
         *
         * Use this as the basis for a provider-specific extension function:
         * ```kotlin
         * fun OpenAiCompatibleModelFactory.Companion.myProvider(apiKey: String) =
         *     OpenAiCompatibleModelFactory.byok(
         *         baseUrl = "https://api.myprovider.com",
         *         apiKey = apiKey,
         *         validationModel = "my-model-small",
         *         validationProvider = "MyProvider",
         *     )
         * ```
         */
        fun byok(
            baseUrl: String?,
            apiKey: String,
            validationModel: String,
            validationProvider: String,
        ): ByokSpec = ByokSpec(baseUrl, apiKey, validationModel, validationProvider)

        /**
         * Returns a [ByokEmbeddingSpec] for OpenAI.
         *
         * [model] is required — see [ByokEmbeddingSpec] for why an embedding model is never
         * defaulted or detected.
         */
        fun openAiEmbedding(
            apiKey: String,
            model: String,
            pricingModel: PricingModel? = null,
        ): ByokEmbeddingSpec =
            ByokEmbeddingSpec(null, apiKey, model, OpenAiModels.PROVIDER, pricingModel)

        /**
         * Returns a [ByokEmbeddingSpec] for a custom OpenAI-compatible provider.
         *
         * ```kotlin
         * OpenAiCompatibleModelFactory.byokEmbedding(
         *     baseUrl = "https://api.myprovider.com",
         *     apiKey = apiKey,
         *     model = "my-embed-small",
         *     provider = "MyProvider",
         * )
         * ```
         */
        fun byokEmbedding(
            baseUrl: String?,
            apiKey: String,
            model: String,
            provider: String,
            pricingModel: PricingModel? = null,
        ): ByokEmbeddingSpec =
            ByokEmbeddingSpec(baseUrl, apiKey, model, provider, pricingModel)
    }

    /**
     * Where an OpenAI-compatible provider lives, under the name this framework knows it by.
     *
     * [provider] is the canonical constant - `OpenAiModels.PROVIDER` and friends - rather than
     * whatever spelling a caller looked it up with, so a service built from a stored credential
     * reports the same provider as one built from configuration.
     *
     * A null [baseUrl] means the SDK default, which is OpenAI's own endpoint.
     */
    data class ProviderEndpoint(
        val provider: String,
        val baseUrl: String?,
    )

    /**
     * A self-contained BYOK spec for an OpenAI-compatible provider. Implements [ByokFactory]
     * so it can be passed directly to [com.embabel.common.byok.detectProvider].
     *
     * Obtained via the companion factory methods ([openAi], [deepSeek], [mistral], [gemini],
     * [atlasCloud], or [byok] for custom providers). Use [validating] to override the default
     * validation model and provider — for example if the key only grants access to a specific
     * model tier.
     */
    class ByokSpec internal constructor(
        private val baseUrl: String?,
        private val apiKey: String,
        private val validationModel: String,
        private val validationProvider: String,
        private val observationRegistry: ObservationRegistry = ObservationRegistry.NOOP,
        private val timeouts: OpenAiClientTimeouts = OpenAiClientTimeouts.DEFAULT,
    ) : ByokFactory<LlmService<*>> {

        /**
         * Returns a new [ByokSpec] with the given model and provider used for the
         * key-validation probe.
         *
         * ```kotlin
         * OpenAiCompatibleModelFactory.openAi(userKey)
         *     .validating(OpenAiModels.GPT_6_LUNA, OpenAiModels.PROVIDER)
         * ```
         */
        fun validating(model: String, provider: String): ByokSpec =
            ByokSpec(baseUrl, apiKey, model, provider, observationRegistry, timeouts)

        /**
         * Returns a new [ByokSpec] whose clients, the validation probe's included, use [timeouts].
         *
         * ```kotlin
         * OpenAiCompatibleModelFactory.openAi(userKey)
         *     .withTimeouts(OpenAiClientTimeouts(read = Duration.ofMinutes(5)))
         * ```
         */
        fun withTimeouts(timeouts: OpenAiClientTimeouts): ByokSpec =
            ByokSpec(baseUrl, apiKey, validationModel, validationProvider, observationRegistry, timeouts)

        override fun buildValidated(): LlmService<*> =
            OpenAiCompatibleModelFactory(
                baseUrl = baseUrl,
                apiKey = apiKey,
                observationRegistry = observationRegistry,
                timeouts = timeouts,
            )
                .buildOwnedLlm {
                    buildValidated(
                        model = validationModel,
                        pricingModel = PricingModel.ALL_YOU_CAN_EAT,
                        provider = validationProvider,
                        knowledgeCutoffDate = null,
                    )
                }
    }

    /**
     * A self-contained BYOK spec that validates an API key and returns a ready
     * [EmbeddingService], so a key supplied *after* startup can activate an embedding model
     * without a restart.
     *
     * Obtained via [openAiEmbedding] or [byokEmbedding].
     *
     * Deliberately unlike [ByokSpec] in two ways, because an embedding model is not the same
     * kind of thing as an LLM:
     *
     * 1. **No provider detection.** An LLM is stateless per call, so racing candidate factories
     *    and taking whichever accepts the key is a fine answer. An embedding model is a schema
     *    commitment: the vector index is built at a fixed dimension and every stored vector must
     *    share that model and dimension. Which provider answers first must not decide the index
     *    dimension, so this type is not intended for
     *    [com.embabel.common.byok.detectProvider] and the model is always explicit.
     * 2. **Installation or world scope, not per-user.** Per-user LLM keys are coherent; per-user
     *    *embedding* keys are not, because vectors from different models and dimensions would
     *    land in one shared index. The dimension is a property of the store, not of the user.
     *    Do not inherit a per-user credential story here.
     *
     * The returned service reports the dimension actually observed during validation, so a
     * caller writing into an existing index can compare it against that index's width before
     * storing anything. That check belongs to whatever owns the index, not here.
     *
     * Changing the embedding model of an existing corpus still requires re-embedding it. This
     * type only builds and validates a service from a runtime-supplied key.
     */
    class ByokEmbeddingSpec internal constructor(
        private val baseUrl: String?,
        private val apiKey: String,
        private val model: String,
        private val provider: String,
        private val pricingModel: PricingModel? = null,
        private val observationRegistry: ObservationRegistry = ObservationRegistry.NOOP,
        private val timeouts: OpenAiClientTimeouts = OpenAiClientTimeouts.DEFAULT,
    ) : ByokFactory<EmbeddingService> {

        /**
         * Returns a new [ByokEmbeddingSpec] whose client, the validation probe's included, uses
         * [timeouts]. A large embedding batch is the usual reason to raise the read timeout.
         */
        fun withTimeouts(timeouts: OpenAiClientTimeouts): ByokEmbeddingSpec =
            ByokEmbeddingSpec(baseUrl, apiKey, model, provider, pricingModel, observationRegistry, timeouts)

        override fun buildValidated(): EmbeddingService =
            OpenAiCompatibleModelFactory(
                baseUrl = baseUrl,
                apiKey = apiKey,
                observationRegistry = observationRegistry,
                timeouts = timeouts,
            )
                .buildOwnedEmbedding {
                    buildValidatedEmbeddingService(
                        model = model,
                        provider = provider,
                        pricingModel = pricingModel,
                    )
                }
    }

    protected val logger: Logger = LoggerFactory.getLogger(javaClass)

    // Subclasses should add their own more specific logging
    init {
        logger.info(
            "Open AI compatible models are available at {}. API key is {}",
            baseUrl ?: "default OpenAI location",
            if (apiKey == null) "not set" else "set",
        )
        if (completionsPath != null) {
            logger.warn(
                "completionsPath '{}' is no longer honoured by Spring AI 2.0 (openai-java SDK uses fixed endpoint paths). " +
                        "Bake the path into baseUrl instead.",
                completionsPath,
            )
        }
        if (embeddingsPath != null) {
            logger.warn(
                "embeddingsPath '{}' is no longer honoured by Spring AI 2.0 (openai-java SDK uses fixed endpoint paths).",
                embeddingsPath,
            )
        }
    }

    /**
     * Shared OpenAI clients used by chat + embedding paths.
     *
     * Spring AI 2.0's `OpenAiChatModel` ctor builds an async client lazily via
     * `OpenAiSetup.setupAsyncClient(...)` if `.openAiClientAsync(...)` wasn't supplied —
     * and that fallback reads `OPENAI_API_KEY` from the environment. Tests that pass an
     * explicit sync client but omit the async one work only when `OPENAI_API_KEY` is
     * already set in the shell (which silently fails on CI). To stay platform-independent
     * we build **both** clients from our resolved credentials and wire both into the
     * chat model.
     */
    protected val openAiClient: OpenAIClient = buildSyncClient()
    protected val openAiClientAsync: OpenAIClientAsync = try {
        buildAsyncClient()
    } catch (failure: Throwable) {
        closeClient(logger) { openAiClient.close() }
        throw failure
    }

    private val clientOwnership = OpenAiClientOwnership(openAiClient, openAiClientAsync, logger)

    /** Close the clients still owned by this factory, including on Spring context shutdown. */
    override fun close() = clientOwnership.close()

    @ApiStatus.Internal
    fun buildOwnedLlm(
        model: String,
        pricingModel: PricingModel,
        provider: String,
        knowledgeCutoffDate: LocalDate?,
        apiFormatOverrides: Map<String, OpenAiApiFormat>,
    ): LlmService<*> = buildOwnedLlm {
        llm(model, pricingModel, provider, knowledgeCutoffDate, apiFormatOverrides)
    }

    @ApiStatus.Internal
    fun buildOwnedValidatedEmbedding(
        model: String,
        provider: String,
        pricingModel: PricingModel?,
    ): EmbeddingService = buildOwnedEmbedding {
        buildValidatedEmbeddingService(model, provider, pricingModel)
    }

    /** Build a single chat service with this temporary factory and transfer ownership to its model. */
    internal fun buildOwnedLlm(build: OpenAiCompatibleModelFactory.() -> LlmService<*>): LlmService<*> =
        clientOwnership.buildChatService { build(this) }

    /** Build a single embedding service with this temporary factory and transfer ownership to its model. */
    internal fun buildOwnedEmbedding(build: OpenAiCompatibleModelFactory.() -> EmbeddingService): EmbeddingService =
        clientOwnership.buildEmbeddingService { build(this) }

    private fun resolvedApiKey(): String =
        // SDK rejects null/blank API keys at build time even for no-auth local servers,
        // so substitute a placeholder when apiKey is null.
        apiKey ?: "no-auth"

    // When customizers are present: use SpringAiOpenAiHttpClient so the customizers can be applied.
    // When none are registered: fall back to the plain OpenAIOkHttpClient path (existing behaviour).
    private fun buildSyncClient(): OpenAIClient =
        buildCustomizedClientOptions()?.let { OpenAIClientImpl(it) } ?: createOpenAiClient()

    private fun buildAsyncClient(): OpenAIClientAsync =
        buildCustomizedClientOptions()?.let { OpenAIClientAsyncImpl(it) } ?: createOpenAiClientAsync()

    /**
     * Builds [ClientOptions] backed by a [SpringAiOpenAiHttpClient] with all registered
     * [OpenAiHttpClientBuilderCustomizer] beans applied — enabling proxy, TLS, interceptors,
     * and Micrometer hooks that the plain [OpenAIOkHttpClient] builder cannot receive.
     *
     * Returns `null` when no customizers are registered, signalling [buildSyncClient] and
     * [buildAsyncClient] to fall back to [createOpenAiClient] / [createOpenAiClientAsync]
     * and preserve existing behaviour.
     *
     * Called once per client ([buildSyncClient] and [buildAsyncClient] call it independently),
     * so sync and async clients receive separate [SpringAiOpenAiHttpClient] instances and
     * remain independently tunable.
     */
    private fun buildCustomizedClientOptions(): ClientOptions? {
        // Collect customizers in @Order / Ordered precedence; empty list → no-op path.
        val customizers: List<OpenAiHttpClientBuilderCustomizer> =
            httpClientCustomizers.orderedStream().toList()
        if (customizers.isEmpty()) return null

        logger.info(
            "Applying {} OpenAiHttpClientBuilderCustomizer(s) to OkHttp client at {}",
            customizers.size,
            baseUrl ?: "default OpenAI location",
        )
        customizers.forEach { logger.debug("  customizer: {}", it::class.java.name) }

        // Build the Spring AI OkHttp wrapper and let each customizer configure it
        // (proxy, TLS, interceptors, Micrometer registry, etc.).
        val springAiHttpClient = SpringAiOpenAiHttpClient.builder()
            .timeout(timeouts.toSdkTimeout())
            .observationRegistry(observationRegistry)
            .apply { customizers.forEach { it.customize(this) } }
            .build()

        // Wire the customized HTTP client into the SDK's ClientOptions so that
        // OpenAIClientImpl / OpenAIClientAsyncImpl use it instead of building their own.
        // The timeout is set here too: the SDK passes the ClientOptions timeout on every call,
        // and SpringAiOpenAiHttpClient lets that per-call value override its own.
        val builder = ClientOptions.builder()
            .httpClient(springAiHttpClient)
            .timeout(timeouts.toSdkTimeout())
            .apiKey(resolvedApiKey())
        if (baseUrl != null) builder.baseUrl(baseUrl)
        httpHeaders.forEach { (name, value) -> builder.putHeader(name, value) }
        return builder.build()
    }

    protected open fun createOpenAiClient(): OpenAIClient {
        val builder = OpenAIOkHttpClient.builder()
            .timeout(timeouts.toSdkTimeout())
            .apiKey(resolvedApiKey())
        if (baseUrl != null) {
            logger.info("Using custom OpenAI base URL: {}", baseUrl)
            builder.baseUrl(baseUrl)
        }
        httpHeaders.forEach { (name, value) -> builder.putHeader(name, value) }
        return builder.build()
    }

    protected open fun createOpenAiClientAsync(): OpenAIClientAsync {
        val builder = OpenAIOkHttpClientAsync.builder()
            .timeout(timeouts.toSdkTimeout())
            .apiKey(resolvedApiKey())
        if (baseUrl != null) {
            builder.baseUrl(baseUrl)
        }
        httpHeaders.forEach { (name, value) -> builder.putHeader(name, value) }
        return builder.build()
    }

    /**
     * An LLM served over the OpenAI chat-completions API by [provider].
     *
     * [forwardsReasoningEffort] says whether a reasoning effort set on the call's
     * [com.embabel.common.ai.model.LlmOptions] (see [withOpenAiReasoningEffort]) is sent as the
     * request's `reasoning_effort`. It defaults to OpenAI's own endpoint only, because not every
     * OpenAI-compatible server accepts the field; a provider whose server does - LM Studio, Docker
     * Model Runner - passes true, so a caller can turn a local thinking model's reasoning down.
     *
     * [nativeUsageReader] reads each call's provider usage. It defaults to Gemini's for Gemini, which
     * puts thinking only in `total_tokens`, and to OpenAI's for every other provider; a provider whose
     * endpoint counts tokens differently passes its own.
     */
    @JvmOverloads
    fun openAiCompatibleLlm(
        model: String,
        pricingModel: PricingModel,
        provider: String,
        knowledgeCutoffDate: LocalDate?,
        optionsConverter: OptionsConverter = OpenAiChatOptionsConverter,
        @Suppress("UNUSED_PARAMETER")
        retryTemplate: RetryTemplate? = null,
        forwardsReasoningEffort: Boolean = provider.equals(OpenAiModels.PROVIDER, ignoreCase = true),
        nativeUsageReader: SpringAiNativeUsageReader = defaultNativeUsageReader(provider),
    ): LlmService<*> {
        return SpringAiLlmService(
            name = model,
            chatModel = chatModelOf(model),
            provider = provider,
            optionsConverter = timeouts.optionsConverter(
                if (forwardsReasoningEffort) {
                    OpenAiReasoningEffortOptionsConverter(optionsConverter)
                } else {
                    optionsConverter
                }
            ),
            pricingModel = pricingModel,
            knowledgeCutoffDate = knowledgeCutoffDate,
            nativeUsageReader = nativeUsageReader,
        )
    }

    /**
     * An [LlmService] for [model] served over the OpenAI Responses API rather than Chat Completions.
     *
     * Use it for models that reject some Chat Completions features: the GPT-5.6 and GPT-6 tiers reject
     * function tools there unless reasoning is turned off, and the `*-pro` models are not served
     * there at all. Requests carry no sampling parameters and send the caller's limit as
     * `max_output_tokens`, which is what [Gpt5ChatOptionsConverter] prepares for. An explicit
     * reasoning effort ([withOpenAiReasoningEffort]) is forwarded whatever [provider] is called:
     * choosing this transport is choosing the Responses API, whose `reasoning` field it fills.
     *
     * LlmOptions are used to request native structured output when [nativeSupport] declares it.
     * Pass the
     * shipped OpenAI catalog's settings, `OpenAiModelLoader().loadAutoConfigMetadata().nativeSupportDefaults`,
     * to get what catalog models get, including the schema
     * compatibility check that falls back to prompt-based output. Without it, structured output
     * is prompt-based, as with [openAiCompatibleLlm].
     *
     * The transport does not stream. It sends a user message's images as `input_image` and other
     * media as `input_file`; OpenAI decides which file types it reads.
     */
    @JvmOverloads
    fun openAiResponsesLlm(
        model: String,
        pricingModel: PricingModel? = null,
        provider: String,
        knowledgeCutoffDate: LocalDate? = null,
        optionsConverter: OptionsConverter = Gpt5ChatOptionsConverter,
        nativeSupport: NativeSupport? = null,
    ): LlmService<*> = SpringAiLlmService(
        name = model,
        chatModel = responsesChatModelOf(model, provider),
        provider = provider,
        optionsConverter = timeouts.optionsConverter(OpenAiReasoningEffortOptionsConverter(optionsConverter)),
        pricingModel = pricingModel,
        knowledgeCutoffDate = knowledgeCutoffDate,
        thinkingSupported = true,
        nativeStructuredOutputConfigurer = OpenAiNativeStructuredOutputConfigurer,
        nativeSupport = nativeSupport,
        nativeUsageReader = OpenAiNativeUsageReader,
    )

    /**
     * An LLM for [model], built the way the shipped OpenAI catalog (`models/openai-models.yml`)
     * declares it when [provider] is OpenAI, the endpoint is OpenAI's own ([servesOpenAiCatalog]) and
     * the catalog lists [model] by its exact id: the
     * catalog's transport (Chat Completions or Responses), its options converter, and native
     * structured output. Any other provider or model gets [openAiCompatibleLlm].
     *
     * This is what a key supplied at runtime (BYOK) should build with. The GPT-5.6 and GPT-6 tiers
     * refuse tools, `temperature` and `max_tokens` on Chat Completions, so building them with
     * [openAiCompatibleLlm] yields a model that answers "hi" and fails the first real call. A new
     * model family with a constraint like that needs a catalog entry, not a change here.
     *
     * The match is on the exact model id, never on its shape: `deepseek-v4-pro` is not a `*-pro`
     * OpenAI model, and a dated snapshot the catalog does not list keeps today's behaviour.
     * [pricingModel] and [knowledgeCutoffDate] are the caller's; a null cutoff takes the catalog's.
     */
    @JvmOverloads
    fun llm(
        model: String,
        pricingModel: PricingModel,
        provider: String,
        knowledgeCutoffDate: LocalDate? = null,
    ): LlmService<*> = llm(
        model = model,
        pricingModel = pricingModel,
        provider = provider,
        knowledgeCutoffDate = knowledgeCutoffDate,
        apiFormatOverrides = emptyMap(),
    )

    /**
     * As above, with [apiFormatOverrides] replacing the catalog transport for application
     * compatibility. Kept separate so the published Kotlin default-argument method remains binary
     * compatible.
     */
    fun llm(
        model: String,
        pricingModel: PricingModel,
        provider: String,
        knowledgeCutoffDate: LocalDate?,
        apiFormatOverrides: Map<String, OpenAiApiFormat>,
    ): LlmService<*> {
        val definition = catalogDefinitionFor(provider, model)
            ?.let { it.copy(apiFormat = apiFormatOverrides[model] ?: it.apiFormat) }
            ?.takeIf { servesOpenAiCatalog }
            ?: return openAiCompatibleLlm(
                model = model,
                pricingModel = pricingModel,
                provider = provider,
                knowledgeCutoffDate = knowledgeCutoffDate,
            )
        return catalogLlm(
            definition = definition,
            provider = provider,
            pricingModel = pricingModel,
            knowledgeCutoffDate = knowledgeCutoffDate ?: definition.knowledgeCutoffDate,
        )
    }

    /**
     * Whether [llm] may follow the OpenAI catalog for this factory's endpoint: true for OpenAI's own
     * API. A gateway at another address that calls itself OpenAI may speak only Chat Completions,
     * and sending its catalog models to `/v1/responses` would turn a working key into a 404, so it
     * keeps [openAiCompatibleLlm]. A subclass for a gateway known to serve the Responses API can
     * override this.
     */
    protected open val servesOpenAiCatalog: Boolean
        get() = baseUrl == null || runCatching { URI(baseUrl).host }.getOrNull().equals(OPENAI_API_HOST, ignoreCase = true)

    /**
     * An LLM for a catalog [definition]: the transport it declares, the options converter its
     * `special_handling` calls for, and native structured output. Shared by [llm] and the
     * catalog-driven OpenAI autoconfiguration, so a model behaves the same whichever built it.
     */
    protected fun catalogLlm(
        definition: OpenAiModelDefinition,
        provider: String,
        pricingModel: PricingModel?,
        knowledgeCutoffDate: LocalDate?,
        nativeStructuredOutputConfigurer: SpringAiNativeStructuredOutputConfigurer =
            OpenAiNativeStructuredOutputConfigurer,
    ): LlmService<*> {
        val chatModel = when (definition.apiFormat) {
            OpenAiApiFormat.CHAT_COMPLETIONS -> chatModelOf(definition.modelId)
            OpenAiApiFormat.RESPONSES -> responsesChatModelOf(definition.modelId, provider)
        }
        return SpringAiLlmService(
            name = definition.modelId,
            chatModel = chatModel,
            provider = provider,
            // Only OpenAI's own models forward reasoning effort, and this is only reached for them.
            optionsConverter = timeouts.optionsConverter(
                OpenAiReasoningEffortOptionsConverter(optionsConverterFor(definition.specialHandling.toModelCapabilities()))
            ),
            knowledgeCutoffDate = knowledgeCutoffDate,
            pricingModel = pricingModel,
            thinkingSupported = true,
            nativeStructuredOutputConfigurer = nativeStructuredOutputConfigurer,
            nativeSupport = definition.nativeSupport,
            nativeUsageReader = OpenAiNativeUsageReader,
        )
    }

    /**
     * Validates the configured API key by making a probe call, then returns a production
     * [LlmService] if successful.
     *
     * Spring AI 2.0 no longer accepts a spring-retry [RetryTemplate] on the model builder, so the
     * only retries are the openai-java SDK's own.
     * - The SDK does not retry a 401, 402 or 403 response. A refused key is reported after one
     *   request.
     * - The SDK retries a 429 response twice. A rate limited key is reported after three
     *   requests.
     * - The SDK also retries other failures it treats as temporary, such as a failed connection.
     * On any exception this throws [InvalidApiKeyException], so the caller catches one type. The
     * provider's exception is its cause, and the HTTP status code of the provider's response is
     * its status code.
     *
     * A blank key is rejected before any network call — see [requireUsableApiKey] for why a key
     * is set-but-empty far more often than it looks.
     *
     * Note this narrows the constructor's contract, where [apiKey] may be null meaning "no
     * authentication". That remains true of the factory; it is not true of *validation*, which
     * exists to answer "is this key usable" and has nothing to answer for an absent one. A keyless
     * endpoint — a local LM Studio or vLLM server — should be built with [openAiCompatibleLlm]
     * rather than validated here.
     *
     * @throws InvalidApiKeyException if the key is blank, absent, or invalid.
     */
    fun buildValidated(
        model: String,
        pricingModel: PricingModel,
        provider: String,
        knowledgeCutoffDate: LocalDate?,
    ): LlmService<*> {
        requireUsableApiKey(apiKey)
        // Built as it will be served, so the probe proves the transport the model needs.
        val probe = llm(
            model = model,
            pricingModel = pricingModel,
            provider = provider,
            knowledgeCutoffDate = knowledgeCutoffDate,
        )
        try {
            probe.createMessageSender(LlmOptions()).call(listOf(UserMessage("Hi")), emptyList())
        } catch (e: Exception) {
            // The message is the text of the provider's exception. The exception itself is passed
            // as the cause, and the HTTP status code of the response as the status code.
            throw InvalidApiKeyException(e.message ?: "Invalid API key", e, providerStatus(e))
        }
        return llm(
            model = model,
            pricingModel = pricingModel,
            provider = provider,
            knowledgeCutoffDate = knowledgeCutoffDate,
        )
    }

    /**
     * Returns the HTTP status code of the response that caused [failure], or null if there was
     * no response.
     *
     * The SDK throws [OpenAIServiceException] when the provider responds with an error status, and
     * that exception holds the status code. It may be [failure] itself or one of its causes, so
     * [firstOfType] looks at [failure] and then at each of its causes.
     *
     * There is no [OpenAIServiceException] when the request never got a response, for example
     * when the connection was refused. The result is then null.
     */
    private fun providerStatus(failure: Throwable): Int? =
        failure.firstOfType<OpenAIServiceException>()?.statusCode()

    /**
     * Validates the configured API key by embedding a short probe text, then returns a
     * production [EmbeddingService] carrying the width the model actually produced.
     *
     * The probe-and-stamp logic is provider-agnostic and lives in
     * [com.embabel.common.byok.validatedEmbeddingService]; this method supplies the
     * OpenAI-compatible builder and the blank-key guard.
     *
     * @throws InvalidApiKeyException if the key is blank or invalid, the provider is
     * unreachable, or the model returns no vector. Its status code is the HTTP status code of
     * the provider's response, as it is for [buildValidated].
     */
    fun buildValidatedEmbeddingService(
        model: String,
        provider: String,
        pricingModel: PricingModel? = null,
    ): EmbeddingService {
        requireUsableApiKey(apiKey)
        return validatedEmbeddingService(
            model = model,
            provider = provider,
            statusCodeOf = ::providerStatus,
        ) { configuredDimensions ->
            openAiCompatibleEmbeddingService(
                model = model,
                provider = provider,
                configuredDimensions = configuredDimensions,
                pricingModel = pricingModel,
            )
        }
    }

    open fun openAiCompatibleEmbeddingService(
        model: String,
        provider: String,
        configuredDimensions: Int? = null,
        pricingModel: PricingModel? = null,
    ): EmbeddingService {
        // Not Spring AI's OpenAiEmbeddingModel, which requires the `index` and `usage` fields that
        // OpenAI-compatible providers may leave out: see OpenAiCompatibleEmbeddingModel.
        val embeddingModel = OpenAiCompatibleEmbeddingModel(
            client = openAiClient,
            options = timeouts.embeddingOptions(model).build(),
            observationRegistry = observationRegistry,
        )
        return SpringAiEmbeddingService(
            name = model,
            model = embeddingModel,
            provider = provider,
            configuredDimensions = configuredDimensions,
            pricingModel = pricingModel,
        )
    }

    /**
     * The Responses API counterpart of [chatModelOf], sharing this factory's client. Its chat
     * observations report [provider].
     */
    @JvmOverloads
    protected fun responsesChatModelOf(model: String, provider: String = OpenAiModels.PROVIDER): ChatModel =
        OpenAiResponsesChatModel(
            client = openAiClient,
            defaultOptions = timeouts.chatOptions(model).apply {
                responsesStore?.let { extraBody(mapOf(OpenAiResponsesOptions.STORE to it)) }
            }.build(),
            observationRegistry = observationRegistry,
            objectMapper = RESPONSES_OBJECT_MAPPER,
            provider = provider,
        )

    protected open val responsesStore: Boolean?
        get() = null

    /**
     * Build the underlying [ChatModel] for [model].
     *
     * Spring AI 2.0 removed the spring-retry hook on this builder; retries are handled at the
     * ChatClientLlmOperations layer instead. The [retryTemplate] parameter is kept for source
     * compatibility with downstream subclasses (the previous Spring AI 1.x signature) but is
     * ignored.
     */
    @JvmOverloads
    protected fun chatModelOf(
        model: String,
        @Suppress("UNUSED_PARAMETER")
        retryTemplate: RetryTemplate? = null,
    ): ChatModel {
        return OpenAiChatModel.builder()
            .options(
                timeouts.chatOptions(model)
                    .apply { if (httpHeaders.isNotEmpty()) customHeaders(httpHeaders) }
                    .build()
            )
            .toolCallingManager(
                ToolCallingManager.builder()
                    .observationRegistry(observationRegistry)
                    .build()
            )
            .openAiClient(openAiClient)
            // Supply the async client explicitly — otherwise OpenAiChatModel falls back
            // to OpenAiSetup.setupAsyncClient() which reads OPENAI_API_KEY from the env
            // and crashes when that var isn't set (e.g. on CI).
            .openAiClientAsync(openAiClientAsync)
            .observationRegistry(observationRegistry)
            .build()
    }
}

/**
 * Save default. Some models may not support all options.
 */
object OpenAiChatOptionsConverter : OptionsConverter {

    override fun convertOptions(options: LlmOptions, model: String): ChatOptions =
        OpenAiChatOptions.builder()
            .model(model)
            .temperature(options.temperature)
            .topP(options.topP)
            .maxTokens(options.maxTokens)
            .presencePenalty(options.presencePenalty)
            .frequencyPenalty(options.frequencyPenalty)
            //.streamUsage(true)  additional feature note
            .build()
}
