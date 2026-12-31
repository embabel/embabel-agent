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
import com.embabel.agent.spi.loop.streaming.LlmInferenceStreamEvent
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.chat.UserMessage
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.PerTokenPricingModel
import com.embabel.common.ai.model.Thinking
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.time.Duration

/**
 * A streamed Anthropic reply with a thinking block, served by a local stand-in for the Messages API and read
 * through Spring AI's AnthropicChatModel and embabel's streamer: the thinking should reach the caller as native
 * thinking, and only the answer as content.
 */
class AnthropicStreamingThinkingWireTest {

    private lateinit var server: HttpServer

    @BeforeEach
    fun startServer() {
        server = HttpServer.create(InetSocketAddress(0), 0)
        server.createContext("/") { exchange ->
            exchange.requestBody.readBytes()
            val body = SSE.toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
    }

    @AfterEach
    fun stopServer() = server.stop(0)

    @Test
    fun `streamed thinking reaches the caller as native thinking`() {
        val llm = AnthropicModelFactory(apiKey = "test-key", baseUrl = "http://localhost:${server.address.port}")
            .build(MODEL, pricingModel = PRICING) as SpringAiLlmService
        val events = llm.createMessageStreamer(LlmOptions().withThinking(Thinking.withTokenBudget(2048)))
            .streamInference(listOf(UserMessage("What is 2 + 2?")), emptyList())
            .collectList()
            .block(Duration.ofSeconds(10))!!

        assertEquals(
            listOf(
                LlmInferenceStreamEvent.NativeThinking("Let me add them. "),
                LlmInferenceStreamEvent.NativeThinking("2 + 2 = 4."),
                LlmInferenceStreamEvent.Content("4"),
            ),
            events.filterNot { it is LlmInferenceStreamEvent.Complete },
        )
        val complete = events.last() as LlmInferenceStreamEvent.Complete
        assertEquals("4", complete.message.content)
    }

    private companion object {
        const val MODEL = AnthropicModels.CLAUDE_HAIKU_5_5

        val PRICING = PerTokenPricingModel(usdPer1mInputTokens = 3.0, usdPer1mOutputTokens = 15.0)

        val SSE = listOf(
            "message_start" to """{"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant",""" +
                """"model":"$MODEL","content":[],"stop_reason":null,"stop_sequence":null,""" +
                """"usage":{"input_tokens":12,"output_tokens":1}}}""",
            "content_block_start" to
                """{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":"","signature":""}}""",
            "content_block_delta" to
                """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"Let me add them. "}}""",
            "content_block_delta" to
                """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"2 + 2 = 4."}}""",
            "content_block_delta" to
                """{"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"c2lnLTE="}}""",
            "content_block_stop" to """{"type":"content_block_stop","index":0}""",
            "content_block_start" to """{"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}""",
            "content_block_delta" to """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"4"}}""",
            "content_block_stop" to """{"type":"content_block_stop","index":1}""",
            "message_delta" to
                """{"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{"output_tokens":20}}""",
            "message_stop" to """{"type":"message_stop"}""",
        ).joinToString("") { (event, data) -> "event: $event\ndata: $data\n\n" }
    }
}
