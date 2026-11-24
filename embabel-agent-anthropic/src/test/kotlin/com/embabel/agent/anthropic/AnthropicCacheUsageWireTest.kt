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

import com.embabel.agent.api.models.AnthropicModels
import com.embabel.agent.core.LlmInvocation
import com.embabel.agent.core.Usage
import com.embabel.agent.spi.loop.streaming.LlmInferenceStreamEvent
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.chat.UserMessage
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.NativeUsage
import com.embabel.common.ai.model.PerTokenPricingModel
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant

/**
 * What embabel counts for Anthropic prompt-cache tokens, from canned Messages API responses served by a
 * local stand-in for Anthropic and read through Spring AI's common usage fields.
 */
class AnthropicCacheUsageWireTest {

    private var reply = ""
    private lateinit var server: HttpServer

    @BeforeEach
    fun startServer() {
        server = HttpServer.create(InetSocketAddress(0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.readBytes()
            val body = reply.toByteArray()
            val sse = reply.startsWith("event:")
            exchange.responseHeaders.add("Content-Type", if (sse) "text/event-stream" else "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @AfterEach
    fun stopServer() = server.stop(0)

    private fun llm(): SpringAiLlmService = AnthropicModelFactory(
        apiKey = "test-key", baseUrl = "http://localhost:${server.address.port}",
    ).build(MODEL, pricingModel = PRICING) as SpringAiLlmService

    private fun call(): Usage = llm().createMessageSender(LlmOptions()).call(listOf(UserMessage("hi")), emptyList()).usage!!

    private fun stream(): Usage = llm().createMessageStreamer(LlmOptions()).streamInference(listOf(UserMessage("hi")), emptyList())
        .ofType(LlmInferenceStreamEvent.Complete::class.java)
        .blockLast(Duration.ofSeconds(10))!!.usage!!

    private fun assertCacheCounted(usage: Usage, writeMultiplier: Double = FIVE_MINUTE_WRITE_MULTIPLIER) {
        assertEquals(800, usage.cacheReadInputTokens)
        assertEquals(50, usage.cacheWriteInputTokens)
        assertEquals(950, usage.promptTokens, "input_tokens excludes cache; Spring AI adds read and write, embabel must not add them again")
        assertEquals(5, usage.completionTokens)
        // 100 uncached, 800 read, 50 written, 5 out.
        val expected = with(PRICING) {
            100 * usdPer1mInputTokens + 800 * usdPer1mCacheReadInputTokens!! +
                50 * usdPer1mInputTokens * writeMultiplier + 5 * usdPer1mOutputTokens
        } / 1_000_000
        val llm = llm()
        val cost = LlmInvocation(llm, usage, timestamp = Instant.now(), runningTime = Duration.ZERO).cost()
        assertEquals(expected, cost, 1e-12)
    }

    @Test
    fun `a call counts cache reads and writes from the Messages response`() {
        reply = MESSAGE
        assertCacheCounted(call())
    }

    @Test
    fun `a call fills native usage with the 1h write split and thinking, priced at 2x input`() {
        reply = MESSAGE.replace(CACHE_USAGE, TTL_USAGE)
        val llm = llm()
        val usage = llm.createMessageSender(LlmOptions()).call(listOf(UserMessage("hi")), emptyList()).usage!!

        assertEquals(
            NativeUsage(inputTokens = 100, outputTokens = 40, cacheReadInputTokens = 800,
                cacheWriteInputTokens = 50, cacheWriteLongInputTokens = 2000, thinkingTokens = 30),
            usage.billableUsage,
        )
        assertEquals(2950, usage.promptTokens)
        assertEquals(2050, usage.cacheWriteInputTokens)
        val expected = with(PRICING) {
            100 * usdPer1mInputTokens + 800 * usdPer1mCacheReadInputTokens!! +
                50 * usdPer1mInputTokens * FIVE_MINUTE_WRITE_MULTIPLIER +
                2000 * usdPer1mInputTokens * ONE_HOUR_WRITE_MULTIPLIER + 40 * usdPer1mOutputTokens
        } / 1_000_000
        assertEquals(expected, LlmInvocation(llm, usage, timestamp = Instant.now(), runningTime = Duration.ZERO).cost(), 1e-12)
    }

    @Test
    fun `a stream bounds writes with unknown TTL at the one-hour price`() {
        reply = sse(startUsage = CACHE_USAGE, deltaUsage = CACHE_USAGE.replace("\"input_tokens\":100,", ""))
        val usage = stream()
        assertCacheCounted(usage, writeMultiplier = ONE_HOUR_WRITE_MULTIPLIER)
        assertEquals(50, usage.billableUsage?.cacheWriteUnknownTtlInputTokens)
    }

    @Test
    @Disabled(
        "Upstream Spring AI limitation: 2.0.1 AnthropicChatModel reads cache counts only from message_delta " +
            "and emits no ChatResponse for message_start. Anthropic's schema makes the message_delta cache fields " +
            "optional, so a valid stream sending them only in message_start loses them (prompt 100, cache null). " +
            "Observed API streams repeat them in message_delta, but the schema does not guarantee it."
    )
    fun `a stream counts cache reads and writes sent only in message_start`() {
        reply = sse(startUsage = CACHE_USAGE, deltaUsage = """{"output_tokens":5}""")
        assertCacheCounted(stream(), writeMultiplier = ONE_HOUR_WRITE_MULTIPLIER)
    }

    private companion object {
        const val MODEL = AnthropicModels.CLAUDE_HAIKU_5_5

        // Anthropic's published cache-write prices relative to input, typed here so expected costs stay hand-computed.
        const val FIVE_MINUTE_WRITE_MULTIPLIER = 1.25
        const val ONE_HOUR_WRITE_MULTIPLIER = 2.0

        val PRICING = PerTokenPricingModel(
            usdPer1mInputTokens = 3.0,
            usdPer1mOutputTokens = 15.0,
            usdPer1mCacheReadInputTokens = 0.3,
        )

        const val CACHE_USAGE =
            """{"input_tokens":100,"cache_read_input_tokens":800,"cache_creation_input_tokens":50,"output_tokens":5}"""

        const val TTL_USAGE =
            """{"input_tokens":100,"cache_read_input_tokens":800,"cache_creation_input_tokens":2050,""" +
                """"cache_creation":{"ephemeral_5m_input_tokens":50,"ephemeral_1h_input_tokens":2000},""" +
                """"output_tokens":40,"output_tokens_details":{"thinking_tokens":30}}"""

        val MESSAGE = """{"id":"msg_1","type":"message","role":"assistant","model":"$MODEL",
            "content":[{"type":"text","text":"ok"}],"stop_reason":"end_turn","stop_sequence":null,
            "usage":$CACHE_USAGE}"""

        fun sse(startUsage: String, deltaUsage: String) = listOf(
            "message_start" to """{"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant",""" +
                """"model":"$MODEL","content":[],"stop_reason":null,"stop_sequence":null,"usage":$startUsage}}""",
            "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
            "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"ok"}}""",
            "content_block_stop" to """{"type":"content_block_stop","index":0}""",
            "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":$deltaUsage}""",
            "message_stop" to """{"type":"message_stop"}""",
        ).joinToString("") { (event, data) -> "event: $event\ndata: $data\n\n" }
    }
}
