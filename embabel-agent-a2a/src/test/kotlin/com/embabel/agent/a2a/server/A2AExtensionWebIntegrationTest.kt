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

import com.embabel.agent.a2a.A2A_EXTENSIONS_HEADER
import com.embabel.agent.a2a.A2A_EXTENSIONS_HEADER_V0_3
import com.embabel.agent.a2a.example.simple.horoscope.TestHoroscopeService
import com.embabel.agent.a2a.example.simple.horoscope.kotlin.TestStarNewsFinder
import com.embabel.agent.a2a.server.config.FakeAiConfiguration
import com.embabel.agent.a2a.server.config.FakeRankerConfiguration
import com.embabel.agent.a2a.server.spi.A2AExtensionRequest
import com.embabel.agent.a2a.server.spi.A2AServerExtension
import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.core.AgentPlatform
import com.embabel.common.util.EmbabelObjectMapperHolder
import io.a2a.spec.AgentExtension
import io.a2a.spec.Artifact
import io.a2a.spec.SendMessageRequest
import io.a2a.spec.SendStreamingMessageRequest
import io.a2a.spec.Task
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.EnableAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.ComponentScan
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Profile
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.time.Duration

private const val ECHO_EXTENSION_URI = "urn:test:echo"

/** Marks a decorated task, so the web test can see the session ran. */
private const val ECHO_METADATA_KEY = "urn:test:echo"

/**
 * A data-only test extension: it adds a metadata entry to the task and to each of its artifacts,
 * since a stream carries only the artifacts. Only active under its own profile, so other web tests
 * keep a card without extensions.
 */
@TestConfiguration
@Profile("a2a-extension-test")
class EchoExtensionTestConfiguration {

    @Bean
    fun echoExtension(): A2AServerExtension = object : A2AServerExtension {
        override val agentExtension: AgentExtension = AgentExtension.Builder()
            .uri(ECHO_EXTENSION_URI)
            .description("Test extension that marks the task")
            .required(false)
            .build()

        override fun activate(request: A2AExtensionRequest) = object : A2AServerExtension.Session {
            override fun decorate(task: Task): Task =
                Task.Builder(task)
                    .metadata((task.metadata ?: emptyMap()) + (ECHO_METADATA_KEY to true))
                    .artifacts(
                        task.artifacts.map {
                            Artifact.Builder(it).metadata((it.metadata ?: emptyMap()) + (ECHO_METADATA_KEY to true)).build()
                        },
                    )
                    .build()
        }
    }
}

/**
 * Extension activation over HTTP: the client asks with the extensions header, the server echoes
 * what it activated, and an extension it does not declare changes nothing.
 */
