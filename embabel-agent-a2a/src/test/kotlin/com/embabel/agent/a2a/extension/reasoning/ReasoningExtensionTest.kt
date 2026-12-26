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
package com.embabel.agent.a2a.extension.reasoning

import com.embabel.agent.a2a.server.A2ARequestHandler
import com.embabel.agent.a2a.server.spi.A2AExtensionRequest
import com.embabel.agent.a2a.server.spi.A2AServerExtension
import com.embabel.agent.a2a.server.support.EmbabelServerGoalsAgentCardHandler
import com.embabel.agent.api.event.AgentProcessCreationEvent
import com.embabel.agent.core.Agent
import com.embabel.agent.core.AgentPlatform
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.AgentProcess.Companion.withCurrent
import com.embabel.agent.core.ProcessOptions
import io.a2a.spec.AgentCard
import io.a2a.spec.Message
import io.a2a.spec.MessageSendParams
import io.a2a.spec.TextPart
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * [ReasoningExtension] is the one way to get the reasoning extension, as beans or as plain objects:
 * its server and client sides share one registry, so calls made while handling a request find the
 * request's recording.
 */
class ReasoningExtensionTest {

    private val card = mockk<AgentCard>()

    private val request = A2AExtensionRequest(
        requestedUris = setOf(REASONING_EXTENSION_URI),
        params = MessageSendParams(
            Message.Builder()
                .messageId("msg-1")
                .role(Message.Role.USER)
                .parts(listOf(TextPart("assess TSH")))
                .build(),
            null,
            null,
        ),
    )

    private fun process(id: String): AgentProcess = mockk(relaxed = true) {
        every { this@mockk.id } returns id
        every { parentId } returns null
        every { agent } returns mockk<Agent> { every { name } returns "EndocrinologyAgent" }
    }

    /** Starts a request on the server side and creates its agent process, as the platform would. */
    private fun startRequest(reasoning: ReasoningExtension, process: AgentProcess): A2AServerExtension.Session {
        val session = reasoning.server.activate(request)
        session.processOptions(ProcessOptions()).listeners.single().onProcessEvent(AgentProcessCreationEvent(process))
        return session
    }

    @Test
    fun `server and client share one registry`() {
        val reasoning = ReasoningExtension()
        val root = process("p1")
        startRequest(reasoning, root)

        assertTrue(root.withCurrent { reasoning.client.activateFor(card) })
    }

    @Test
    fun `each instance has its own registry`() {
        val first = ReasoningExtension()
        val second = ReasoningExtension()
        val root = process("p1")
        startRequest(first, root)

        assertFalse(root.withCurrent { second.client.activateFor(card) })
    }

    @Test
    fun `works without Spring`() {
        val platform: AgentPlatform = mockk {
            every { name } returns "endocrinology"
            every { description } returns "Endocrinology agent"
            every { goals } returns emptySet()
        }
        val handler = EmbabelServerGoalsAgentCardHandler(
            agentPlatform = platform,
            a2ARequestHandler = mockk<A2ARequestHandler>(),
            goalFilter = { true },
            extensions = listOf(ReasoningExtension().server),
        )

        val declared = handler.agentCard("http", "localhost", 8080).capabilities().extensions().map { it.uri() }

        assertEquals(listOf(REASONING_EXTENSION_URI), declared)
    }
}
