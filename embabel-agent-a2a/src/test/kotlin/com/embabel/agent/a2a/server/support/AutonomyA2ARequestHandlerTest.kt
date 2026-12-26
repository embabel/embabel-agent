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

import com.embabel.agent.a2a.extension.reasoning.REASONING_EXTENSION_URI
import com.embabel.agent.a2a.extension.reasoning.ReasoningExtension
import com.embabel.agent.a2a.server.spi.A2AExtensionRequest
import com.embabel.agent.a2a.server.spi.A2AServerExtension
import com.embabel.agent.api.common.autonomy.AgentProcessExecution
import com.embabel.agent.api.common.autonomy.Autonomy
import com.embabel.agent.api.event.AgentProcessCreationEvent
import com.embabel.agent.api.event.AgenticEventListener
import com.embabel.agent.api.event.LlmRequestEvent
import com.embabel.agent.core.Action
import com.embabel.agent.core.Agent
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.ProcessOptions
import com.embabel.common.ai.model.LlmMetadata
import com.embabel.common.core.thinking.ThinkingBlock
import com.embabel.common.core.thinking.ThinkingResponse
import com.embabel.common.core.thinking.ThinkingTagType
import com.embabel.common.util.EmbabelObjectMapperHolder
import io.a2a.spec.CancelTaskRequest
import io.a2a.spec.DataPart
import io.a2a.spec.GetTaskRequest
import io.a2a.spec.InternalError
import io.a2a.spec.Artifact
import io.a2a.spec.Message
import io.a2a.spec.MessageSendParams
import io.a2a.spec.SendMessageRequest
import io.a2a.spec.SendStreamingMessageRequest
import io.a2a.spec.Task
import io.a2a.spec.TaskIdParams
import io.a2a.spec.TaskNotCancelableError
import io.a2a.spec.TaskNotFoundError
import io.a2a.spec.TaskQueryParams
import io.a2a.spec.TaskResubscriptionRequest
import io.a2a.spec.TaskState
import io.a2a.spec.TaskStatusUpdateEvent
import io.a2a.spec.TextPart
import io.a2a.spec.UnsupportedOperationError
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationHandler
import io.micrometer.observation.ObservationRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import tools.jackson.databind.PropertyNamingStrategies
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.kotlinModule

class AutonomyA2ARequestHandlerTest {

    private val autonomy = mockk<Autonomy>(relaxed = true)
    private val taskStateManager = TaskStateManager()
    private val handler = handlerWith(taskStateManager)

    private fun handlerWith(
        taskStateManager: TaskStateManager,
        objectMapperHolder: EmbabelObjectMapperHolder = EmbabelObjectMapperHolder.createDefault(),
        observationRegistry: ObservationRegistry = ObservationRegistry.NOOP,
    ) = AutonomyA2ARequestHandler(
        autonomy = autonomy,
        agenticEventListener = mockk<AgenticEventListener>(relaxed = true),
        streamingHandler = A2AStreamingHandler(objectMapperHolder, taskStateManager),
        taskStateManager = taskStateManager,
        observationRegistry = observationRegistry,
        objectMapperHolder = objectMapperHolder,
    )