@SpringBootTest
@ActiveProfiles(value = ["test", "a2a-extension-test"])
@AutoConfigureMockMvc(addFilters = false)
@EnableAutoConfiguration
@ComponentScan(basePackages = ["com.embabel.agent.a2a"])
@Import(
    value = [
        FakeAiConfiguration::class,
        FakeRankerConfiguration::class,
        EchoExtensionTestConfiguration::class,
    ]
)
class A2AExtensionWebIntegrationTest(
    @Autowired
    private val mockMvc: MockMvc,
    @Autowired
    private val agentPlatform: AgentPlatform,
    @Autowired
    private val embabelObjectMapperHolder: EmbabelObjectMapperHolder,
    @Autowired
    private val horoscopeService: TestHoroscopeService,
) {

    @BeforeEach
    fun setup() {
        AgentMetadataReader().createAgentScopes(
            TestStarNewsFinder(
                horoscopeService = horoscopeService,
                wordCount = 100,
                storyCount = 5,
            ),
        ).forEach { agentPlatform.deploy(it) }
    }

    private fun sendMessage(taskId: String, method: String = SendMessageRequest.METHOD): String =
        embabelObjectMapperHolder.get().writeValueAsString(
            mapOf(
                "jsonrpc" to "2.0",
                "id" to "send-$taskId",
                "method" to method,
                "params" to mapOf(
                    "message" to mapOf(
                        "kind" to "message",
                        "messageId" to "msg-$taskId",
                        "role" to "user",
                        "taskId" to taskId,
                        "contextId" to "ctx-$taskId",
                        "parts" to listOf(mapOf("kind" to "text", "text" to "Hello, agent!")),
                    ),
                ),
            ),
        )

    private fun post(taskId: String, vararg headers: Pair<String, String>): MvcResult = mockMvc.post("/a2a") {
        contentType = MediaType.APPLICATION_JSON
        content = sendMessage(taskId)
        headers.forEach { (name, value) -> header(name, value) }
    }.andReturn()

    /** Posts a message/stream request and waits for the stream to close. */
    private fun postStream(taskId: String, vararg headers: Pair<String, String>): MvcResult {
        val result = mockMvc.post("/a2a") {
            contentType = MediaType.APPLICATION_JSON
            content = sendMessage(taskId, SendStreamingMessageRequest.METHOD)
            headers.forEach { (name, value) -> header(name, value) }
        }.andExpect {
            request { asyncStarted() }
        }.andReturn()
        result.getAsyncResult(Duration.ofSeconds(10).toMillis())
        return result
    }

    private fun sseResults(result: MvcResult) = result.response.contentAsString.lineSequence()
        .filter { it.startsWith("data:") }
        .map { embabelObjectMapperHolder.get().readTree(it.removePrefix("data:"))["result"] }
        .toList()

    private fun taskOf(result: MvcResult) = embabelObjectMapperHolder.get().readTree(result.response.contentAsString)["result"]

    @Test
    fun `both agent card paths declare the extension as optional`() {
        for (path in listOf("/a2a/.well-known/agent-card.json", "/a2a/.well-known/agent.json")) {
            val card = embabelObjectMapperHolder.get().readTree(mockMvc.get(path).andReturn().response.contentAsString)
            val declared = card["capabilities"]["extensions"].single()
            assertEquals(ECHO_EXTENSION_URI, declared["uri"].asText(), path)
            assertEquals(false, declared["required"].asBoolean(), path)
        }
    }

    @Test
    fun `echoes an activated extension in the response header`() {
        val result = post("task-echo", A2A_EXTENSIONS_HEADER to ECHO_EXTENSION_URI)
        assertEquals(ECHO_EXTENSION_URI, result.response.getHeader(A2A_EXTENSIONS_HEADER))
    }

    @Test
    fun `echoes under the A2A 0_3 header name when the client used it`() {
        val result = post("task-echo-03", A2A_EXTENSIONS_HEADER_V0_3 to ECHO_EXTENSION_URI)
        assertEquals(ECHO_EXTENSION_URI, result.response.getHeader(A2A_EXTENSIONS_HEADER_V0_3))
        assertNull(result.response.getHeader(A2A_EXTENSIONS_HEADER))
    }

    @Test
    fun `activated extension decorates the task`() {
        val result = post("task-decorated", A2A_EXTENSIONS_HEADER to ECHO_EXTENSION_URI)
        assertEquals(true, taskOf(result)["metadata"][ECHO_METADATA_KEY].asBoolean())
    }

    @Test
    fun `echoes an activated extension on a stream`() {
        val result = postStream("task-stream-echo", A2A_EXTENSIONS_HEADER to ECHO_EXTENSION_URI)
        assertEquals(ECHO_EXTENSION_URI, result.response.getHeader(A2A_EXTENSIONS_HEADER))
    }

    @Test
    fun `stream carries the decorated artifact`() {
        val result = postStream("task-stream-decorated", A2A_EXTENSIONS_HEADER to ECHO_EXTENSION_URI)
        val artifact = sseResults(result).single { it["kind"].asText() == "artifact-update" }["artifact"]
        assertEquals(true, artifact["metadata"][ECHO_METADATA_KEY].asBoolean())
    }

    @Test
    fun `does not echo an extension that was not declared`() {
        val result = post("task-unknown", A2A_EXTENSIONS_HEADER to "$ECHO_EXTENSION_URI, urn:test:unknown")
        assertEquals(ECHO_EXTENSION_URI, result.response.getHeader(A2A_EXTENSIONS_HEADER))
    }

    @Test
    fun `undeclared extension leaves the response unchanged`() {
        val plain = post("task-plain")
        val unknown = post("task-only-unknown", A2A_EXTENSIONS_HEADER to "urn:test:unknown")

        assertNull(unknown.response.getHeader(A2A_EXTENSIONS_HEADER))
        assertNull(taskOf(unknown)["metadata"]?.get(ECHO_METADATA_KEY))
        assertEquals(plain.response.status, unknown.response.status)
        assertEquals(taskOf(plain)["status"]["state"], taskOf(unknown)["status"]["state"])
    }
}
