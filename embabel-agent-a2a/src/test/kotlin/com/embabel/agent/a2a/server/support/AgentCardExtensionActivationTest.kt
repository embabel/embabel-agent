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
package com.embabel.agent.a2a.server.support

import com.embabel.agent.a2a.server.A2ARequestHandler
import com.embabel.agent.a2a.server.spi.A2AExtensionRequest
import com.embabel.agent.a2a.server.spi.A2AServerExtension
import com.embabel.agent.core.AgentPlatform
import io.a2a.spec.AgentExtension
import io.a2a.spec.GetTaskRequest
import io.a2a.spec.JSONRPCResponse
import io.a2a.spec.Message
import io.a2a.spec.MessageSendParams
import io.a2a.spec.SendMessageRequest
import io.a2a.spec.SendStreamingMessageRequest
import io.a2a.spec.TaskIdParams
import io.a2a.spec.TaskQueryParams
import io.a2a.spec.TaskResubscriptionRequest
import io.a2a.spec.TextPart
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

/**
 * The card handler activates the extensions it declares, and only those, for a request that asks
 * for them. It passes their sessions to the request handler and reports what it activated, so the
 * response can echo it.
 */
class AgentCardExtensionActivationTest {

    private val platform: AgentPlatform = mockk {
        every { name } returns "endocrinology"
        every { description } returns "Endocrinology agent"
        every { goals } returns emptySet()
    }

    private val response = mockk<JSONRPCResponse<*>>()
    private var sessionsSeen: List<A2AServerExtension.Session>? = null
    private val emitter = SseEmitter()
    private val requestHandler = mockk<A2ARequestHandler> {
        every { handleJsonRpc(any(), any<List<A2AServerExtension.Session>>()) } answers {
            sessionsSeen = secondArg()
            response
        }
        every { handleJsonRpcStream(any(), any(), any<List<A2AServerExtension.Session>>()) } answers {
            sessionsSeen = thirdArg()
            emitter
        }
    }

    private class RecordingExtension(uri: String) : A2AServerExtension {
        val activations = mutableListOf<A2AExtensionRequest>()
        val session = object : A2AServerExtension.Session {}

        override val agentExtension: AgentExtension = AgentExtension.Builder()
            .uri(uri)
            .description("test extension")
            .required(false)
            .build()

        override fun activate(request: A2AExtensionRequest): A2AServerExtension.Session {
            activations += request
            return session
        }
    }

    private val a = RecordingExtension("urn:test:a")
    private val b = RecordingExtension("urn:test:b")

    private val handler = EmbabelServerGoalsAgentCardHandler(
        agentPlatform = platform,
        a2ARequestHandler = requestHandler,
        goalFilter = { true },
        extensions = listOf(a, b),
    )

    private val params = MessageSendParams(
        Message.Builder()
            .messageId("msg-1")
            .role(Message.Role.USER)
            .parts(listOf(TextPart("hello")))
            .build(),
        null,
        null,
    )

    private val send = SendMessageRequest("req-1", params)

    @Test
    fun `activates only declared extensions that were requested`() {
        handler.handleJsonRpc(send, setOf("urn:test:b", "urn:test:x"))
        assertTrue(a.activations.isEmpty())
        assertEquals(1, b.activations.size)
    }

    @Test
    fun `extension sees every requested URI and the message params`() {
        handler.handleJsonRpc(send, setOf("urn:test:b", "urn:test:x"))
        val request = b.activations.single()
        assertEquals(setOf("urn:test:b", "urn:test:x"), request.requestedUris)
        assertSame(params, request.params)
    }

    @Test
    fun `request handler receives the sessions of the activated extensions`() {
        handler.handleJsonRpc(send, setOf("urn:test:b"))
        assertEquals(listOf(b.session), sessionsSeen)
    }

    @Test
    fun `reports the activated URIs for the response header`() {
        val handled = handler.handleJsonRpc(send, setOf("urn:test:b", "urn:test:x"))
        assertSame(response, handled.response)
        assertEquals(setOf("urn:test:b"), handled.activatedExtensionUris)
    }

    @Test
    fun `nothing requested activates nothing`() {
        val handled = handler.handleJsonRpc(send, emptySet())
        assertTrue(a.activations.isEmpty() && b.activations.isEmpty())
        assertEquals(emptyList<A2AServerExtension.Session>(), sessionsSeen)
        assertEquals(emptySet<String>(), handled.activatedExtensionUris)
    }

    @Test
    fun `tasks get activates no extension`() {
        val handled = handler.handleJsonRpc(GetTaskRequest("req-2", TaskQueryParams("task-1")), setOf("urn:test:a"))
        assertTrue(a.activations.isEmpty())
        assertEquals(emptyList<A2AServerExtension.Session>(), sessionsSeen)
        assertEquals(emptySet<String>(), handled.activatedExtensionUris)
    }

    @Test
    fun `message stream activates a requested extension the card declares`() {
        val handled = handler.handleJsonRpcStream(SendStreamingMessageRequest("req-1", params), "req-1", setOf("urn:test:b", "urn:test:x"))
        assertSame(params, b.activations.single().params)
        assertEquals(listOf(b.session), sessionsSeen)
        assertSame(emitter, handled.emitter)
        assertEquals(setOf("urn:test:b"), handled.activatedExtensionUris)
    }

    @Test
    fun `resubscribe activates nothing`() {
        val handled = handler.handleJsonRpcStream(TaskResubscriptionRequest("req-2", TaskIdParams("task-1")), "req-2", setOf("urn:test:a"))
        assertTrue(a.activations.isEmpty())
        assertEquals(emptyList<A2AServerExtension.Session>(), sessionsSeen)
        assertEquals(emptySet<String>(), handled.activatedExtensionUris)
    }

    @Test
    fun `failed activation closes the sessions already started`() {
        var closed = 0
        val first = object : A2AServerExtension {
            override val agentExtension: AgentExtension = AgentExtension.Builder()
                .uri("urn:test:first")
                .description("starts a session")
                .required(false)
                .build()

            override fun activate(request: A2AExtensionRequest) = object : A2AServerExtension.Session {
                override fun close() {
                    closed++
                }
            }
        }
        val failing = object : A2AServerExtension {
            override val agentExtension: AgentExtension = AgentExtension.Builder()
                .uri("urn:test:failing")
                .description("fails to activate")
                .required(false)
                .build()

            override fun activate(request: A2AExtensionRequest): A2AServerExtension.Session =
                throw IllegalStateException("activation failed")
        }
        val handler = EmbabelServerGoalsAgentCardHandler(
            agentPlatform = platform,
            a2ARequestHandler = requestHandler,
            goalFilter = { true },
            extensions = listOf(first, failing),
        )

        val e = assertThrows<IllegalStateException> {
            handler.handleJsonRpc(send, setOf("urn:test:first", "urn:test:failing"))
        }

        assertEquals("activation failed", e.message)
        assertEquals(1, closed)
        assertNull(sessionsSeen, "the request handler must not run when activation fails")
    }
}