    @Nested
    inner class MessageSend {

        @Test
        fun `writes the result artifact with the platform object mapper`() {
            val platformMapper = JsonMapper.builder()
                .addModule(kotlinModule())
                .propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .build()
            val handler = handlerWith(taskStateManager, EmbabelObjectMapperHolder(platformMapper))
            every { autonomy.chooseAndRunAgent(any(), any()) } returns execution(Refund(orderId = "o-1"))

            val task = handler.handleJsonRpc(sendMessage("task-mapper", "hello")).result as Task

            val data = (task.artifacts.single().parts.single() as DataPart).data
            assertEquals(mapOf("order_id" to "o-1"), data["output"])
        }

        @Test
        fun `send and get preserve application JSON in the task artifact`() {
            val mapper = EmbabelObjectMapperHolder.createDefault().get()
            val output = mapper.readTree("""{"amount":120,"labels":["refund",null]}""")
            every { autonomy.chooseAndRunAgent(any(), any()) } returns execution(output)

            val sent = handler.handleJsonRpc(sendMessage("task-json", "hello"))
            val fetched = handler.handleJsonRpc(GetTaskRequest("req-2", TaskQueryParams("task-json")))

            for (response in listOf(sent, fetched)) {
                val wireJson = io.a2a.util.Utils.OBJECT_MAPPER.writeValueAsString(response)
                assertEquals(output, mapper.readTree(wireJson).at("/result/artifacts/0/parts/0/data/output"))
            }
        }

        @Test
        fun `uses every text part of a multi-part message as the intent`() {
            val intent = slot<String>()
            every { autonomy.chooseAndRunAgent(capture(intent), any()) } returns execution("done")

            val response = handler.handleJsonRpc(sendMessage("task-1", "first", "second"))

            assertNull(response.error)
            assertEquals("first\nsecond", intent.captured)
        }

        @Test
        fun `accepts a message without text parts`() {
            every { autonomy.chooseAndRunAgent(any(), any()) } returns execution("done")

            val message = Message.Builder()
                .messageId("msg-1")
                .role(Message.Role.USER)
                .parts(listOf(DataPart(mapOf("city" to "Sydney"))))
                .build()

            val response = handler.handleJsonRpc(SendMessageRequest("req-1", MessageSendParams(message, null, null)))

            assertNull(response.error)
        }

        @Test
        fun `returns internal error with the request id when the agent fails`() {
            every { autonomy.chooseAndRunAgent(any(), any()) } throws boom()

            val response = handler.handleJsonRpc(sendMessage("task-1", "hello"))

            assertInstanceOf(InternalError::class.java, response.error)
            assertEquals("req-1", response.id)
        }

        @Test
        fun `returns internal error and fails the task when the agent throws an Error`() {
            every { autonomy.chooseAndRunAgent(any(), any()) } throws notYet()

            val response = handler.handleJsonRpc(sendMessage("task-1", "hello"))

            assertInstanceOf(InternalError::class.java, response.error)
            assertEquals("req-1", response.id)
            val task = handler.handleJsonRpc(GetTaskRequest("req-2", TaskQueryParams("task-1"))).result as Task
            assertEquals(TaskState.FAILED, task.status.state)
        }

        @Test
        fun `completed task can be read back with tasks get`() {
            every { autonomy.chooseAndRunAgent(any(), any()) } returns execution("done")
            handler.handleJsonRpc(sendMessage("task-1", "hello"))

            val response = handler.handleJsonRpc(GetTaskRequest("req-2", TaskQueryParams("task-1")))

            val task = response.result as Task
            assertEquals("task-1", task.id)
            assertEquals(TaskState.COMPLETED, task.status.state)
            assertEquals(1, task.artifacts.size)
        }

        @Test
        fun `failed task can be read back with tasks get`() {
            every { autonomy.chooseAndRunAgent(any(), any()) } throws boom()
            handler.handleJsonRpc(sendMessage("task-1", "hello"))

            val response = handler.handleJsonRpc(GetTaskRequest("req-2", TaskQueryParams("task-1")))

            assertEquals(TaskState.FAILED, (response.result as Task).status.state)
        }

        @Test
        fun `task fails when the launch fails before the agent runs`() {
            // Starting the request's observation throws: the launch fails after the task is registered as running
            val failingHandler = handlerWith(taskStateManager, observationRegistry = observationThatFailsToStart())

            val response = failingHandler.handleJsonRpc(sendMessage("task-1", "hello"))

            assertInstanceOf(InternalError::class.java, response.error)
            assertEquals("req-1", response.id)
            // The task does not stay working, which would refuse every later message as already running
            assertFalse(taskStateManager.isTaskActive("task-1"))
            verify(exactly = 0) { autonomy.chooseAndRunAgent(any(), any()) }
        }

        @Test
        fun `a message sent to a running task is rejected and the task keeps running`() {
            blockAgent()
            val first = CompletableFuture.supplyAsync({ handler.handleJsonRpc(sendMessage("task-1", "hello")) }, virtualThreads)
            assertTrue(agentStarted.await(5, TimeUnit.SECONDS))

            try {
                // On its own thread: a second agent run would block until the first agent is released
                val second = CompletableFuture
                    .supplyAsync({ handler.handleJsonRpc(SendMessageRequest("req-2", params("task-1", "again"))) }, virtualThreads)
                    .get(5, TimeUnit.SECONDS)

                // The client learns that its message was not delivered, and the running task is left untouched
                assertInstanceOf(UnsupportedOperationError::class.java, second.error)
                assertEquals("req-2", second.id)
                assertTrue(taskStateManager.isTaskActive("task-1"))
            } finally {
                finishAgent.countDown()
            }

            val task = first.get(5, TimeUnit.SECONDS).result as Task
            assertEquals(TaskState.COMPLETED, task.status.state)
            verify(exactly = 1) { autonomy.chooseAndRunAgent(any(), any()) }
        }
    }

