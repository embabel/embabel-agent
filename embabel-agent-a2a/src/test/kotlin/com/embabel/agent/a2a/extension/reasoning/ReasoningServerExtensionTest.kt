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
import com.embabel.agent.a2a.server.spi.A2AExtensionRequest
import com.embabel.agent.a2a.server.spi.A2AServerExtension
import com.embabel.agent.api.event.AgentProcessCreationEvent
import com.embabel.agent.api.event.AgenticEventListener
import com.embabel.agent.api.event.LlmRequestEvent
import com.embabel.agent.core.Action
import com.embabel.agent.core.Agent
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.ProcessOptions
import com.embabel.common.ai.model.LlmMetadata
import com.embabel.common.core.thinking.ThinkingBlock
import com.embabel.common.core.thinking.ThinkingOrigin
import com.embabel.common.core.thinking.ThinkingResponse
import com.embabel.common.core.thinking.ThinkingTagType
import com.embabel.common.util.EmbabelObjectMapperHolder
import io.a2a.spec.Artifact
import io.a2a.spec.Message
import io.a2a.spec.MessageSendParams
import io.a2a.spec.Task
import io.a2a.spec.TaskState
import io.a2a.spec.TaskStatus
import io.a2a.spec.TextPart
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.time.Duration

/**
 * The reasoning extension on the server: it records the thinking of every LLM call made while
 * the request's agent runs, and returns it with the result artifact. The node describes the
 * whole run, child processes included; the artifact only carries it.
 */
class ReasoningServerExtensionTest {

    private val mapperHolder = EmbabelObjectMapperHolder.createDefault()
    private val recordings = ReasoningRecordings()
    private val extension = ReasoningServerExtension(recordings, mapperHolder)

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

    private fun process(id: String, parentId: String? = null, agentName: String = "EndocrinologyAgent"): AgentProcess =
        mockk(relaxed = true) {
            every { this@mockk.id } returns id
            every { this@mockk.parentId } returns parentId
            every { agent } returns mockk<Agent> { every { name } returns agentName }
        }

    private fun listenerOf(session: A2AServerExtension.Session): AgenticEventListener =
        session.processOptions(ProcessOptions()).listeners.single()

    private fun llmRequest(process: AgentProcess, action: String?, model: String) = LlmRequestEvent(
        agentProcess = process,
        action = action?.let { name -> mockk<Action> { every { this@mockk.name } returns name } },
        outputClass = String::class.java,
        interaction = mockk(relaxed = true),
        llmMetadata = mockk<LlmMetadata> { every { name } returns model },
        messages = emptyList(),
    )

    private fun block(content: String) =
        ThinkingBlock(content, ThinkingTagType.TAG, "think", ThinkingOrigin.PROMPT_EXTRACTED)

    private fun completedTask() = Task.Builder()
        .id("task-1")
        .contextId("ctx-1")
        .status(TaskStatus(TaskState.COMPLETED))
        .artifacts(listOf(Artifact.Builder().artifactId("result").parts(listOf(TextPart("out"))).build()))
        .build()

    private fun nodeIn(task: Task): ReasoningNode? =
        task.artifacts.single().metadata?.get(REASONING_EXTENSION_URI)
            ?.let { mapperHolder.get().convertValue(it, ReasoningNode::class.java) }

    @Test
    fun `card entry is the reasoning URI and optional`() {
        assertEquals(REASONING_EXTENSION_URI, extension.agentExtension.uri())
        assertFalse(extension.agentExtension.required())
        assertTrue(extension.agentExtension.description().isNotBlank())
    }

    @Test
    fun `session adds its listener to the process options`() {
        val options = ProcessOptions()
        val listeners = extension.activate(request).processOptions(options).listeners
        assertEquals(options.listeners.size + 1, listeners.size)
    }

    @Test
    fun `root process creation registers the request's recording`() {
        val root = process("p1")
        listenerOf(extension.activate(request)).onProcessEvent(AgentProcessCreationEvent(root))
        assertNotNull(recordings.find(root))
    }

