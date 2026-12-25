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
import com.embabel.common.util.EmbabelObjectMapperHolder
import io.a2a.spec.AgentExtension
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The card declares the extensions this server supports, as the A2A specification asks
 * (`capabilities.extensions`). It lists whatever extensions are registered, and knows nothing about any of them.
 */
class AgentCardExtensionsTest {

    private val mapper = EmbabelObjectMapperHolder.createDefault().get()

    private val platform: AgentPlatform = mockk {
        every { name } returns "endocrinology"
        every { description } returns "Endocrinology agent"
        every { goals } returns emptySet()
    }

    private fun extension(uri: String): A2AServerExtension = object : A2AServerExtension {
        override val agentExtension: AgentExtension = AgentExtension.Builder()
            .uri(uri)
            .description("test extension")
            .required(false)
            .build()

        override fun activate(request: A2AExtensionRequest) = object : A2AServerExtension.Session {}
    }

    private fun handler(extensions: List<A2AServerExtension>) = EmbabelServerGoalsAgentCardHandler(
        agentPlatform = platform,
        a2ARequestHandler = mockk<A2ARequestHandler>(),
        goalFilter = { true },
        extensions = extensions,
    )

    @Test
    fun `no extensions registered gives an empty extension list`() {
        val card = handler(emptyList()).agentCard("http", "localhost", 8080)
        assertTrue(card.capabilities().extensions().isEmpty())
    }

    @Test
    fun `registered extensions are listed in registration order`() {
        val card = handler(listOf(extension("urn:test:a"), extension("urn:test:b")))
            .agentCard("http", "localhost", 8080)
        assertEquals(listOf("urn:test:a", "urn:test:b"), card.capabilities().extensions().map { it.uri() })
    }

    @Test
    fun `optional extension is published as required false`() {
        val card = handler(listOf(extension("urn:test:a"))).agentCard("http", "localhost", 8080)
        val published = mapper.readTree(mapper.writeValueAsString(card))["capabilities"]["extensions"].single()
        assertEquals("urn:test:a", published["uri"].asText())
        assertEquals(false, published["required"].asBoolean())
    }
}