    @Nested
    inner class MessageSendResubscribe {

        @Test
        fun `resubscriber receives the result of a running message send task`() {
            blockAgent()
            Thread.startVirtualThread { handler.handleJsonRpc(sendMessage("task-1", "hello")) }
            assertTrue(agentStarted.await(5, TimeUnit.SECONDS))
            val resubscriber = resubscribe(handler, "task-1")

            finishAgent.countDown()

            assertEquals(listOf("completed"), resubscriber.awaitClosed().states())
        }

        @Test
        fun `resubscriber receives the failure of a running message send task`() {
            blockAgent { throw boom() }
            Thread.startVirtualThread { handler.handleJsonRpc(sendMessage("task-1", "hello")) }
            assertTrue(agentStarted.await(5, TimeUnit.SECONDS))
            val resubscriber = resubscribe(handler, "task-1")

            finishAgent.countDown()

            assertEquals(listOf("failed"), resubscriber.awaitClosed().states())
        }

        @Test
        fun `resubscriber receives the failure when the agent throws an Error`() {
            blockAgent { throw notYet() }
            Thread.startVirtualThread { runCatching { handler.handleJsonRpc(sendMessage("task-1", "hello")) } }
            assertTrue(agentStarted.await(5, TimeUnit.SECONDS))
            val resubscriber = resubscribe(handler, "task-1")

            finishAgent.countDown()

            assertEquals(listOf("failed"), resubscriber.awaitClosed().states())
        }
    }

    @Nested
    inner class ExtensionSessions {

        private val log = mutableListOf<String>()

        /** Marks what it touched, and logs each hook call in order. */
        private inner class RecordingSession(private val name: String) : A2AServerExtension.Session {
            val listener = mockk<AgenticEventListener>(relaxed = true)
            var closed = 0

            override fun processOptions(options: ProcessOptions): ProcessOptions {
                log += "$name.processOptions"
                return options.withListener(listener)
            }

            override fun decorate(task: Task): Task {
                log += "$name.decorate"
                return Task.Builder(task).metadata((task.metadata ?: emptyMap()) + (name to true)).build()
            }

            override fun close() {
                log += "$name.close"
                closed++
            }
        }

        @Test
        fun `agent runs with the process options the session returns`() {
            val session = RecordingSession("a")
            val options = slot<ProcessOptions>()
            every { autonomy.chooseAndRunAgent(any(), capture(options)) } returns execution("done")

            handler.handleJsonRpc(sendMessage("task-ext-1", "hello"), listOf(session))

            assertTrue(session.listener in options.captured.listeners)
        }

        @Test
        fun `response carries the task the session decorated`() {
            every { autonomy.chooseAndRunAgent(any(), any()) } returns execution("done")

            val response = handler.handleJsonRpc(sendMessage("task-ext-2", "hello"), listOf(RecordingSession("a")))

            assertEquals(true, (response.result as Task).metadata["a"])
        }

        @Test
        fun `tasks get returns the task without extension data`() {
            every { autonomy.chooseAndRunAgent(any(), any()) } returns execution("done")
            handler.handleJsonRpc(sendMessage("task-ext-3", "hello"), listOf(RecordingSession("a")))

            // A later request did not ask for the extension, so it must not see the extension's data
            val task = handler.handleJsonRpc(GetTaskRequest("req-2", TaskQueryParams("task-ext-3"))).result as Task

            assertNull(task.metadata?.get("a"))
            assertEquals(TaskState.COMPLETED, task.status.state)
        }

        @Test
        fun `session is closed after the agent succeeds`() {
            val session = RecordingSession("a")
            every { autonomy.chooseAndRunAgent(any(), any()) } returns execution("done")

            handler.handleJsonRpc(sendMessage("task-ext-4", "hello"), listOf(session))

            assertEquals(1, session.closed)
        }

        @Test
        fun `session is closed after the agent fails`() {
            val session = RecordingSession("a")
            every { autonomy.chooseAndRunAgent(any(), any()) } throws boom()

            val response = handler.handleJsonRpc(sendMessage("task-ext-5", "hello"), listOf(session))

            assertInstanceOf(InternalError::class.java, response.error)
            assertEquals(1, session.closed)
        }

        @Test
        fun `sessions apply in registration order and close in reverse`() {
            val a = RecordingSession("a")
            val b = RecordingSession("b")
            val options = slot<ProcessOptions>()
            every { autonomy.chooseAndRunAgent(any(), capture(options)) } returns execution("done")

            handler.handleJsonRpc(sendMessage("task-ext-6", "hello"), listOf(a, b))

            assertEquals(listOf(a.listener, b.listener), options.captured.listeners.takeLast(2))
            assertEquals(
                listOf("a.processOptions", "b.processOptions", "a.decorate", "b.decorate", "b.close", "a.close"),
                log,
            )
        }
    }