    @Test
    fun `child process creation registers the same recording`() {
        val root = process("p1")
        val child = process("p1 >> c1", parentId = "p1", agentName = "LabAgent")
        val listener = listenerOf(extension.activate(request))
        listener.onProcessEvent(AgentProcessCreationEvent(root))
        listener.onProcessEvent(AgentProcessCreationEvent(child))
        assertSame(recordings.find(root), recordings.find(child))
    }

    @Test
    fun `a node larger than the limit is left out`() {
        val logger = LoggerFactory.getLogger(ReasoningServerExtension::class.java) as Logger
        val warnings = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(warnings)
        try {
            val root = process("p1")
            val session = extension.activate(request)
            val listener = listenerOf(session)
            listener.onProcessEvent(AgentProcessCreationEvent(root))
            // Our own client drops a node over the limit, so the server must not send one
            val big = "x".repeat(MAX_REMOTE_REASONING_BYTES)
            listener.onProcessEvent(
                llmRequest(root, "assess", "m").thinkingResponseEvent(ThinkingResponse("a", listOf(block(big))), Duration.ZERO),
            )
            val task = completedTask()

            val decorated = session.decorate(task)

            // Checked without printing the artifact: on failure it would dump the whole oversized node
            assertFalse(
                decorated.artifacts.single().metadata?.containsKey(REASONING_EXTENSION_URI) == true,
                "the oversized node must be left out",
            )
            assertTrue(task.artifacts.single().parts == decorated.artifacts.single().parts, "the output must be unchanged")
            assertTrue(decorated.artifacts.single().extensions.isNullOrEmpty())
            assertTrue(warnings.list.any { it.level == Level.WARN })
        } finally {
            logger.detachAppender(warnings)
        }
    }

    @Test
    fun `a process created after close is not registered`() {
        val root = process("p1")
        val late = process("p1 >> late", parentId = "p1", agentName = "LabAgent")
        val session = extension.activate(request)
        val listener = listenerOf(session)
        listener.onProcessEvent(AgentProcessCreationEvent(root))

        session.close()
        // A thread the agent left running creates a process after the request has ended
        listener.onProcessEvent(AgentProcessCreationEvent(late))

        assertNull(recordings.find(late))
        assertNull(recordings.find(root))
    }

    @Test
    fun `a root process created after close is not registered`() {
        val session = extension.activate(request)
        val listener = listenerOf(session)
        session.close()

        val root = process("p1")
        listener.onProcessEvent(AgentProcessCreationEvent(root))

        assertNull(recordings.find(root))
    }

    @Test
    fun `thinking response becomes a step with action and model`() {
        val root = process("p1")
        val session = extension.activate(request)
        val listener = listenerOf(session)
        listener.onProcessEvent(AgentProcessCreationEvent(root))
        listener.onProcessEvent(
            llmRequest(root, "assess", "gpt-6.1-terra")
                .thinkingResponseEvent(ThinkingResponse("high", listOf(block("TSH is high"))), Duration.ZERO),
        )

        val node = nodeIn(session.decorate(completedTask()))!!
        assertEquals("EndocrinologyAgent", node.agent)
        val step = node.steps.single()
        assertEquals("assess", step.action)
        assertEquals("gpt-6.1-terra", step.model)
        assertEquals(listOf(block("TSH is high")), step.blocks)
    }

    @Test
    fun `successful maybe thinking response becomes a step`() {
        val root = process("p1")
        val session = extension.activate(request)
        val listener = listenerOf(session)
        listener.onProcessEvent(AgentProcessCreationEvent(root))
        listener.onProcessEvent(
            llmRequest(root, "assess", "gpt-6.1-terra").maybeThinkingResponseEvent(
                Result.success(ThinkingResponse("high", listOf(block("TSH is high")))),
                Duration.ZERO,
            ),
        )

        assertEquals(1, nodeIn(session.decorate(completedTask()))!!.steps.size)
    }

