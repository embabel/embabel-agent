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

import com.anthropic.client.AnthropicClient
import com.anthropic.client.AnthropicClientAsync
import com.anthropic.errors.AnthropicServiceException
import com.embabel.agent.api.models.AnthropicModels
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.chat.UserMessage
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.PricingModel
import com.embabel.common.ai.prompt.KnowledgeCutoffDate
import com.embabel.common.byok.BLANK_API_KEY_MESSAGE
import com.embabel.common.byok.InvalidApiKeyException
import com.sun.net.httpserver.HttpServer
import io.micrometer.observation.ObservationRegistry
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.ai.anthropic.AnthropicChatModel
import org.springframework.beans.factory.ObjectProvider
import org.springframework.web.client.RestClient
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.time.LocalDate
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier

class AnthropicModelFactoryTest {

    private val restClientBuilder = mockk<ObjectProvider<RestClient.Builder>> {
        every { getIfAvailable(any<Supplier<RestClient.Builder>>()) } returns RestClient.builder()
        every { ifAvailable(any()) } just Runs
    }

    @Test
    fun `build returns SpringAiLlmService with correct name and provider`() {
        val factory = AnthropicModelFactory(
            apiKey = "test-key",
            observationRegistry = ObservationRegistry.NOOP,
            restClientBuilder = restClientBuilder,
        )
        val service = factory.build(model = AnthropicModels.CLAUDE_HAIKU_4_5) as SpringAiLlmService
        assertEquals(AnthropicModels.CLAUDE_HAIKU_4_5, service.name)
        assertEquals(AnthropicModels.PROVIDER, service.provider)
    }

    @Test
    fun `build states the provider, price and cutoff a BYOK caller asks for`() {
        // A gateway fronting Anthropic reports itself, not Anthropic, so cost and metadata lookups
        // key on the gateway; and a BYOK call is billed to the user's key, not the deployment's.
        val factory = AnthropicModelFactory(
            apiKey = "test-key",
            observationRegistry = ObservationRegistry.NOOP,
            restClientBuilder = restClientBuilder,
        )
        val service = factory.build(
            model = AnthropicModels.CLAUDE_HAIKU_4_5,
            provider = "OurGateway",
            pricingModel = PricingModel.ALL_YOU_CAN_EAT,
            knowledgeCutoffDate = LocalDate.of(2026, 1, 31),
        ) as SpringAiLlmService
        assertEquals("OurGateway", service.provider)
        assertEquals(PricingModel.ALL_YOU_CAN_EAT, service.pricingModel)
        assertEquals(LocalDate.of(2026, 1, 31), service.knowledgeCutoffDate)
        assertTrue(service.promptContributors.any { it is KnowledgeCutoffDate })
    }

    @Test
    fun `build prices unconfigured cache writes at Anthropic's 1_25x input rate`() {
        val factory = AnthropicModelFactory(
            apiKey = "test-key",
            observationRegistry = ObservationRegistry.NOOP,
            restClientBuilder = restClientBuilder,
        )
        val service = factory.build(
            model = AnthropicModels.CLAUDE_HAIKU_5_5,
            pricingModel = PricingModel.usdPer1MTokens(1.0, 5.0),
        ) as SpringAiLlmService
        val pricing = service.pricingModel!!
        assertEquals(1.25 / 1_000_000, pricing.usdPerCacheWriteInputToken(), 1e-15)
        assertEquals(1.0 / 1_000_000, pricing.usdPerCacheReadInputToken(), 1e-15)
    }

    @Test
    fun `build defaults to Anthropic itself, at an unstated price`() {
        val factory = AnthropicModelFactory(
            apiKey = "test-key",
            observationRegistry = ObservationRegistry.NOOP,
            restClientBuilder = restClientBuilder,
        )
        val service = factory.build(model = AnthropicModels.CLAUDE_HAIKU_4_5) as SpringAiLlmService
        assertEquals(AnthropicModels.PROVIDER, service.provider)
        assertNull(service.pricingModel)
        assertNull(service.knowledgeCutoffDate)
    }