    @Nested
    inner class TasksGet {

        @Test
        fun `returns task not found for unknown task`() {
            val response = handler.handleJsonRpc(GetTaskRequest("req-1", TaskQueryParams("unknown")))

            assertInstanceOf(TaskNotFoundError::class.java, response.error)
            assertEquals("req-1", response.id)
        }
    }

    @Nested
    inner class TasksCancel {

        @Test
        fun `returns task not cancelable for known task`() {
            every { autonomy.chooseAndRunAgent(any(), any()) } returns execution("done")
            handler.handleJsonRpc(sendMessage("task-1", "hello"))

            val response = handler.handleJsonRpc(CancelTaskRequest("req-2", TaskIdParams("task-1")))

            assertInstanceOf(TaskNotCancelableError::class.java, response.error)
            assertEquals("req-2", response.id)
        }

        @Test
        fun `returns task not found for unknown task`() {
            val response = handler.handleJsonRpc(CancelTaskRequest("req-1", TaskIdParams("unknown")))

            assertInstanceOf(TaskNotFoundError::class.java, response.error)
        }
    }

    @Nested
    inner class StreamExtensionSessions {

        /** Marks the result artifact, and counts how often it was closed. */
        private inner class MarkingSession : A2AServerExtension.Session {
            val listener = mockk<AgenticEventListener>(relaxed = true)

            @Volatile
            var closed = 0

            override fun processOptions(options: ProcessOptions): ProcessOptions = options.withListener(listener)

            override fun decorate(task: Task): Task = Task.Builder(task)
                .artifacts(task.artifacts.map { Artifact.Builder(it).metadata((it.metadata ?: emptyMap()) + ("marked" to true)).build() })
                .build()

            override fun close() {
                closed++
            }
        }

        private fun stream(taskId: String, sessions: List<A2AServerExtension.Session>, handler: AutonomyA2ARequestHandler = this@AutonomyA2ARequestHandlerTest.handler) =
            SseCapture(handler.handleJsonRpcStream(SendStreamingMessageRequest("req-1", params(taskId, "hello")), "req-1", sessions))

        /** Sessions close on the agent's thread, after the final event has closed the stream. */
        private fun awaitClosed(session: MarkingSession) {
            val deadline = Instant.now().plus(Duration.ofSeconds(5))
            while (session.closed == 0) {
                check(Instant.now().isBefore(deadline)) { "Session was not closed" }
                Thread.sleep(10)
            }
        }

        private fun kinds(capture: SseCapture) = capture.events().map { it.path("result").path("kind").asString() }

        @Test
        fun `streamed agent runs with the process options the session returns`() {
            val session = MarkingSession()
            val options = slot<ProcessOptions>()
            every { autonomy.chooseAndRunAgent(any(), capture(options)) } returns execution("done")

            stream("task-sx-1", listOf(session)).awaitClosed()

            assertTrue(session.listener in options.captured.listeners)
        }

        @Test
        fun `stream sends the artifact the session decorated before the final status`() {
            every { autonomy.chooseAndRunAgent(any(), any()) } returns execution("done")

            val capture = stream("task-sx-2", listOf(MarkingSession())).awaitClosed()

            val events = capture.events()
            val artifactAt = events.indexOfFirst { it.path("result").path("kind").asString() == "artifact-update" }
            assertTrue(artifactAt >= 0, "No artifact-update event: ${kinds(capture)}")
            assertTrue(events[artifactAt].path("result").path("artifact").path("metadata").path("marked").asBoolean())
            assertEquals(events.lastIndex, artifactAt + 1, "The final status must follow the artifact: ${kinds(capture)}")
            assertEquals("completed", events.last().path("result").path("status").path("state").asString())
        }

        @Test
        fun `resubscribe does not replay extension data`() {
            every { autonomy.chooseAndRunAgent(any(), any()) } returns execution("done")
            stream("task-sx-8", listOf(MarkingSession())).awaitClosed()

            // The resubscriber did not ask for the extension, so it must not see the extension's data
            val replay = resubscribe(handler, "task-sx-8").awaitClosed()

            assertFalse("artifact-update" in kinds(replay), "Replayed: ${kinds(replay)}")
            assertEquals("completed", replay.states().last())
        }

        @Test
        fun `stream carries the reasoning the agent produced`() {
            val reasoning = ReasoningExtension()
            val session = reasoning.server.activate(A2AExtensionRequest(setOf(REASONING_EXTENSION_URI), params("task-sx-9", "hello")))
            val root = mockk<AgentProcess>(relaxed = true) {
                every { id } returns "p-sx-9"
                every { parentId } returns null
                every { agent } returns mockk<Agent> { every { name } returns "EndocrinologyAgent" }
            }
            // The agent run publishes its process creation and one call made with thinking to the
            // listeners in its process options, as the platform does
            every { autonomy.chooseAndRunAgent(any(), any()) } answers {
                val listeners = secondArg<ProcessOptions>().listeners
                val thinking = LlmRequestEvent(
                    agentProcess = root,
                    action = mockk<Action> { every { name } returns "assess" },
                    outputClass = String::class.java,
                    interaction = mockk(relaxed = true),
                    llmMetadata = mockk<LlmMetadata> { every { name } returns "m" },
                    messages = emptyList(),
                ).thinkingResponseEvent(
                    ThinkingResponse("done", listOf(ThinkingBlock("TSH is high", ThinkingTagType.TAG, "think"))),
                    Duration.ZERO,
                )
                listeners.forEach { it.onProcessEvent(AgentProcessCreationEvent(root)) }
                listeners.forEach { it.onProcessEvent(thinking) }
                execution("done")
            }

            val capture = stream("task-sx-9", listOf(session)).awaitClosed()

            val artifact = capture.events().single { it.path("result").path("kind").asString() == "artifact-update" }
                .path("result").path("artifact")
            val node = artifact.path("metadata").path(REASONING_EXTENSION_URI)
            assertEquals("EndocrinologyAgent", node.path("agent").asString())
            assertEquals("task-sx-9", node.path("taskId").asString())
            assertEquals("TSH is high", node.path("steps").path(0).path("blocks").path(0).path("content").asString())
        }

        @Test
        fun `stream without sessions sends no artifact`() {
            every { autonomy.chooseAndRunAgent(any(), any()) } returns execution("done")

            val capture = stream("task-sx-3", emptyList()).awaitClosed()

            assertEquals(listOf("status-update", "status-update", "status-update"), kinds(capture))
        }

        @Test
        fun `session is closed after the streamed agent succeeds`() {
            val session = MarkingSession()
            every { autonomy.chooseAndRunAgent(any(), any()) } returns execution("done")

            stream("task-sx-4", listOf(session)).awaitClosed()

            awaitClosed(session)
            assertEquals(1, session.closed)
        }

        @Test
        fun `session is closed after the streamed agent fails`() {
            val session = MarkingSession()
            every { autonomy.chooseAndRunAgent(any(), any()) } throws boom()

            assertEquals("failed", stream("task-sx-5", listOf(session)).awaitClosed().states().last())

            awaitClosed(session)
            assertEquals(1, session.closed)
        }

        @Test
        fun `session is closed when the task is already running`() {
            blockAgent()
            val first = stream("task-sx-6", emptyList())
            assertTrue(agentStarted.await(5, TimeUnit.SECONDS))
            val session = MarkingSession()

            stream("task-sx-6", listOf(session)).awaitClosed()

            assertEquals(1, session.closed)
            finishAgent.countDown()
            first.awaitClosed()
        }

        @Test
        fun `session is closed when the launch fails before the agent runs`() {
            val session = MarkingSession()
            val failingHandler = handlerWith(taskStateManager, observationRegistry = observationThatFailsToStart())

            assertEquals(listOf("failed"), stream("task-sx-7", listOf(session), failingHandler).awaitClosed().states())

            assertEquals(1, session.closed)
            verify(exactly = 0) { autonomy.chooseAndRunAgent(any(), any()) }
        }
    }

