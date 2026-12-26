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
package com.embabel.agent.spi.support.streaming

import com.embabel.agent.api.common.InteractionId
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.callback.ToolCallInspector
import com.embabel.agent.core.support.LlmInteraction
import com.embabel.agent.spi.LlmService
import com.embabel.agent.spi.ToolDecorator
import com.embabel.agent.spi.loop.streaming.LlmMessageStreamer
import com.embabel.chat.UserMessage
import com.embabel.common.ai.converters.SchemaGeneratorCustomizer
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import reactor.core.publisher.Flux
import tools.jackson.module.kotlin.jacksonObjectMapper

class StreamingLlmOperationsImplTest {

    data class TestItem(val name: String, val value: Int)

    @Test
    fun `object stream can be subscribed twice without reusing the line buffer`() {
        // No trailing newline: the final line stays in the line buffer at
        // completion, so a buffer shared across subscriptions would prefix
        // the second subscription's line with the first subscription's.
        val streamer = object : LlmMessageStreamer {
            override fun stream(
                messages: List<com.embabel.chat.Message>,
                tools: List<Tool>,
                toolCallInspectors: List<ToolCallInspector>,
            ): Flux<String> = Flux.just("""{"name":"Test","value":42}""")
        }
        val operations = StreamingLlmOperationsImpl(
            messageStreamer = streamer,
            objectMapper = jacksonObjectMapper(),
            llmService = mockk<LlmService<*>>(relaxed = true),
            toolDecorator = mockk<ToolDecorator>(relaxed = true),
            schemaGeneratorCustomizer = SchemaGeneratorCustomizer {},
            defaultMaxToolIterations = 20,
        )
        val interaction = LlmInteraction(id = InteractionId("test"))

        val objectStream = operations.doTransformObjectStream(
            messages = listOf(UserMessage("test")),
            interaction = interaction,
            outputClass = TestItem::class.java,
            llmRequestEvent = null,
            agentProcess = null,
            action = null,
        )

        val expected = listOf(TestItem("Test", 42))
        assertEquals(expected, objectStream.collectList().block())
        assertEquals(expected, objectStream.collectList().block())
    }
}
