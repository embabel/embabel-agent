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
package com.embabel.agent.anthropic

import com.anthropic.backends.AnthropicBackend
import com.anthropic.client.AnthropicClient
import com.anthropic.client.AnthropicClientAsync
import com.anthropic.client.AnthropicClientAsyncImpl
import com.anthropic.client.AnthropicClientImpl
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.client.okhttp.AnthropicOkHttpClientAsync
import com.anthropic.core.ClientOptions
import com.anthropic.errors.AnthropicServiceException
import com.embabel.agent.api.models.AnthropicModels
import com.embabel.agent.spi.LlmService
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.chat.UserMessage
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.PerTokenPricingModel
import com.embabel.common.ai.model.PricingModel
import com.embabel.common.ai.model.withAnthropicCacheRateDefaults
import com.embabel.common.byok.ByokFactory
import com.embabel.common.byok.InvalidApiKeyException
import com.embabel.common.byok.firstOfType
import com.embabel.common.byok.requireUsableApiKey
import com.embabel.common.util.ObjectProviders
import io.micrometer.observation.ObservationRegistry
import org.slf4j.LoggerFactory
import org.springframework.ai.anthropic.AnthropicChatModel
import org.springframework.ai.anthropic.AnthropicChatOptions
import org.springframework.ai.model.tool.ToolCallingManager
import org.springframework.beans.factory.ObjectProvider
import org.springframework.retry.support.RetryTemplate
import org.springframework.web.client.RestClient
import java.time.Duration
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.jvm.internal.DefaultConstructorMarker

/**
 * Builds Anthropic [LlmService] instances from a raw API key.
 *
 * Intended as the BYOK entry point for Anthropic: no Spring context required.
 * [AnthropicModelsConfig] extends this class and delegates API client construction to it.
 *
 * Implements [ByokFactory] so instances can be passed directly to [com.embabel.common.byok.detectProvider]:
 * ```kotlin
 * detectProvider(
 *     AnthropicModelFactory(apiKey = userKey),
 *     OpenAiCompatibleModelFactory.openAi(userKey),
 * )
 * ```
 *
 * To override the model used for key validation (e.g. if the key only grants access to
 * a specific set of models):
 * ```kotlin
 * AnthropicModelFactory(apiKey = userKey, validationModel = AnthropicModels.CLAUDE_SONNET_4_5)
 * ```
 *
 * Spring AI 2.0 swapped its hand-rolled `AnthropicApi` for the official anthropic-java SDK
 * ([AnthropicClient]). The migration removes Spring's `RestClient`/`WebClient` from the
 * HTTP path entirely — the SDK uses OkHttp internally. The [restClientBuilder] parameter
 * is kept for source compatibility with the previous constructor signature but is no
 * longer wired into HTTP calls.
 *
 * @param apiKey Anthropic API key.
 * @param baseUrl Optional base URL override; defaults to the standard Anthropic endpoint.
 * @param validationModel Model used for the key-validation probe. Defaults to [VALIDATION_MODEL].
 * @param observationRegistry Micrometer registry for Spring AI's chat model instrumentation.
 * @param restClientBuilder Unused since Spring AI 2.0; retained for source compatibility.
 * @param workspaceId Sent as the `anthropic-workspace-id` header, which Anthropic requires for a key
 * that is not scoped to a workspace. Both clients disable redirects when this header is sent.
 */