    @Nested
    inner class MessageStream {

        @Test
        fun `a message streamed to a running task is rejected and the task keeps running`() {
            blockAgent()
            val first = startStream(handler, "task-1")

            val second = SseCapture(handler.handleJsonRpcStream(SendStreamingMessageRequest("req-2", params("task-1", "again"))))

            // The client learns that its message was not delivered, rather than watching a task that never sees it
            val rejection = second.awaitClosed().events().single()
            assertEquals(-32004, rejection.path("error").path("code").asInt(), "Rejection: $rejection")
            assertEquals("req-2", rejection.path("id").asString())
            // The running task is left untouched
            assertTrue(taskStateManager.isTaskActive("task-1"))
            assertEquals(listOf(TaskState.WORKING, TaskState.WORKING), statusUpdates("task-1").map { it.status.state })

            finishAgent.countDown()

            assertEquals(listOf("working", "working", "completed"), first.awaitClosed().states())
            verify(exactly = 1) { autonomy.chooseAndRunAgent(any(), any()) }
        }

        @Test
        fun `task fails and its stream closes when the launch fails before the agent runs`() {
            // Starting the stream's observation throws: the launch fails after the task is registered as running
            val failingHandler = handlerWith(taskStateManager, observationRegistry = observationThatFailsToStart())

            val failed = SseCapture(failingHandler.handleJsonRpcStream(SendStreamingMessageRequest("req-1", params("task-1", "hello"))))

            // The task does not stay working, which would refuse every later message as already running:
            // it fails, and its stream closes
            assertEquals(listOf("failed"), failed.awaitClosed().states())
            assertFalse(taskStateManager.isTaskActive("task-1"))
            verify(exactly = 0) { autonomy.chooseAndRunAgent(any(), any()) }
        }

        @Test
        fun `error status update is final`() {
            every { autonomy.chooseAndRunAgent(any(), any()) } throws boom()

            handler.handleJsonRpcStream(SendStreamingMessageRequest("req-1", params("task-1", "hello")))

            val last = awaitStatusUpdates("task-1").last()
            assertEquals(TaskState.FAILED, last.status.state)
            assertTrue(last.isFinal)
        }

        @Test
        fun `task fails and every stream closes when the agent throws an Error`() {
            blockAgent { throw notYet() }
            val original = startStream(handler, "task-1")
            val resubscriber = resubscribe(handler, "task-1")

            finishAgent.countDown()

            assertEquals(listOf("working", "working", "failed"), resubscriber.awaitClosed().states())
            assertEquals(listOf("working", "working", "failed"), original.awaitClosed().states())
        }

        @Test
        fun `processing update is sent before the agent runs`() {
            var updatesBeforeAgentRun = emptyList<String>()
            every { autonomy.chooseAndRunAgent(any(), any()) } answers {
                updatesBeforeAgentRun = statusUpdates("task-1").map { (it.status.message.parts.single() as TextPart).text }
                execution("done")
            }

            handler.handleJsonRpcStream(SendStreamingMessageRequest("req-1", params("task-1", "hello")))
            awaitStatusUpdates("task-1")

            assertEquals(listOf("Task started...", "Processing task..."), updatesBeforeAgentRun)
        }

        @Test
        fun `uses every text part of a multi-part message as the intent`() {
            val intent = slot<String>()
            every { autonomy.chooseAndRunAgent(capture(intent), any()) } returns execution("done")

            handler.handleJsonRpcStream(SendStreamingMessageRequest("req-1", params("task-1", "first", "second")))
            awaitStatusUpdates("task-1")

            assertEquals("first\nsecond", intent.captured)
        }

        @Test
        fun `resubscriber receives the final event when the agent finishes`() {
            blockAgent()
            val original = startStream(handler, "task-1")
            val resubscriber = resubscribe(handler, "task-1")

            finishAgent.countDown()

            assertEquals(listOf("working", "working", "completed"), resubscriber.awaitClosed().states())
            assertEquals(listOf("working", "working", "completed"), original.awaitClosed().states())
        }

        @Test
        fun `resubscriber receives the final event when the agent finishes during the replay`() {
            val spiedTaskStateManager = spyk(TaskStateManager())
            val racingHandler = handlerWith(spiedTaskStateManager)
            blockAgent()
            startStream(racingHandler, "task-1")
            val firstCheck = AtomicBoolean(true)
            every { spiedTaskStateManager.isTaskActive("task-1") } answers {
                if (firstCheck.getAndSet(false)) {
                    finishAgent.countDown()
                    awaitFinalState(spiedTaskStateManager, "task-1", Duration.ofMillis(200))
                }
                callOriginal()
            }

            val resubscriber = resubscribe(racingHandler, "task-1")

            assertEquals(listOf("working", "working", "completed"), resubscriber.awaitClosed().states())
        }

        @Test
        fun `task completes and can be replayed when the client disconnects before the agent finishes`() {
            blockAgent()
            startStream(handler, "task-1").disconnect()

            finishAgent.countDown()

            assertEquals(TaskState.COMPLETED, awaitStatusUpdates("task-1").last().status.state)
            assertNotNull(taskStateManager.getTaskInfo("task-1")!!.completedAt)
            assertEquals(listOf("working", "working", "completed"), resubscribe(handler, "task-1").awaitClosed().states())
        }

        @Test
        fun `replaying a finished task repeatedly leaves its history and retention unchanged`() {
            every { autonomy.chooseAndRunAgent(any(), any()) } returns execution("done")
            handler.handleJsonRpcStream(SendStreamingMessageRequest("req-1", params("task-1", "hello")))
            val events = awaitStatusUpdates("task-1")
            val completedAt = taskStateManager.getTaskInfo("task-1")!!.completedAt

            repeat(2) {
                assertEquals(listOf("working", "working", "completed"), resubscribe(handler, "task-1").awaitClosed().states())
            }

            assertEquals(events, statusUpdates("task-1"))
            assertEquals(completedAt, taskStateManager.getTaskInfo("task-1")!!.completedAt)
        }

        @Test
        fun `concurrent streams with the same request id each receive only their own task`() {
            blockAgent()
            val first = SseCapture(handler.handleJsonRpcStream(SendStreamingMessageRequest("req-1", params("task-1", "hello"))))
            val second = SseCapture(handler.handleJsonRpcStream(SendStreamingMessageRequest("req-1", params("task-2", "hello"))))

            finishAgent.countDown()

            assertEquals(setOf("task-1"), taskIdsOf(first.awaitClosed()))
            assertEquals(setOf("task-2"), taskIdsOf(second.awaitClosed()))
            assertEquals(listOf("working", "working", "completed"), first.states())
            assertEquals(listOf("working", "working", "completed"), second.states())
        }

        @Test
        fun `resubscribing with the request id of the original stream keeps both streams`() {
            blockAgent()
            val original = startStream(handler, "task-1")
            val resubscriber = SseCapture(handler.handleJsonRpcStream(TaskResubscriptionRequest("req-1", TaskIdParams("task-1"))))

            finishAgent.countDown()

            assertEquals(listOf("working", "working", "completed"), resubscriber.awaitClosed().states())
            assertEquals(listOf("working", "working", "completed"), original.awaitClosed().states())
        }

        @Test
        fun `stream events answer with the request id as sent`() {
            every { autonomy.chooseAndRunAgent(any(), any()) } returns execution("done")

            val stream = SseCapture(handler.handleJsonRpcStream(SendStreamingMessageRequest(7, params("task-1", "hello"))))
            val resubscriber = SseCapture(handler.handleJsonRpcStream(TaskResubscriptionRequest(8, TaskIdParams("task-1"))))

            val streamIds = stream.awaitClosed().events().map { it.path("id") }
            assertTrue(streamIds.all { it.isNumber && it.asInt() == 7 }, "Stream ids: $streamIds")
            val resubscriberIds = resubscriber.awaitClosed().events().map { it.path("id") }
            assertTrue(resubscriberIds.all { it.isNumber && it.asInt() == 8 }, "Resubscriber ids: $resubscriberIds")
        }

        private fun taskIdsOf(capture: SseCapture): Set<String> =
            capture.events().map { it.path("result").path("taskId").asString() }.toSet()

        private fun startStream(handler: AutonomyA2ARequestHandler, taskId: String): SseCapture {
            val capture = SseCapture(
                handler.handleJsonRpcStream(SendStreamingMessageRequest("req-1", params(taskId, "hello")))
            )
            assertTrue(agentStarted.await(5, TimeUnit.SECONDS))
            return capture
        }

        private fun awaitFinalState(taskStateManager: TaskStateManager, taskId: String, timeout: Duration) {
            val deadline = Instant.now().plus(timeout)
            while (taskStateManager.getTaskInfo(taskId)?.currentState?.isFinal != true && Instant.now().isBefore(deadline)) {
                Thread.sleep(10)
            }
        }

        private fun statusUpdates(taskId: String): List<TaskStatusUpdateEvent> =
            taskStateManager.getTaskEvents(taskId).filterIsInstance<TaskStatusUpdateEvent>()

        private fun awaitStatusUpdates(taskId: String): List<TaskStatusUpdateEvent> {
            val deadline = Instant.now().plus(Duration.ofSeconds(10))
            while (taskStateManager.getTaskInfo(taskId)?.currentState?.isFinal != true) {
                check(Instant.now().isBefore(deadline)) { "Task $taskId did not finish" }
                Thread.sleep(10)
            }
            return statusUpdates(taskId)
        }
    }

