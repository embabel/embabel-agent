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
package com.embabel.agent.a2a.client

import com.embabel.agent.a2a.client.spi.A2AClientExtension
import com.embabel.agent.a2a.client.spi.SpringRestClientA2AHttpClient
import com.embabel.agent.spi.support.ExecutorAsyncer
import com.embabel.common.util.EmbabelObjectMapperHolder
import io.a2a.spec.AgentCard
import io.a2a.spec.AgentExtension
import io.a2a.spec.Message
import io.a2a.spec.Task
import io.a2a.spec.TextPart
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.web.client.RestClient
import java.util.UUID

/**
 * The client asks a remote agent for an extension only when the remote card declares it and the
 * extension wants it for this call, and hands the returned task to the extensions it asked for.
 * Runs over real HTTP against an [A2ATestAgent].
 */
class EmbabelA2AClientExtensionTest {

    private var agent: A2ATestAgent? = null

    @AfterEach
    fun stopAgent() {
        agent?.close()
    }

    private class RecordingExtension(
        override val uri: String,
        private val wanted: Boolean = true,
    ) : A2AClientExtension {
        val responses = mutableListOf<Task>()
        override fun activateFor(remoteCard: AgentCard) = wanted
        override fun onResponse(task: Task) {
            responses += task
        }
    }

    private fun declared(uri: String) = AgentExtension.Builder().uri(uri).description("test").required(false).build()

    private fun remote(vararg declares: String, protocolVersion: String = "0.3.0") = A2ATestAgent(
        extensions = declares.map { declared(it) },
        protocolVersion = protocolVersion,
        jsonRpcResponder = { id -> A2ATestAgent.jsonRpcResult(id, TASK_JSON) },
    ).also { agent = it }

    private fun clientWith(vararg extensions: A2AClientExtension): EmbabelA2AClient {
        val restClient = RestClient.create()
        return EmbabelA2AClient(
            httpClientFactory = { SpringRestClientA2AHttpClient(restClient, ExecutorAsyncer { it.run() }) },
            objectMapperHolder = EmbabelObjectMapperHolder.createDefault(),
            cardRestClient = restClient,
            extensions = extensions.toList(),
        )
    }

    private fun message(): Message =
        Message.Builder()
            .role(Message.Role.USER)
            .messageId(UUID.randomUUID().toString())
            .parts(listOf(TextPart("hello")))
            .build()

    @Test
    fun `asks for an extension the remote card declares`() {
        val remote = remote("urn:test:a")
        clientWith(RecordingExtension("urn:test:a")).sendMessage(remote.baseUrl, message())
        assertEquals("urn:test:a", remote.lastRequestHeaders["x-a2a-extensions"])
    }

    @Test
    fun `does not ask for an extension the remote card does not declare`() {
        val remote = remote()
        clientWith(RecordingExtension("urn:test:a")).sendMessage(remote.baseUrl, message())
        assertNull(remote.lastRequestHeaders["x-a2a-extensions"])
        assertNull(remote.lastRequestHeaders["a2a-extensions"])
    }

    @Test
    fun `does not ask when the extension declines`() {
        val remote = remote("urn:test:a")
        clientWith(RecordingExtension("urn:test:a", wanted = false)).sendMessage(remote.baseUrl, message())
        assertNull(remote.lastRequestHeaders["x-a2a-extensions"])
    }

    @Test
    fun `uses the A2A 0_3 header name for a 0_3 agent`() {
        val remote = remote("urn:test:a", protocolVersion = "0.3.0")
        clientWith(RecordingExtension("urn:test:a")).sendMessage(remote.baseUrl, message())
        assertEquals("urn:test:a", remote.lastRequestHeaders["x-a2a-extensions"])
        assertNull(remote.lastRequestHeaders["a2a-extensions"])
    }

    @Test
    fun `uses the A2A 1_0 header name for a newer agent`() {
        val remote = remote("urn:test:a", protocolVersion = "1.0.0")
        clientWith(RecordingExtension("urn:test:a")).sendMessage(remote.baseUrl, message())
        assertEquals("urn:test:a", remote.lastRequestHeaders["a2a-extensions"])
        assertNull(remote.lastRequestHeaders["x-a2a-extensions"])
    }

    @Test
    fun `asks for several extensions in one header`() {
        val remote = remote("urn:test:a", "urn:test:b")
        clientWith(RecordingExtension("urn:test:a"), RecordingExtension("urn:test:b")).sendMessage(remote.baseUrl, message())
        val asked = remote.lastRequestHeaders["x-a2a-extensions"]!!.split(",").map { it.trim() }.toSet()
        assertEquals(setOf("urn:test:a", "urn:test:b"), asked)
    }

    @Test
    fun `passes the returned task to the extensions it asked for`() {
        val remote = remote("urn:test:a")
        val extension = RecordingExtension("urn:test:a")
        val task = clientWith(extension).sendMessage(remote.baseUrl, message())
        assertEquals(listOf(task.id), extension.responses.map { it.id })
    }

    @Test
    fun `does not pass the task to extensions it did not ask for`() {
        val remote = remote("urn:test:a")
        val declined = RecordingExtension("urn:test:a", wanted = false)
        val undeclared = RecordingExtension("urn:test:b")
        clientWith(declined, undeclared).sendMessage(remote.baseUrl, message())
        assertTrue(declined.responses.isEmpty())
        assertTrue(undeclared.responses.isEmpty())
    }

    @Test
    fun `an extension that fails on the response does not fail the call`() {
        val remote = remote("urn:test:a")
        val failing = object : A2AClientExtension {
            override val uri = "urn:test:a"
            override fun activateFor(remoteCard: AgentCard) = true
            override fun onResponse(task: Task) =
                throw IllegalStateException("broken extension").apply { stackTrace = emptyArray() }
        }

        val task = clientWith(failing).sendMessage(remote.baseUrl, message())

        assertEquals("t-1", task.id)
    }

    private companion object {
        const val TASK_JSON =
            """{"kind":"task","id":"t-1","contextId":"c-1","status":{"state":"completed"},""" +
                """"artifacts":[{"artifactId":"a-1","parts":[{"kind":"text","text":"done"}]}]}"""
    }
}
