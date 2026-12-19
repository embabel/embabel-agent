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
package com.embabel.agent.spi.loop

import com.embabel.agent.api.dsl.agent
import com.embabel.agent.api.tool.TerminateAgentException
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.AgentProcess.Companion.withCurrent
import com.embabel.agent.core.AgentProcessStatusCode
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.core.support.InMemoryBlackboard
import com.embabel.agent.core.support.SimpleAgentProcess
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.api.tool.config.ToolLoopConfiguration.ParallelModeProperties
import com.embabel.agent.spi.loop.support.DefaultToolLoop
import com.embabel.agent.spi.loop.support.ParallelToolLoop
import com.embabel.agent.spi.support.ExecutorAsyncer
import com.embabel.agent.spi.support.DefaultPlannerFactory
import com.embabel.agent.test.integration.IntegrationTestUtils.dummyPlatformServices
import com.embabel.chat.AssistantMessageWithToolCalls
import com.embabel.chat.Message
import com.embabel.chat.ToolCall
import com.embabel.chat.UserMessage
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

data class KillTestReply(val text: String)

/**
 * [AgentProcess.kill] stops a running tool loop: no further model or tool call starts,
 * a blocked model call is interrupted, a running tool finishes, and the action ends with no result.
 */
class ToolLoopKillTest {

    private val objectMapper = jacksonObjectMapper()

    @AfterEach
    fun cleanup() {
        AgentProcess.remove()
    }

    private fun processRunning(chatTurn: () -> String): SimpleAgentProcess {
        val chatAgent = agent("KillTest", description = "Runs a tool loop in one action") {
            transformation<UserInput, KillTestReply>(name = "chat_turn") {
                KillTestReply(chatTurn())
            }
            goal(name = "reply", description = "Reply to the user", satisfiedBy = KillTestReply::class)
        }
        val blackboard = InMemoryBlackboard()
        blackboard += UserInput("hello")
        return SimpleAgentProcess(
            id = "kill-test",
            agent = chatAgent,
            processOptions = ProcessOptions(),
            blackboard = blackboard,
            platformServices = dummyPlatformServices(),
            plannerFactory = DefaultPlannerFactory,
            parentId = null,
        )
    }

    private fun runLoop(sender: LlmMessageSender, vararg tools: Tool): String =
        DefaultToolLoop(llmMessageSender = sender, objectMapper = objectMapper)
            .execute(
                initialMessages = listOf(UserMessage("hello")),
                initialTools = tools.toList(),
                outputParser = { it },
            ).result

    private fun twoToolCalls(): LlmMessageResponse = LlmMessageResponse(
        message = AssistantMessageWithToolCalls(
            content = " ",
            toolCalls = listOf(ToolCall("1", "first", "{}"), ToolCall("2", "second", "{}")),
        ),
        textContent = "",
    )

    @Nested
    inner class KillDuringLoop {

        @Test
        fun `kill during a tool loop starts no further tool or model call`() {
            val toolsCalled = CopyOnWriteArrayList<String>()
            val sender = MockLlmMessageSender(
                listOf(twoToolCalls(), MockLlmMessageSender.textResponse("never sent")),
            )
            lateinit var process: SimpleAgentProcess
            val first = MockTool("first", "Kills the process") {
                toolsCalled += "first"
                process.kill()
                Tool.Result.text("done")
            }
            val second = MockTool("second", "Must not run") {
                toolsCalled += "second"
                Tool.Result.text("done")
            }
            process = processRunning { runLoop(sender, first, second) }

            process.run()

            assertEquals(listOf("first"), toolsCalled)
            assertEquals(1, sender.historiesSent.size, "No model call may start after the kill")
            assertEquals(AgentProcessStatusCode.KILLED, process.status)
            assertNull(process.lastResult() as? KillTestReply, "A killed action produces no result")
        }

        @Test
        fun `a tool already running when the process is killed finishes`() {
            val toolFinished = AtomicBoolean(false)
            val sender = MockLlmMessageSender(
                listOf(
                    MockLlmMessageSender.toolCallResponse("1", "slow", "{}"),
                    MockLlmMessageSender.textResponse("never sent"),
                ),
            )
            lateinit var process: SimpleAgentProcess
            val slow = MockTool("slow", "Has side effects") {
                process.kill()
                // Throws if kill interrupted this tool
                Thread.sleep(50)
                toolFinished.set(true)
                Tool.Result.text("done")
            }
            process = processRunning { runLoop(sender, slow) }

            process.run()

            assertTrue(toolFinished.get())
            assertEquals(1, sender.historiesSent.size)
            assertEquals(AgentProcessStatusCode.KILLED, process.status)
        }

        @Test
        fun `a blocked model call is interrupted`() {
            val callStarted = CountDownLatch(1)
            val callInterrupted = AtomicBoolean(false)
            val blockingSender = object : LlmMessageSender {
                override fun call(messages: List<Message>, tools: List<Tool>): LlmMessageResponse {
                    callStarted.countDown()
                    try {
                        Thread.sleep(60_000)
                    } catch (e: InterruptedException) {
                        callInterrupted.set(true)
                        // As an HTTP client does: the interrupt surfaces as an I/O failure
                        throw IllegalStateException("Request was interrupted", e)
                    }
                    return MockLlmMessageSender.textResponse("too late")
                }
            }
            val process = processRunning { runLoop(blockingSender) }
            val runFailure = AtomicReference<Throwable?>()

            val runner = thread { runCatching { process.run() }.onFailure { runFailure.set(it) } }
            assertTrue(callStarted.await(10, TimeUnit.SECONDS))
            process.kill()
            runner.join(10_000)

            assertFalse(runner.isAlive, "The model call should have been interrupted")
            assertNull(runFailure.get())
            assertTrue(callInterrupted.get())
            assertEquals(AgentProcessStatusCode.KILLED, process.status)
            assertNull(process.lastResult() as? KillTestReply)
        }

        @Test
        fun `a parallel tool loop starts none of the tools from a model call that returns after a kill`() {
            val toolsCalled = CopyOnWriteArrayList<String>()
            lateinit var process: SimpleAgentProcess
            // As a client that ignores the interrupt: the call returns normally after the kill
            val sender = object : LlmMessageSender {
                override fun call(messages: List<Message>, tools: List<Tool>): LlmMessageResponse {
                    process.kill()
                    return twoToolCalls()
                }
            }
            val first = MockTool("first", "Must not run") {
                toolsCalled += "first"
                Tool.Result.text("done")
            }
            val second = MockTool("second", "Must not run") {
                toolsCalled += "second"
                Tool.Result.text("done")
            }
            val executor = Executors.newFixedThreadPool(2)
            try {
                process = processRunning {
                    ParallelToolLoop(
                        llmMessageSender = sender,
                        objectMapper = objectMapper,
                        injectionStrategy = ToolInjectionStrategy.NONE,
                        maxIterations = 5,
                        toolDecorator = null,
                        asyncer = ExecutorAsyncer(executor),
                        parallelConfig = ParallelModeProperties(),
                    ).execute(listOf(UserMessage("hello")), listOf(first, second)) { it }.result
                }

                process.run()
            } finally {
                executor.shutdownNow()
            }

            assertEquals(emptyList(), toolsCalled)
            assertEquals(AgentProcessStatusCode.KILLED, process.status)
            assertNull(process.lastResult() as? KillTestReply)
        }
    }