    @Test
    fun `build wires AnthropicNativeThinkingExtractor so BYOK native thinking blocks are not lost`() {
        val factory = AnthropicModelFactory(
            apiKey = "test-key",
            observationRegistry = ObservationRegistry.NOOP,
            restClientBuilder = restClientBuilder,
        )
        val service = factory.build(model = AnthropicModels.CLAUDE_HAIKU_4_5) as SpringAiLlmService
        assertEquals(AnthropicNativeThinkingExtractor, service.nativeThinkingExtractor)
    }

    @Test
    fun `build takes prompt tokens as already including prompt-cache tokens`() {
        val factory = AnthropicModelFactory(
            apiKey = "test-key",
            observationRegistry = ObservationRegistry.NOOP,
            restClientBuilder = restClientBuilder,
        )
        val service = factory.build(model = AnthropicModels.CLAUDE_HAIKU_4_5) as SpringAiLlmService
        assertFalse(service.promptTokensExcludeCache)
    }

    @Test
    fun `build with custom baseUrl constructs without error`() {
        val factory = AnthropicModelFactory(
            apiKey = "test-key",
            baseUrl = "https://custom.anthropic.example.com",
            observationRegistry = ObservationRegistry.NOOP,
            restClientBuilder = restClientBuilder,
        )
        val service = factory.build(model = AnthropicModels.CLAUDE_HAIKU_4_5) as SpringAiLlmService
        assertTrue(service.name.isNotEmpty())
    }

    @Test
    fun `a configured workspace ID is sent by both the sync and the async client`() {
        assertEquals(listOf("wrkspc_123", "wrkspc_123"), workspaceHeaders("wrkspc_123"))
    }

    @Test
    fun `surrounding whitespace is not sent with the workspace ID`() {
        assertEquals(listOf("wrkspc_123", "wrkspc_123"), workspaceHeaders("  wrkspc_123\n"))
    }

    @Test
    fun `no workspace header is sent when the workspace ID is absent or blank`() {
        assertEquals(listOf(null, null), workspaceHeaders(null))
        assertEquals(listOf(null, null), workspaceHeaders(" "))
    }