open class AnthropicModelFactory @JvmOverloads constructor(
    private val apiKey: String,
    private val baseUrl: String? = null,
    private val validationModel: String = VALIDATION_MODEL,
    protected val observationRegistry: ObservationRegistry = ObservationRegistry.NOOP,
    @Suppress("UNUSED_PARAMETER")
    restClientBuilder: ObjectProvider<RestClient.Builder> = ObjectProviders.empty(),
    workspaceId: String? = null,
) : ByokFactory<LlmService<*>>, AutoCloseable {

    /** Binary compatibility: the synthetic constructor Kotlin callers compiled before [workspaceId] link to. */
    @Suppress("UNUSED_PARAMETER")
    @Deprecated("Binary compatibility only", level = DeprecationLevel.HIDDEN)
    constructor(
        apiKey: String,
        baseUrl: String?,
        validationModel: String?,
        observationRegistry: ObservationRegistry?,
        restClientBuilder: ObjectProvider<RestClient.Builder>?,
        mask: Int,
        marker: DefaultConstructorMarker?,
    ) : this(
        // Bit n of mask is set when the old caller omitted the n-th argument (0-based).
        apiKey = apiKey,
        baseUrl = baseUrl,
        validationModel = if (mask and 0b00100 != 0) VALIDATION_MODEL else validationModel!!,
        observationRegistry = if (mask and 0b01000 != 0) ObservationRegistry.NOOP else observationRegistry!!,
        restClientBuilder = if (mask and 0b10000 != 0) ObjectProviders.empty() else restClientBuilder!!,
        workspaceId = null,
    )

    private val configuredWorkspaceId = workspaceId?.trim()?.takeIf { it.isNotEmpty() }

    protected val logger = LoggerFactory.getLogger(javaClass)

    companion object {
        /** Default model used for key validation probes — cheapest available. */
        const val VALIDATION_MODEL = AnthropicModels.CLAUDE_HAIKU_4_5

        private const val WORKSPACE_ID_HEADER = "anthropic-workspace-id"

        private val READ_TIMEOUT: Duration = Duration.ofMillis(600_000)
        private val cleanupLogger = LoggerFactory.getLogger(AnthropicModelFactory::class.java)

        private fun closeClientSafely(closeClient: Runnable) {
            runCatching { closeClient.run() }.onFailure {
                cleanupLogger.warn("Could not close an Anthropic client: {}", it.message)
            }
        }
    }

    /**
     * Builds an [AnthropicClient] (from anthropic-java, the SDK Spring AI 2.0 delegates to)
     * from the configured credentials. Protected so [AnthropicModelsConfig] can reuse it.
     *
     * Uses credentials and the base URL resolved by the factory's caller at construction time.
     * Workspace clients configure the SDK's OkHttp transport with redirects disabled.
     */
    protected open fun createAnthropicClient(): AnthropicClient {
        if (!baseUrl.isNullOrBlank()) {
            logger.info("Using custom Anthropic base URL: {}", baseUrl)
        }
        // Preserve Anthropic's required assistant content block order (issue #2121).
        val interceptor = ThinkingBlockOrderingInterceptor.asInterceptor()
        configuredWorkspaceId?.let { id ->
            val options = workspaceClientOptions(id).addInterceptor(interceptor)
            return AnthropicClientImpl(options.build())
        }
        val builder = AnthropicOkHttpClient.builder()
            .apiKey(apiKey)
            .timeout(READ_TIMEOUT)
            .addInterceptor(interceptor)
        if (!baseUrl.isNullOrBlank()) builder.baseUrl(baseUrl)
        return builder.build()
    }

    /**
     * The async counterpart of [createAnthropicClient], from the same credentials.
     *
     * Given only a sync client, Spring AI's [AnthropicChatModel] builds the async one itself, from its
     * chat options rather than from this factory — so it does not carry a custom base URL — and with the
     * observation registry wired into an OkHttp interceptor. The SDK closes that client only once it is
     * phantom-reachable, which a client whose interceptor reaches back through the registry into the
     * application context never is: every closed context that had built one stayed in memory.
     */
    protected open fun createAnthropicClientAsync(): AnthropicClientAsync {
        configuredWorkspaceId?.let { id ->
            return AnthropicClientAsyncImpl(workspaceClientOptions(id).build())
        }
        val builder = AnthropicOkHttpClientAsync.builder()
            .apiKey(apiKey)
            .timeout(READ_TIMEOUT)
        if (!baseUrl.isNullOrBlank()) builder.baseUrl(baseUrl)
        return builder.build()
    }

    private fun workspaceClientOptions(id: String): ClientOptions.Builder {
        val backend = AnthropicBackend.builder().apiKey(apiKey)
        if (!baseUrl.isNullOrBlank()) backend.baseUrl(baseUrl)
        val configuredBackend = backend.build()
        // Requests take their URL from the client options, so copy the backend's, as the SDK's own
        // client builder does: without it they go to the production URL whatever baseUrl is set.
        val options = ClientOptions.builder()
            .timeout(READ_TIMEOUT)
            .baseUrl(configuredBackend.baseUrl())
            .putHeader(WORKSPACE_ID_HEADER, id)
        val transport = WorkspaceAnthropicTransport.create(configuredBackend, options.timeout())
        configuredBackend.applyCredentials(transport, options)
        return options.httpClient(transport)
    }

    // Spring closes a managed factory on context shutdown. Programmatic callers may close
    // the factory or close the service returned by build.
    private val clients = CopyOnWriteArrayList<Runnable>()

    /** A sync client, kept to be closed with this factory. */
    protected fun syncClient(): AnthropicClient = createAnthropicClient().also { c -> clients += Runnable { c.close() } }

    /** An async client, kept to be closed with this factory. */
    protected fun asyncClient(): AnthropicClientAsync =
        createAnthropicClientAsync().also { c -> clients += Runnable { c.close() } }

    /** Close every client this factory built. */
    @Synchronized
    override fun close() {
        clients.forEach { closeClient -> closeClientSafely(closeClient) }
        clients.clear()
    }

    /**
     * Owns a model's sync and async SDK clients. Service closure, factory closure and garbage
     * collection of the chat model can all trigger this action, so it releases the pair once.
     */
    private class ClientCleanup(
        private val sync: AnthropicClient,
        private val async: AnthropicClientAsync,
        private val clients: MutableList<Runnable>,
    ) : Runnable {
        private val closed = AtomicBoolean()

        override fun run() {
            if (closed.compareAndSet(false, true)) {
                closeClientSafely(Runnable { async.close() })
                closeClientSafely(Runnable { sync.close() })
                clients.remove(this)
            }
        }
    }

    /**
     * Builds an [LlmService] for the given Anthropic model.
     * The returned service owns both SDK clients and can be closed when it is no longer in use.
     * The chat model uses [model] as its default. Per-call options still pass through
     * [AnthropicOptionsConverter].
     *
     * Spring AI 2.0 dropped the spring-retry `RetryTemplate` parameter on the chat model
     * builder. The [retryTemplate] param is kept here so existing call sites compile, but
     * is ignored — retries are handled at the ChatClientLlmOperations layer via spring-retry.
     *
     * @param model Model identifier, e.g. [AnthropicModels.CLAUDE_HAIKU_4_5].
     * @param provider Provider name the built service reports. Defaults to [AnthropicModels.PROVIDER];
     * override it when the endpoint is a gateway fronting Anthropic, so cost and metadata lookups
     * key on the gateway rather than on Anthropic itself.
     * @param pricingModel What the call costs the deployment. Null - the default - is unknown rather
     * than free; a BYOK caller passes [com.embabel.common.ai.model.PricingModel.ALL_YOU_CAN_EAT],
     * since the user's own key is billed.
     * @param knowledgeCutoffDate Reaches the LLM as a prompt contribution, so state it only if you
     * know it for this model.
     */
    @JvmOverloads
    fun build(
        model: String,
        @Suppress("UNUSED_PARAMETER")
        retryTemplate: RetryTemplate? = null,
        provider: String = AnthropicModels.PROVIDER,
        pricingModel: PricingModel? = null,
        knowledgeCutoffDate: LocalDate? = null,
    ): LlmService<*> = buildService(model, provider, pricingModel, knowledgeCutoffDate)

    @Synchronized
    private fun buildService(
        model: String,
        provider: String = AnthropicModels.PROVIDER,
        pricingModel: PricingModel? = null,
        knowledgeCutoffDate: LocalDate? = null,
    ): SpringAiLlmService {
        val sync = createAnthropicClient()
        val async = try {
            createAnthropicClientAsync()
        } catch (failure: Throwable) {
            closeClientSafely(Runnable { sync.close() })
            throw failure
        }
        val cleanup = ClientCleanup(sync, async, clients)
        val chatModel = try {
            AnthropicChatModel.builder()
                .options(AnthropicChatOptions.builder().model(model).build())
                .anthropicClient(sync)
                .anthropicClientAsync(async)
                .toolCallingManager(
                    ToolCallingManager.builder().observationRegistry(observationRegistry).build()
                )
                .observationRegistry(observationRegistry)
                .build()
        } catch (failure: Throwable) {
            cleanup.run()
            throw failure
        }
        return SpringAiLlmService(
            name = model,
            chatModel = chatModel,
            provider = provider,
            optionsConverter = AnthropicOptionsConverter,
            knowledgeCutoffDate = knowledgeCutoffDate,
            pricingModel = (pricingModel as? PerTokenPricingModel)?.withAnthropicCacheRateDefaults() ?: pricingModel,
            thinkingSupported = true,
            nativeThinkingExtractor = AnthropicNativeThinkingExtractor,
            // Since Spring AI 2.0.3, AnthropicChatModel's promptTokens already includes cache reads and writes.
            promptTokensExcludeCache = false,
            nativeUsageReader = AnthropicNativeUsageReader,
        ).also {
            // Automatic cleanup waits until the model is unreachable, even after cache eviction.
            it.registerChatModelCleanup(cleanup)
            clients += cleanup
        }
    }

    /**
     * Validates the API key using [validationModel] (set at construction time), then returns
     * a production [LlmService]. Satisfies [ByokFactory] for use with [com.embabel.common.byok.detectProvider].
     *
     * @throws InvalidApiKeyException if the key is invalid.
     */
    override fun buildValidated(): LlmService<*> = buildValidated(validationModel)

    /**
     * Validates the API key with a probe call on the given [model], then returns a production
     * [LlmService] if successful.
     *
     * Spring AI 2.0 no longer accepts a spring-retry [RetryTemplate] on the model builder, so the
     * only retries are the anthropic-java SDK's own.
     * - The SDK does not retry a 401, 402 or 403 response. A refused key is reported after one
     *   request.
     * - The SDK retries a 429 response twice. A rate limited key is reported after three
     *   requests.
     * - The SDK also retries other failures it treats as temporary, such as a failed connection.
     * On any exception this throws [InvalidApiKeyException], so the caller catches one type. The
     * provider's exception is its cause, and the HTTP status code of the provider's response is
     * its status code.
     *
     * A blank key is rejected before any network call. A key is routinely blank rather than
     * absent: Compose passes `ANTHROPIC_API_KEY=${'$'}{ANTHROPIC_API_KEY:-}`, so in a container the
     * variable is set-but-empty, and callers reading it with a null default get `""`. Without
     * this check that empty string reaches the provider and comes back as an opaque auth error,
     * which is why BYOK callers otherwise re-derive "blank counts as absent" for themselves.
     *
     * @param model Model to use for the probe.
     * @throws InvalidApiKeyException if the key is blank or invalid.
     */
    fun buildValidated(model: String): LlmService<*> {
        requireUsableApiKey(apiKey)
        val probe = buildService(model)
        try {
            probe.use {
                it.createMessageSender(LlmOptions()).call(listOf(UserMessage("Hi")), emptyList())
            }
        } catch (e: Exception) {
            // The message is the text of the provider's exception. The exception itself is passed
            // as the cause, and the HTTP status code of the response as the status code. Nothing
            // is logged here. When a caller logs the thrown exception, the log shows the full stack
            // trace of the provider's exception, after "Caused by:".
            throw InvalidApiKeyException(e.message ?: "Invalid API key", e, providerStatus(e))
        }
        return buildService(model)
    }

    /**
     * Returns the HTTP status code of the response that caused [failure], or null if there was
     * no response.
     *
     * The SDK throws [AnthropicServiceException] when Anthropic responds with an error status, and
     * that exception holds the status code. It may be [failure] itself or one of its causes, so
     * [firstOfType] looks at [failure] and then at each of its causes.
     *
     * There is no [AnthropicServiceException] when the request never got a response, for example
     * when the connection was refused. The result is then null.
     */
    private fun providerStatus(failure: Throwable): Int? =
        failure.firstOfType<AnthropicServiceException>()?.statusCode()
}
