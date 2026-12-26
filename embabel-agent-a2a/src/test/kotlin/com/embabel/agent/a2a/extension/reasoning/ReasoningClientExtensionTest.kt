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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.AgentProcess.Companion.withCurrent
import com.embabel.common.core.thinking.ThinkingBlock
import com.embabel.common.core.thinking.ThinkingTagType
import com.embabel.common.util.EmbabelObjectMapperHolder
import io.a2a.spec.AgentCard
import io.a2a.spec.Artifact
import io.a2a.spec.Task
import io.a2a.spec.TaskState
import io.a2a.spec.TaskStatus
import io.a2a.spec.TextPart
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

/**
 * The reasoning extension on the client: inside a request that records reasoning, it asks the
 * remote agent for its reasoning and adds the node it returns as a child. A node it cannot trust
 * is dropped with a warning; the response itself is never affected.
 */
class ReasoningClientExtensionTest {

    private val mapper = EmbabelObjectMapperHolder.createDefault().get()
    private val recordings = ReasoningRecordings()
    private val extension = ReasoningClientExtension(recordings, EmbabelObjectMapperHolder.createDefault())
    private val card = mockk<AgentCard>()

    private val logger = LoggerFactory.getLogger(ReasoningClientExtension::class.java) as Logger
    private val warnings = ListAppender<ILoggingEvent>()

    @BeforeEach
    fun captureWarnings() {
        warnings.start()
        logger.addAppender(warnings)
    }

    @AfterEach
    fun releaseWarnings() {
        logger.detachAppender(warnings)
    }

    private fun process(id: String): AgentProcess = mockk(relaxed = true) {
        every { this@mockk.id } returns id
    }

    private fun recordingFor(processId: String) =
        ReasoningRecording("EndocrinologyAgent").also { recordings.register(processId, it) }

    private fun taskWith(metadata: Map<String, Any>?) = Task.Builder()
        .id("remote-task")
        .contextId("ctx-1")
        .status(TaskStatus(TaskState.COMPLETED))
        .artifacts(
            listOf(
                Artifact.Builder()
                    .artifactId("result")
                    .parts(listOf(TextPart("out")))
                    .metadata(metadata)
                    .build(),
            ),
        )
        .build()

    private fun taskWith(node: ReasoningNode) =
        taskWith(mapOf(REASONING_EXTENSION_URI to mapper.convertValue(node, Map::class.java)))

    private fun warned() = warnings.list.any { it.level == Level.WARN }

    @Test
    fun `asks only inside a request that records reasoning`() {
        recordingFor("p1")
        assertTrue(process("p1").withCurrent { extension.activateFor(card) })
        assertFalse(process("p9").withCurrent { extension.activateFor(card) })
        assertFalse(extension.activateFor(card))
    }

    @Test
    fun `adds the remote node as a child`() {
        val recording = recordingFor("p1")
        val remote = ReasoningNode(
            agent = "NephrologyAgent",
            taskId = "remote-task",
            steps = listOf(ReasoningStep(action = "kidney", blocks = listOf(ThinkingBlock("eGFR low", ThinkingTagType.TAG, "think")))),
        )

        process("p1").withCurrent { extension.onResponse(taskWith(remote)) }

        val child = recording.toNode()!!.children.single()
        assertEquals("NephrologyAgent", child.agent)
        assertEquals(remote.steps.single().blocks, child.steps.single().blocks)
    }

    @Test
    fun `ignores a response without reasoning`() {
        val recording = recordingFor("p1")
        process("p1").withCurrent { extension.onResponse(taskWith(metadata = null)) }
        assertNull(recording.toNode())
        assertFalse(warned())
    }

    @Test
    fun `drops a malformed node`() {
        val recording = recordingFor("p1")
        process("p1").withCurrent {
            extension.onResponse(taskWith(mapOf(REASONING_EXTENSION_URI to "not a node")))
            extension.onResponse(taskWith(mapOf(REASONING_EXTENSION_URI to mapOf("steps" to emptyList<Any>()))))
        }
        assertNull(recording.toNode())
        assertTrue(warned())
    }

    @Test
    fun `drops a node deeper than the limit`() {
        val recording = recordingFor("p1")
        var node = ReasoningNode(agent = "leaf")
        repeat(MAX_REMOTE_REASONING_DEPTH) { node = ReasoningNode(agent = "level-$it", children = listOf(node)) }

        process("p1").withCurrent { extension.onResponse(taskWith(node)) }

        assertNull(recording.toNode())
        assertTrue(warned())
    }

    @Test
    fun `keeps a node at the depth limit`() {
        val recording = recordingFor("p1")
        var node = ReasoningNode(agent = "leaf")
        repeat(MAX_REMOTE_REASONING_DEPTH - 1) { node = ReasoningNode(agent = "level-$it", children = listOf(node)) }

        process("p1").withCurrent { extension.onResponse(taskWith(node)) }

        assertEquals(1, recording.toNode()!!.children.size)
    }

    @Test
    fun `drops a node larger than the limit`() {
        val recording = recordingFor("p1")
        val big = "x".repeat(MAX_REMOTE_REASONING_BYTES)
        val node = ReasoningNode(
            agent = "NephrologyAgent",
            steps = listOf(ReasoningStep(blocks = listOf(ThinkingBlock(big, ThinkingTagType.TAG, "think")))),
        )

        process("p1").withCurrent { extension.onResponse(taskWith(node)) }

        assertNull(recording.toNode())
        assertTrue(warned())
    }

    @Test
    fun `ignores a response outside any recording`() {
        extension.onResponse(taskWith(ReasoningNode(agent = "NephrologyAgent")))
        assertFalse(warned())
    }
}
