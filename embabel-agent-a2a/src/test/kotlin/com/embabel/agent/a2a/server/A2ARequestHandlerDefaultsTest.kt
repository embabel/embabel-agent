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
package com.embabel.agent.a2a.server

import com.embabel.agent.a2a.server.spi.A2AServerExtension
import io.a2a.spec.JSONRPCResponse
import io.a2a.spec.Message
import io.a2a.spec.MessageSendParams
import io.a2a.spec.NonStreamingJSONRPCRequest
import io.a2a.spec.SendMessageRequest
import io.a2a.spec.SendStreamingMessageRequest
import io.a2a.spec.StreamingJSONRPCRequest
import io.a2a.spec.TextPart
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

/**
 * A request handler written before extensions overrides only the methods without sessions.
 * The defaults that take sessions must still close them, as the extension SPI promises.
 */
class A2ARequestHandlerDefaultsTest {

    private class CountingSession : A2AServerExtension.Session {
        var closed = 0
        override fun close() {
            closed++
        }
    }

    private val response = mockk<JSONRPCResponse<*>>()
    private val emitter = SseEmitter()

    /** Overrides only the methods without sessions, as a handler written before extensions does. */
    private class LegacyHandler(
        private val respond: () -> JSONRPCResponse<*>,
        private val emitter: SseEmitter,
    ) : A2ARequestHandler {
        override fun handleJsonRpc(request: NonStreamingJSONRPCRequest<*>): JSONRPCResponse<*> = respond()
        override fun handleJsonRpcStream(request: StreamingJSONRPCRequest<*>): SseEmitter = emitter
    }

    private val params = MessageSendParams(
        Message.Builder()
            .messageId("msg-1")
            .role(Message.Role.USER)
            .parts(listOf(TextPart("hello")))
            .build(),
        null,
        null,
    )

    @Test
    fun `default request handler closes the sessions`() {
        val session = CountingSession()

        val answered = LegacyHandler({ response }, emitter).handleJsonRpc(SendMessageRequest("req-1", params), listOf(session))

        assertSame(response, answered)
        assertEquals(1, session.closed)
    }

    @Test
    fun `default request handler closes the sessions when handling fails`() {
        val session = CountingSession()
        val failing = LegacyHandler({ throw IllegalStateException("boom").apply { stackTrace = emptyArray() } }, emitter)

        assertThrows<IllegalStateException> { failing.handleJsonRpc(SendMessageRequest("req-1", params), listOf(session)) }

        assertEquals(1, session.closed)
    }

    @Test
    fun `default stream handler closes the sessions`() {
        val session = CountingSession()

        val stream = LegacyHandler({ response }, emitter)
            .handleJsonRpcStream(SendStreamingMessageRequest("req-1", params), "req-1", listOf(session))

        assertSame(emitter, stream)
        assertEquals(1, session.closed)
    }
}