    @Nested
    inner class KillBeforeLoop {

        @Test
        fun `kill before the loop starts runs nothing`() {
            val toolCalled = AtomicBoolean(false)
            val sender = MockLlmMessageSender(listOf(MockLlmMessageSender.toolCallResponse("1", "tool", "{}")))
            val tool = MockTool("tool", "Must not run") {
                toolCalled.set(true)
                Tool.Result.text("done")
            }
            val process = processRunning { error("not run") }
            process.kill()

            assertThrows<TerminateAgentException> {
                process.withCurrent { runLoop(sender, tool) }
            }
            assertEquals(0, sender.historiesSent.size)
            assertFalse(toolCalled.get())
        }
    }

    @Nested
    inner class InterruptibleByKill {

        @AfterEach
        fun clearInterrupt() {
            Thread.interrupted()
        }

        @Test
        fun `a failure without a kill is not reported as a kill`() {
            val process = processRunning { error("not run") }

            assertThrows<IllegalStateException> {
                process.interruptibleByKill { throw IllegalStateException("Request timed out") }
            }
        }

        @Test
        fun `a failure after a kill is kept as suppressed on the kill`() {
            val process = processRunning { error("not run") }
            val failure = IllegalStateException("Request was interrupted")

            val thrown = assertThrows<TerminateAgentException> {
                process.interruptibleByKill { process.kill(); throw failure }
            }
            assertTrue(thrown.suppressed.contains(failure))
        }

        @Test
        fun `an interrupt from elsewhere is kept`() {
            val process = processRunning { error("not run") }
            Thread.currentThread().interrupt()

            assertEquals("done", process.interruptibleByKill { "done" })
            assertTrue(Thread.currentThread().isInterrupted)
        }

        @Test
        fun `the interrupt from a kill does not outlive the call`() {
            val process = processRunning { error("not run") }

            // The kill lands after the call has finished its work but before it returns
            assertEquals("done", process.interruptibleByKill { process.kill(); "done" })
            assertFalse(Thread.currentThread().isInterrupted)
        }
    }

    @Nested
    inner class NoKill {

        @Test
        fun `a tool loop that is not killed runs to completion`() {
            val toolsCalled = CopyOnWriteArrayList<String>()
            val sender = MockLlmMessageSender(listOf(twoToolCalls(), MockLlmMessageSender.textResponse("all done")))
            val first = MockTool("first", "First") {
                toolsCalled += "first"
                Tool.Result.text("done")
            }
            val second = MockTool("second", "Second") {
                toolsCalled += "second"
                Tool.Result.text("done")
            }
            val process = processRunning { runLoop(sender, first, second) }

            process.run()

            assertEquals(listOf("first", "second"), toolsCalled)
            assertEquals(AgentProcessStatusCode.COMPLETED, process.status)
            assertEquals(KillTestReply("all done"), process.lastResult())
        }
    }
}