    @Test
    fun `workspace clients keep credentials at the original endpoint`() {
        val receivedByTarget = ConcurrentLinkedQueue<Pair<String?, String?>>()
        val requestsAtOrigin = AtomicInteger()
        val target = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val origin = HttpServer.create(InetSocketAddress("localhost", 0), 0)
        target.createContext("/v1/models") { exchange ->
            exchange.use {
                receivedByTarget += exchange.requestHeaders.getFirst("x-api-key") to
                    exchange.requestHeaders.getFirst("anthropic-workspace-id")
                val body = """{"data":[],"has_more":false,"first_id":null,"last_id":null}""".toByteArray()
                exchange.responseHeaders.set("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.write(body)
            }
        }
        origin.createContext("/v1/models") { exchange ->
            exchange.use {
                requestsAtOrigin.incrementAndGet()
                exchange.responseHeaders.set("Location", "http://127.0.0.1:${target.address.port}/v1/models")
                exchange.sendResponseHeaders(307, -1)
            }
        }
        target.start()
        origin.start()
        try {
            object : AnthropicModelFactory(
                apiKey = "test-key",
                baseUrl = "http://localhost:${origin.address.port}",
                workspaceId = " wrkspc_123 ",
            ) {
                fun listModelsWithBothClients() = listOf(
                    runCatching { syncClient().models().list() }.exceptionOrNull(),
                    runCatching { asyncClient().models().list().get(5, TimeUnit.SECONDS) }.exceptionOrNull()?.cause,
                )
            }.use { factory ->
                val failures = factory.listModelsWithBothClients()
                assertEquals(2, requestsAtOrigin.get())
                assertTrue(receivedByTarget.isEmpty(), "Neither client should reach the redirect destination")
                failures.forEach { assertEquals(307, assertInstanceOf(AnthropicServiceException::class.java, it).statusCode()) }
            }
        } finally {
            origin.stop(0)
            target.stop(0)
        }
    }

    @Test
    fun `the constructors earlier callers link to are still there`() {
        val types = arrayOf(
            String::class.java,
            String::class.java,
            String::class.java,
            ObservationRegistry::class.java,
            ObjectProvider::class.java,
        )
        // A synthetic constructor links for compiled callers but cannot be called from Java source.
        assertFalse(AnthropicModelFactory::class.java.getConstructor(*types).isSynthetic)
        val defaults = AnthropicModelFactory::class.java.getConstructor(
            *types, Integer.TYPE, Class.forName("kotlin.jvm.internal.DefaultConstructorMarker"),
        )
        // A Kotlin caller that passed only the API key: every other argument is omitted.
        defaults.newInstance("test-key", null, null, null, null, 0b11110, null).close()
    }

    /** The `anthropic-workspace-id` header of one request from each of the factory's two clients. */
    private fun workspaceHeaders(workspaceId: String?): List<String?> {
        val headers = mutableListOf<String?>()
        val local = HttpServer.create(InetSocketAddress(0), 0)
        local.createContext("/v1/models") { exchange ->
            headers.add(exchange.requestHeaders.getFirst("anthropic-workspace-id"))
            val body = """{"data":[],"has_more":false,"first_id":null,"last_id":null}""".toByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        local.start()
        try {
            object : AnthropicModelFactory(
                apiKey = "test-key",
                baseUrl = "http://localhost:${local.address.port}",
                workspaceId = workspaceId,
            ) {
                fun listModelsWithBothClients() {
                    syncClient().models().list()
                    asyncClient().models().list().get()
                }
            }.use { it.listModelsWithBothClients() }
        } finally {
            local.stop(0)
        }
        return headers
    }
}

/**
 * A context that builds Anthropic models must be able to let them go. Spring AI builds the async client
 * itself when it is not given one, wiring in the context's observation registry, and the SDK closes that
 * client only once it is phantom-reachable — which a client whose interceptors reach back into the
 * context never becomes. So the factory builds both clients, from its own credentials, and closes them.
 */
class AnthropicModelFactoryClientLifecycleTest {

    private class RecordingFactory : AnthropicModelFactory(apiKey = "test-key", baseUrl = "https://gateway.example.com") {
        val sync = mockk<AnthropicClient>(relaxed = true)
        val async = mockk<AnthropicClientAsync>(relaxed = true)
        override fun createAnthropicClient(): AnthropicClient = sync
        override fun createAnthropicClientAsync(): AnthropicClientAsync = async
    }

    @Test
    fun `build hands Spring AI both clients, so it never builds one of its own`() {
        val factory = RecordingFactory()

        val service = factory.build(model = AnthropicModels.CLAUDE_HAIKU_4_5) as SpringAiLlmService
        val chatModel = service.chatModel as AnthropicChatModel

        assertSame(factory.sync, chatModel.anthropicClient)
        assertSame(factory.async, chatModel.anthropicClientAsync)
    }

    @Test
    fun `closing the factory closes every client it built`() {
        val factory = RecordingFactory()
        factory.build(model = AnthropicModels.CLAUDE_HAIKU_4_5)

        factory.close()

        verify(exactly = 1) { factory.sync.close() }
        verify(exactly = 1) { factory.async.close() }
    }

    @Test
    fun `closing a service releases both clients exactly once`() {
        val factory = RecordingFactory()
        val service = factory.build(model = AnthropicModels.CLAUDE_HAIKU_5_5) as AutoCloseable

        service.close()
        service.close()
        factory.close()

        verify(exactly = 1) { factory.sync.close() }
        verify(exactly = 1) { factory.async.close() }
    }

    @Test
    fun `factory and both service copies share cleanup`() {
        val factory = RecordingFactory()
        val service = factory.build(model = AnthropicModels.CLAUDE_HAIKU_5_5) as SpringAiLlmService
        val copy = service.withKnowledgeCutoffDate(LocalDate.of(2026, 1, 1))

        factory.close()
        copy.close()
        service.close()

        verify(exactly = 1) { factory.sync.close() }
        verify(exactly = 1) { factory.async.close() }
    }

    @Test
    fun `a service copy can close the shared clients`() {
        val factory = RecordingFactory()
        val service = factory.build(model = AnthropicModels.CLAUDE_HAIKU_5_5) as SpringAiLlmService

        service.copy().close()

        verify(exactly = 1) { factory.sync.close() }
        verify(exactly = 1) { factory.async.close() }
    }

    @Test
    fun `failed async client construction closes the sync client`() {
        val sync = mockk<AnthropicClient>(relaxed = true)
        val factory = object : AnthropicModelFactory(apiKey = "test-key") {
            override fun createAnthropicClient(): AnthropicClient = sync
            override fun createAnthropicClientAsync(): AnthropicClientAsync = error("async client failed")
        }

        assertThrows<IllegalStateException> { factory.build(AnthropicModels.CLAUDE_HAIKU_5_5) }
        factory.close()

        verify(exactly = 1) { sync.close() }
    }

    @Test
    fun `failed validation closes both probe clients`() {
        val factory = RecordingFactory()
        every { factory.sync.messages() } throws IllegalStateException("probe failed")

        assertThrows<InvalidApiKeyException> { factory.buildValidated() }

        verify(exactly = 1) { factory.sync.close() }
        verify(exactly = 1) { factory.async.close() }
    }

    @Test
    fun `createAnthropicClientAsync returns a non-null client`() {
        val factory = object : AnthropicModelFactory(apiKey = "test-key", baseUrl = "https://gateway.example.com") {
            fun async(): AnthropicClientAsync = createAnthropicClientAsync()
        }

        val client = factory.async()
        try {
            assertNotNull(client)
        } finally {
            client.close()
        }
    }
}

class AnthropicModelFactoryBuildValidatedTest {

    private lateinit var server: HttpServer
    private var port: Int = 0

    private val restClientBuilder = mockk<ObjectProvider<RestClient.Builder>> {
        every { getIfAvailable(any<Supplier<RestClient.Builder>>()) } returns RestClient.builder()
        every { ifAvailable(any()) } just Runs
    }

    @BeforeEach
    fun setUp() {
        server = HttpServer.create(InetSocketAddress(0), 0)
        port = server.address.port
    }

    @AfterEach
    fun tearDown() {
        server.stop(0)
    }

    private fun factory() = AnthropicModelFactory(
        apiKey = "test-key",
        baseUrl = "http://localhost:$port",
        observationRegistry = ObservationRegistry.NOOP,
        restClientBuilder = restClientBuilder,
    )

    @Test
    fun `buildValidated throws InvalidApiKeyException on 401`() {
        server.createContext("/v1/messages") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val body = """{"type":"error","error":{"type":"authentication_error","message":"Invalid API Key"}}""".toByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(401, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()

        assertThrows<InvalidApiKeyException> {
            factory().buildValidated()
        }
    }

    @Test
    fun `successful validation closes the probe clients and returns a usable service`() {
        server.createContext("/v1/messages") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val body = """
                {
                  "id": "msg_test",
                  "type": "message",
                  "role": "assistant",
                  "content": [{"type": "text", "text": "Hi"}],
                  "model": "${AnthropicModelFactory.VALIDATION_MODEL}",
                  "stop_reason": "end_turn",
                  "stop_sequence": null,
                  "usage": {"input_tokens": 5, "output_tokens": 2}
                }
            """.trimIndent().toByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()

        val syncClients = mutableListOf<AnthropicClient>()
        val asyncClients = mutableListOf<AnthropicClientAsync>()
        val factory = object : AnthropicModelFactory(apiKey = "test-key", baseUrl = "http://localhost:$port") {
            override fun createAnthropicClient() =
                spyk(super.createAnthropicClient()).also(syncClients::add)

            override fun createAnthropicClientAsync() =
                spyk(super.createAnthropicClientAsync()).also(asyncClients::add)
        }

        factory.use {
            val service = it.buildValidated()
            assertEquals(AnthropicModels.PROVIDER, service.provider)
            assertEquals(2, syncClients.size)
            assertEquals(2, asyncClients.size)
            verify(exactly = 1) { syncClients[0].close() }
            verify(exactly = 1) { asyncClients[0].close() }
            verify(exactly = 0) { syncClients[1].close() }
            verify(exactly = 0) { asyncClients[1].close() }
            service.createMessageSender(LlmOptions()).call(listOf(UserMessage("Hi")), emptyList())
        }
    }

    @Test
    fun `buildValidated with explicit model throws InvalidApiKeyException on 401`() {
        server.createContext("/v1/messages") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val body = """{"type":"error","error":{"type":"authentication_error","message":"Invalid API Key"}}""".toByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(401, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()

        assertThrows<InvalidApiKeyException> {
            factory().buildValidated(AnthropicModels.CLAUDE_HAIKU_4_5)
        }
    }

    @Test
    fun `buildValidated rejects a blank key without calling the provider`() {
        var requests = 0
        server.createContext("/v1/messages") { exchange ->
            requests++
            exchange.sendResponseHeaders(500, -1)
            exchange.close()
        }
        server.start()

        val blankKeyFactory = AnthropicModelFactory(
            apiKey = "   ",
            baseUrl = "http://localhost:$port",
            observationRegistry = ObservationRegistry.NOOP,
            restClientBuilder = restClientBuilder,
        )

        val e = assertThrows<InvalidApiKeyException> { blankKeyFactory.buildValidated() }
        assertEquals(BLANK_API_KEY_MESSAGE, e.message)
        assertEquals(0, requests, "a blank key must not reach the provider")
    }

    /** The number of requests the local server has received from [answerWith]'s handler. */
    private val requestCount = AtomicInteger()

    /**
     * Makes the local server answer every request with the given HTTP [status] and JSON [body],
     * and starts it. Each request adds one to [requestCount].
     *
     * For example, after `answerWith(401, """{"error":{"message":"Invalid API key"}}""")` the
     * server responds as a provider responds to a key it does not know.
     */
    private fun answerWith(status: Int, body: String) {
        server.createContext("/v1/messages") { exchange ->
            requestCount.incrementAndGet()
            exchange.requestBody.use { it.readBytes() }
            val bytes = body.toByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    /**
     * The provider knows the key and refuses the request because the key is not permitted to use
     * the model. The SDK does not retry, so the provider receives one request. The exception
     * reports status code 403. Its message includes the provider's message, so a person reading
     * it sees why the key was refused. Its cause is the SDK's exception, and that exception holds
     * the same status code.
     */
    @Test
    fun `a 403 response reports status code 403, the provider's message and the SDK exception`() {
        answerWith(403, """{"type":"error","error":{"type":"permission_error","message":"This key may not use that model."}}""")

        val e = assertThrows<InvalidApiKeyException> { factory().buildValidated() }

        assertEquals(403, e.statusCode)
        assertEquals(1, requestCount.get(), "the SDK does not retry a 403")
        assertTrue(
            e.message.orEmpty().contains("This key may not use that model."),
            "the message includes the provider's message: ${e.message}",
        )
        val cause = assertInstanceOf(AnthropicServiceException::class.java, e.cause, "the SDK's exception is the cause")
        assertEquals(403, cause.statusCode())
    }

    @Test
    fun `a 401 response reports status code 401 after one request`() {
        answerWith(401, """{"type":"error","error":{"type":"authentication_error","message":"Invalid API Key"}}""")

        assertEquals(401, assertThrows<InvalidApiKeyException> { factory().buildValidated() }.statusCode)
        assertEquals(1, requestCount.get(), "the SDK does not retry a 401")
    }

    /**
     * The provider knows the key and refuses the request because the key is rate limited. The SDK
     * sends the request, then retries it twice, so the provider receives three requests. The
     * exception reports status code 429.
     */
    @Test
    fun `a 429 response reports status code 429 after the SDK has retried twice`() {
        answerWith(429, """{"type":"error","error":{"type":"rate_limit_error","message":"Rate limit reached"}}""")

        assertEquals(429, assertThrows<InvalidApiKeyException> { factory().buildValidated() }.statusCode)
        assertEquals(3, requestCount.get(), "one request and two retries")
    }

    @Test
    fun `a refused connection reports no status code and keeps the cause`() {
        // Bind a free port and release it. Nothing listens on it afterwards, so the connection
        // is refused and the provider sends no response.
        port = ServerSocket(0).use { it.localPort }

        val e = assertThrows<InvalidApiKeyException> { factory().buildValidated() }

        assertNull(e.statusCode, "there was no response, so there is no status code")
        assertNotNull(e.cause)
    }

    @Test
    fun `a blank key reports no status code`() {
        val e = assertThrows<InvalidApiKeyException> { AnthropicModelFactory(apiKey = " ").buildValidated() }

        assertNull(e.statusCode)
    }
}