    @Test
    fun `child process steps belong to the same node`() {
        val root = process("p1")
        val child = process("p1 >> c1", parentId = "p1", agentName = "LabAgent")
        val session = extension.activate(request)
        val listener = listenerOf(session)
        listener.onProcessEvent(AgentProcessCreationEvent(root))
        listener.onProcessEvent(AgentProcessCreationEvent(child))
        listener.onProcessEvent(
            llmRequest(root, "assess", "m").thinkingResponseEvent(ThinkingResponse("a", listOf(block("root"))), Duration.ZERO),
        )
        listener.onProcessEvent(
            llmRequest(child, "lab", "m").thinkingResponseEvent(ThinkingResponse("b", listOf(block("child"))), Duration.ZERO),
        )

        val node = nodeIn(session.decorate(completedTask()))!!
        assertEquals("EndocrinologyAgent", node.agent)
        assertEquals(listOf("assess", "lab"), node.steps.map { it.action })
    }

    @Test
    fun `plain responses and empty thinking add no step`() {
        val root = process("p1")
        val session = extension.activate(request)
        val listener = listenerOf(session)
        listener.onProcessEvent(AgentProcessCreationEvent(root))
        listener.onProcessEvent(llmRequest(root, "assess", "m").responseEvent("plain", Duration.ZERO))
        listener.onProcessEvent(
            llmRequest(root, "assess", "m").thinkingResponseEvent(ThinkingResponse("a", emptyList()), Duration.ZERO),
        )

        assertNull(nodeIn(session.decorate(completedTask())))
    }

    @Test
    fun `decorate puts the node in the result artifact metadata`() {
        val root = process("p1")
        val session = extension.activate(request)
        val listener = listenerOf(session)
        listener.onProcessEvent(AgentProcessCreationEvent(root))
        listener.onProcessEvent(
            llmRequest(root, "assess", "m").thinkingResponseEvent(ThinkingResponse("a", listOf(block("x"))), Duration.ZERO),
        )

        val original = completedTask()
        val artifact = session.decorate(original).artifacts.single()
        val node = nodeIn(session.decorate(original))!!
        assertEquals("ctx-1", node.contextId)
        assertEquals("task-1", node.taskId)
        assertEquals(listOf(REASONING_EXTENSION_URI), artifact.extensions())
        assertEquals(original.artifacts.single().parts(), artifact.parts())
    }

    @Test
    fun `decorate without reasoning leaves the task unchanged`() {
        val session = extension.activate(request)
        listenerOf(session).onProcessEvent(AgentProcessCreationEvent(process("p1")))
        val task = completedTask()
        assertSame(task, session.decorate(task))
    }

    @Test
    fun `close removes the request's processes from the registry`() {
        val root = process("p1")
        val child = process("p1 >> c1", parentId = "p1")
        val session = extension.activate(request)
        val listener = listenerOf(session)
        listener.onProcessEvent(AgentProcessCreationEvent(root))
        listener.onProcessEvent(AgentProcessCreationEvent(child))

        session.close()

        assertNull(recordings.find(root))
        assertNull(recordings.find(child))
    }

    @Test
    fun `concurrent requests keep their reasoning apart`() {
        val p1 = process("p1", agentName = "EndocrinologyAgent")
        val p2 = process("p2", agentName = "NephrologyAgent")
        val first = extension.activate(request)
        val second = extension.activate(request)
        val l1 = listenerOf(first)
        val l2 = listenerOf(second)
        l1.onProcessEvent(AgentProcessCreationEvent(p1))
        l2.onProcessEvent(AgentProcessCreationEvent(p2))
        l2.onProcessEvent(
            llmRequest(p2, "kidney", "m").thinkingResponseEvent(ThinkingResponse("b", listOf(block("eGFR"))), Duration.ZERO),
        )
        l1.onProcessEvent(
            llmRequest(p1, "thyroid", "m").thinkingResponseEvent(ThinkingResponse("a", listOf(block("TSH"))), Duration.ZERO),
        )

        assertEquals(listOf("thyroid"), nodeIn(first.decorate(completedTask()))!!.steps.map { it.action })
        assertEquals(listOf("kidney"), nodeIn(second.decorate(completedTask()))!!.steps.map { it.action })
    }
}