    private val agentStarted = CountDownLatch(1)
    private val virtualThreads = Executors.newVirtualThreadPerTaskExecutor()
    private val finishAgent = CountDownLatch(1)

    private fun blockAgent(result: () -> AgentProcessExecution = { execution("done") }) {
        every { autonomy.chooseAndRunAgent(any(), any()) } answers {
            agentStarted.countDown()
            check(finishAgent.await(10, TimeUnit.SECONDS)) { "Agent was not released" }
            result()
        }
    }

    private fun resubscribe(handler: AutonomyA2ARequestHandler, taskId: String) =
        SseCapture(handler.handleJsonRpcStream(TaskResubscriptionRequest("req-2", TaskIdParams(taskId))))

    /** An observation registry whose observations throw when they start, failing the launch of a task. */
    private fun observationThatFailsToStart() = ObservationRegistry.create().apply {
        observationConfig().observationHandler(object : ObservationHandler<Observation.Context> {
            override fun supportsContext(context: Observation.Context) = true
            override fun onStart(context: Observation.Context) {
                throw IllegalStateException("observation failed").apply { stackTrace = emptyArray() }
            }
        })
    }

    /** A deliberate agent failure, without stack frames: the handler's ERROR log stays one line. */
    private fun boom() = IllegalStateException("boom").apply { stackTrace = emptyArray() }

    /** A deliberate agent Error, without stack frames, like [boom]. */
    private fun notYet() = NotImplementedError("not yet").apply { stackTrace = emptyArray() }

    private fun execution(output: Any): AgentProcessExecution =
        mockk<AgentProcessExecution> { every { this@mockk.output } returns output }

    private fun sendMessage(taskId: String, vararg texts: String) = SendMessageRequest("req-1", params(taskId, *texts))

    private fun params(taskId: String, vararg texts: String) = MessageSendParams(
        Message.Builder()
            .messageId("msg-1")
            .role(Message.Role.USER)
            .parts(texts.map { TextPart(it) })
            .taskId(taskId)
            .contextId("ctx-1")
            .build(),
        null,
        null,
    )
}

private data class Refund(val orderId: String)
