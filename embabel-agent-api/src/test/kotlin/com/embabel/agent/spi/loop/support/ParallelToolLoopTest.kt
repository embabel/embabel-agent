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
package com.embabel.agent.spi.loop.support

import com.embabel.agent.api.common.TerminationScope
import com.embabel.agent.api.common.TerminationSignal
import com.embabel.agent.api.tool.TerminateActionException
import com.embabel.agent.api.tool.TerminateAgentException
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.callback.AfterIterationContext
import com.embabel.agent.api.tool.callback.ToolLoopInspector
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.support.AbstractAgentProcess
import io.mockk.every
import io.mockk.mockk
import com.embabel.agent.api.tool.config.ToolLoopConfiguration.ParallelModeProperties
import com.embabel.agent.core.ReplanRequestedException
import com.embabel.agent.spi.loop.LlmMessageResponse
import com.embabel.agent.spi.loop.LlmMessageSender
import com.embabel.agent.spi.loop.MockLlmMessageSender
import com.embabel.agent.spi.loop.MockTool
import com.embabel.agent.spi.loop.AutoCorrectionPolicy
import com.embabel.agent.spi.loop.ImmediateThrowPolicy
import com.embabel.agent.spi.loop.ToolInjectionContext
import com.embabel.agent.spi.loop.ToolInjectionStrategy
import com.embabel.agent.spi.loop.ToolLoopResult
import com.embabel.agent.spi.loop.ToolNotFoundAction
import com.embabel.agent.spi.loop.ToolNotFoundException
import com.embabel.agent.spi.loop.ToolNotFoundPolicy
import com.embabel.chat.AssistantMessage
import com.embabel.chat.AssistantMessageWithToolCalls
import com.embabel.chat.Message
import com.embabel.chat.ToolCall
import com.embabel.chat.ToolResultMessage
import com.embabel.chat.UserMessage
import com.embabel.agent.spi.support.ExecutorAsyncer
import tools.jackson.module.kotlin.jacksonObjectMapper
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.AfterEach

/**
 * Unit tests for [ParallelToolLoop].
 */
class ParallelToolLoopTest {

    private val objectMapper = jacksonObjectMapper()
    private val executor = Executors.newFixedThreadPool(4)
    private val asyncer = ExecutorAsyncer(executor)
    private val parallelConfig = ParallelModeProperties(
        perToolTimeout = Duration.ofSeconds(5),
        batchTimeout = Duration.ofSeconds(10),
    )

    @AfterEach
    fun cleanup() {
        AgentProcess.remove()
    }

    /**
     * Sets up a mock AbstractAgentProcess with termination request support.
     */
    private fun setupMockAgentProcess(): AbstractAgentProcess {
        var terminationRequest: TerminationSignal? = null

        val mockProcess = mockk<AbstractAgentProcess>(relaxed = true)

        every { mockProcess.terminationRequest } answers { terminationRequest }
        every { mockProcess.terminateAgent(any()) } answers {
            terminationRequest = TerminationSignal(TerminationScope.AGENT, firstArg())
        }
        every { mockProcess.terminateAction(any()) } answers {
            terminationRequest = TerminationSignal(TerminationScope.ACTION, firstArg())
        }
        every { mockProcess.compareAndResetTerminationRequest(any()) } answers {
            val expected = firstArg<TerminationSignal>()
            if (terminationRequest == expected) {
                terminationRequest = null
                true
            } else {
                false
            }
        }

        AgentProcess.set(mockProcess)
        return mockProcess
    }

    @Nested
    inner class SingleToolDelegationTest {

        @Test
        fun `single tool call delegates to sequential execution`() {
            val toolCalled = AtomicInteger(0)

            val mockTool = MockTool(
                name = "single_tool",
                description = "A single tool",
                onCall = {
                    toolCalled.incrementAndGet()
                    Tool.Result.text("""{"status": "ok"}""")
                }
            )

            val mockCaller = MockLlmMessageSender(
                responses = listOf(
                    MockLlmMessageSender.toolCallResponse("call_1", "single_tool", "{}"),
                    MockLlmMessageSender.textResponse("Done!")
                )
            )

            val toolLoop = ParallelToolLoop(
                llmMessageSender = mockCaller,
                objectMapper = objectMapper,
                injectionStrategy = ToolInjectionStrategy.NONE,
                maxIterations = 20,
                toolDecorator = null,
                asyncer = asyncer,
                parallelConfig = parallelConfig,
            )

            val result = toolLoop.execute(
                initialMessages = listOf(UserMessage("Test")),
                initialTools = listOf(mockTool),
                outputParser = { it }
            )

            assertEquals("Done!", result.result)
            assertEquals(1, toolCalled.get())
        }
    }

    @Nested
    inner class ReturnDirectTest {

        private val toolCalls = listOf(ToolCall("1", "start_task", "{}"), ToolCall("2", "get_status", "{}"))
        private val messages = listOf(UserMessage("Start the task and check status"))

        @ParameterizedTest
        @ValueSource(booleans = [false, true])
        fun `returnDirect follows call order when tools finish in reverse order`(siblingReturnsDirectly: Boolean) {
            val completionOrder = mutableListOf<String>()
            val pending = ArrayDeque<Runnable>()
            val reverseOrderAsyncer = ExecutorAsyncer { task ->
                pending.addFirst(task)
                if (pending.size == toolCalls.size) {
                    // Run the second future to completion before running the first.
                    pending.removeFirst().run()
                    pending.removeFirst().run()
                }
            }
            val directTool = Tool.of(
                name = "start_task",
                description = "Start a background task",
                metadata = Tool.Metadata(returnDirect = true),
            ) {
                completionOrder.add("1")
                Tool.Result.text("Task started")
            }
            val siblingTool = Tool.of(
                name = "get_status",
                description = "Get the current status",
                metadata = Tool.Metadata(returnDirect = siblingReturnsDirectly),
            ) {
                completionOrder.add("2")
                Tool.Result.text("Ready")
            }
            val result = runBatch(listOf(directTool, siblingTool), reverseOrderAsyncer)

            assertEquals(listOf("2", "1"), completionOrder)
            assertEquals(if (siblingReturnsDirectly) "Ready" else "Task started", result.result)
            assertEquals(1, result.totalIterations)
            assertEquals(
                listOf("1", "2"),
                result.conversationHistory.filterIsInstance<ToolResultMessage>().map { it.toolCallId },
            )
        }

        @Test
        fun `parallel sibling exception is recorded while sequential loop propagates it`() {
            val tools = listOf(
                startTask(),
                Tool.of("get_status", "Get the current status") { error("status service down") },
            )
            val result = runBatch(tools)

            assertEquals("Task started", result.result)
            assertEquals(1, result.totalIterations)
            assertEquals(
                listOf("Task started", "Error: status service down"),
                result.conversationHistory.filterIsInstance<ToolResultMessage>().map { it.content },
            )

            val sequentialLoop = DefaultToolLoop(multiToolCallSender(toolCalls), objectMapper)
            val failure = assertThrows(IllegalStateException::class.java) {
                sequentialLoop.execute(messages, tools) { it }
            }
            assertEquals("status service down", failure.message)
        }

        @Test
        fun `returnDirect preserves a sibling timeout in history`() {
            val submissions = mutableListOf<Runnable>()
            val firstCallCompletes = ExecutorAsyncer { task ->
                // Complete the first call and leave the sibling queued for the timer.
                submissions.add(task)
                if (submissions.size == 1) {
                    task.run()
                }
            }
            val tools = listOf(
                startTask(),
                Tool.of("get_status", "Get the current status") { Tool.Result.text("Ready") },
            )
            val result = runBatch(
                tools,
                firstCallCompletes,
                ParallelModeProperties(perToolTimeout = Duration.ofMillis(100), batchTimeout = Duration.ofSeconds(5)),
            )

            assertEquals("Task started", result.result)
            assertEquals(1, result.totalIterations)
            assertEquals(
                listOf("Task started", "Error: Tool execution timed out"),
                result.conversationHistory.filterIsInstance<ToolResultMessage>().map { it.content },
            )
        }

        @Test
        fun `afterIteration is called when a returnDirect tool ends the parallel loop`() {
            val afterIterationCalls = mutableListOf<AfterIterationContext>()
            val inspector = object : ToolLoopInspector {
                override fun afterIteration(context: AfterIterationContext) {
                    afterIterationCalls.add(context)
                }
            }
            val result = ParallelToolLoop(
                llmMessageSender = multiToolCallSender(listOf(ToolCall("1", "start_task", "{}"))),
                objectMapper = objectMapper,
                injectionStrategy = ToolInjectionStrategy.NONE,
                maxIterations = 5,
                toolDecorator = null,
                asyncer = asyncer,
                parallelConfig = parallelConfig,
                toolLoopInspectors = listOf(inspector),
            ).execute(messages, listOf(startTask())) { it }

            assertEquals("Task started", result.result)
            // The iteration that ran the returnDirect tool completed, so inspectors should see it.
            assertEquals(1, afterIterationCalls.size)
            assertEquals(1, afterIterationCalls[0].iteration)
            assertEquals("start_task", afterIterationCalls[0].toolCallsInIteration.single().name)
        }

        private fun startTask(): Tool =
            Tool.of("start_task", "Start a background task", Tool.Metadata(returnDirect = true)) {
                Tool.Result.text("Task started")
            }

        private fun runBatch(
            tools: List<Tool>,
            batchAsyncer: ExecutorAsyncer = asyncer,
            config: ParallelModeProperties = parallelConfig,
        ): ToolLoopResult<String> = ParallelToolLoop(
            llmMessageSender = multiToolCallSender(toolCalls),
            objectMapper = objectMapper,
            injectionStrategy = ToolInjectionStrategy.NONE,
            maxIterations = 5,
            toolDecorator = null,
            asyncer = batchAsyncer,
            parallelConfig = config,
        ).execute(messages, tools) { it }
    }

    @Nested
    inner class ParallelExecutionTest {

        @Test
        fun `multiple tool calls execute in parallel`() {
            val executionThreads = ConcurrentHashMap<String, String>()
            val startLatch = CountDownLatch(1)
            val toolsStarted = CountDownLatch(3)

            val tool1 = MockTool(
                name = "tool_a",
                description = "Tool A",
                onCall = {
                    toolsStarted.countDown()
                    startLatch.await(5, TimeUnit.SECONDS)
                    executionThreads["tool_a"] = Thread.currentThread().name
                    Tool.Result.text("""{"tool": "a"}""")
                }
            )

            val tool2 = MockTool(
                name = "tool_b",
                description = "Tool B",
                onCall = {
                    toolsStarted.countDown()
                    startLatch.await(5, TimeUnit.SECONDS)
                    executionThreads["tool_b"] = Thread.currentThread().name
                    Tool.Result.text("""{"tool": "b"}""")
                }
            )

            val tool3 = MockTool(
                name = "tool_c",
                description = "Tool C",
                onCall = {
                    toolsStarted.countDown()
                    startLatch.await(5, TimeUnit.SECONDS)
                    executionThreads["tool_c"] = Thread.currentThread().name
                    Tool.Result.text("""{"tool": "c"}""")
                }
            )

            val mockCaller = multiToolCallSender(
                listOf(
                    ToolCall("1", "tool_a", "{}"),
                    ToolCall("2", "tool_b", "{}"),
                    ToolCall("3", "tool_c", "{}"),
                )
            )

            val toolLoop = ParallelToolLoop(
                llmMessageSender = mockCaller,
                objectMapper = objectMapper,
                injectionStrategy = ToolInjectionStrategy.NONE,
                maxIterations = 20,
                toolDecorator = null,
                asyncer = asyncer,
                parallelConfig = parallelConfig,
            )

            // Start test in separate thread so we can release the latch
            val resultFuture = Executors.newSingleThreadExecutor().submit<String> {
                val result = toolLoop.execute(
                    initialMessages = listOf(UserMessage("Run all")),
                    initialTools = listOf(tool1, tool2, tool3),
                    outputParser = { it }
                )
                result.result
            }

            // Wait for all tools to start (proves they're running in parallel)
            assertTrue(toolsStarted.await(5, TimeUnit.SECONDS), "All tools should start concurrently")

            // Release all tools to complete
            startLatch.countDown()

            val result = resultFuture.get(10, TimeUnit.SECONDS)
            assertEquals("All done", result)
            assertEquals(3, executionThreads.size)
        }

        @Test
        fun `results are added to history in original order`() {
            val completionOrder = mutableListOf<String>()

            // Tool B completes first, Tool A completes last
            val toolA = MockTool(
                name = "tool_a",
                description = "Tool A (slow)",
                onCall = {
                    Thread.sleep(100)
                    synchronized(completionOrder) { completionOrder.add("a") }
                    Tool.Result.text("""{"tool": "a"}""")
                }
            )

            val toolB = MockTool(
                name = "tool_b",
                description = "Tool B (fast)",
                onCall = {
                    Thread.sleep(10)
                    synchronized(completionOrder) { completionOrder.add("b") }
                    Tool.Result.text("""{"tool": "b"}""")
                }
            )

            val mockCaller = multiToolCallSender(
                listOf(
                    ToolCall("1", "tool_a", "{}"),
                    ToolCall("2", "tool_b", "{}"),
                )
            )

            val toolLoop = ParallelToolLoop(
                llmMessageSender = mockCaller,
                objectMapper = objectMapper,
                injectionStrategy = ToolInjectionStrategy.NONE,
                maxIterations = 20,
                toolDecorator = null,
                asyncer = asyncer,
                parallelConfig = parallelConfig,
            )

            val result = toolLoop.execute(
                initialMessages = listOf(UserMessage("Run both")),
                initialTools = listOf(toolA, toolB),
                outputParser = { it }
            )

            // Tool B completed first
            assertEquals(listOf("b", "a"), completionOrder)

            // But history has them in original order (A before B)
            val toolResults = result.conversationHistory.filterIsInstance<ToolResultMessage>()
            assertEquals(2, toolResults.size)
            assertEquals("tool_a", toolResults[0].toolName)
            assertEquals("tool_b", toolResults[1].toolName)
        }
    }

    @Nested
    inner class TimeoutTest {

        @Test
        fun `per-tool timeout produces timeout result`() {
            val shortTimeoutConfig = ParallelModeProperties(
                perToolTimeout = Duration.ofMillis(100),
                batchTimeout = Duration.ofSeconds(10),
            )

            val slowTool = MockTool(
                name = "slow_tool",
                description = "Very slow tool",
                onCall = {
                    Thread.sleep(5000) // Way longer than timeout
                    Tool.Result.text("""{"status": "ok"}""")
                }
            )

            val fastTool = MockTool(
                name = "fast_tool",
                description = "Fast tool",
                onCall = { Tool.Result.text("""{"status": "fast"}""") }
            )

            val mockCaller = multiToolCallSender(
                listOf(
                    ToolCall("1", "slow_tool", "{}"),
                    ToolCall("2", "fast_tool", "{}"),
                )
            )

            val toolLoop = ParallelToolLoop(
                llmMessageSender = mockCaller,
                objectMapper = objectMapper,
                injectionStrategy = ToolInjectionStrategy.NONE,
                maxIterations = 20,
                toolDecorator = null,
                asyncer = asyncer,
                parallelConfig = shortTimeoutConfig,
            )

            val result = toolLoop.execute(
                initialMessages = listOf(UserMessage("Run both")),
                initialTools = listOf(slowTool, fastTool),
                outputParser = { it }
            )

            val toolResults = result.conversationHistory.filterIsInstance<ToolResultMessage>()
            assertEquals(2, toolResults.size)

            // Slow tool should have timeout error
            assertTrue(toolResults[0].content.contains("timed out"))

            // Fast tool should have succeeded
            assertEquals("""{"status": "fast"}""", toolResults[1].content)
        }
    }

    @Nested
    inner class ReplanRequestTest {

        @Test
        fun `first replan request wins and stops loop`() {
            val replanOrder = mutableListOf<String>()

            val replanTool1 = MockTool(
                name = "replan_a",
                description = "First replanner",
                onCall = {
                    Thread.sleep(10)
                    synchronized(replanOrder) { replanOrder.add("a") }
                    throw ReplanRequestedException(reason = "Reason A")
                }
            )

            val replanTool2 = MockTool(
                name = "replan_b",
                description = "Second replanner",
                onCall = {
                    Thread.sleep(50)
                    synchronized(replanOrder) { replanOrder.add("b") }
                    throw ReplanRequestedException(reason = "Reason B")
                }
            )

            val mockCaller = multiToolCallSender(
                listOf(
                    ToolCall("1", "replan_a", "{}"),
                    ToolCall("2", "replan_b", "{}"),
                )
            )

            val toolLoop = ParallelToolLoop(
                llmMessageSender = mockCaller,
                objectMapper = objectMapper,
                injectionStrategy = ToolInjectionStrategy.NONE,
                maxIterations = 20,
                toolDecorator = null,
                asyncer = asyncer,
                parallelConfig = parallelConfig,
            )

            val result = toolLoop.execute(
                initialMessages = listOf(UserMessage("Both replan")),
                initialTools = listOf(replanTool1, replanTool2),
                outputParser = { it }
            )

            assertTrue(result.replanRequested)
            // First tool in order wins (not first to complete)
            assertEquals("Reason A", result.replanReason)
        }

        @Test
        fun `successful tools complete even when one requests replan`() {
            val successToolCalled = AtomicInteger(0)

            val successTool = MockTool(
                name = "success_tool",
                description = "Successful tool",
                onCall = {
                    successToolCalled.incrementAndGet()
                    Tool.Result.text("""{"status": "ok"}""")
                }
            )

            val replanTool = MockTool(
                name = "replan_tool",
                description = "Replan tool",
                onCall = {
                    Thread.sleep(50) // Complete after success tool
                    throw ReplanRequestedException(reason = "Need replan")
                }
            )

            val mockCaller = multiToolCallSender(
                listOf(
                    ToolCall("1", "success_tool", "{}"),
                    ToolCall("2", "replan_tool", "{}"),
                )
            )

            val toolLoop = ParallelToolLoop(
                llmMessageSender = mockCaller,
                objectMapper = objectMapper,
                injectionStrategy = ToolInjectionStrategy.NONE,
                maxIterations = 20,
                toolDecorator = null,
                asyncer = asyncer,
                parallelConfig = parallelConfig,
            )

            val result = toolLoop.execute(
                initialMessages = listOf(UserMessage("Mixed")),
                initialTools = listOf(successTool, replanTool),
                outputParser = { it }
            )

            assertTrue(result.replanRequested)
            assertEquals(1, successToolCalled.get()) // Success tool was called
        }
    }

    @Nested
    inner class ErrorHandlingTest {

        @Test
        fun `tool error is captured and added to history`() {
            val errorTool = MockTool(
                name = "error_tool",
                description = "Throws exception",
                onCall = { throw RuntimeException("Something went wrong") }
            )

            val successTool = MockTool(
                name = "success_tool",
                description = "Works fine",
                onCall = { Tool.Result.text("""{"status": "ok"}""") }
            )

            val mockCaller = multiToolCallSender(
                listOf(
                    ToolCall("1", "error_tool", "{}"),
                    ToolCall("2", "success_tool", "{}"),
                )
            )

            val toolLoop = ParallelToolLoop(
                llmMessageSender = mockCaller,
                objectMapper = objectMapper,
                injectionStrategy = ToolInjectionStrategy.NONE,
                maxIterations = 20,
                toolDecorator = null,
                asyncer = asyncer,
                parallelConfig = parallelConfig,
            )

            val result = toolLoop.execute(
                initialMessages = listOf(UserMessage("Run both")),
                initialTools = listOf(errorTool, successTool),
                outputParser = { it }
            )

            val toolResults = result.conversationHistory.filterIsInstance<ToolResultMessage>()
            assertEquals(2, toolResults.size)

            assertTrue(toolResults[0].content.contains("Error:"))
            assertEquals("""{"status": "ok"}""", toolResults[1].content)
        }
    }

    @Nested
    inner class ToolNotFoundPolicyTest {

        @Test
        fun `unknown tool feeds error back via policy`() {
            val knownTool = MockTool(
                name = "known_tool",
                description = "Known tool",
                onCall = { Tool.Result.text("""{"status": "ok"}""") }
            )

            val mockCaller = multiToolCallSender(
                listOf(
                    ToolCall("1", "known_tool", "{}"),
                    ToolCall("2", "nonexistent_tool", "{}"),
                )
            )

            val toolLoop = ParallelToolLoop(
                llmMessageSender = mockCaller,
                objectMapper = objectMapper,
                injectionStrategy = ToolInjectionStrategy.NONE,
                maxIterations = 20,
                toolDecorator = null,
                asyncer = asyncer,
                parallelConfig = parallelConfig,
                toolNotFoundPolicy = AutoCorrectionPolicy(),
            )

            val result = toolLoop.execute(
                initialMessages = listOf(UserMessage("Run both")),
                initialTools = listOf(knownTool),
                outputParser = { it }
            )

            val toolResults = result.conversationHistory.filterIsInstance<ToolResultMessage>()
            assertEquals(2, toolResults.size)
            assertEquals("""{"status": "ok"}""", toolResults[0].content)
            assertTrue(toolResults[1].content.contains("nonexistent_tool"))
            assertTrue(toolResults[1].content.contains("does not exist"))
        }

        @Test
        fun `immediate throw policy throws on unknown tool in parallel`() {
            val knownTool = MockTool(
                name = "known_tool",
                description = "Known tool",
                onCall = { Tool.Result.text("""{"status": "ok"}""") }
            )

            val mockCaller = multiToolCallSender(
                listOf(
                    ToolCall("1", "nonexistent_tool", "{}"),
                )
            )

            val toolLoop = ParallelToolLoop(
                llmMessageSender = mockCaller,
                objectMapper = objectMapper,
                injectionStrategy = ToolInjectionStrategy.NONE,
                maxIterations = 20,
                toolDecorator = null,
                asyncer = asyncer,
                parallelConfig = parallelConfig,
                toolNotFoundPolicy = ImmediateThrowPolicy,
            )

            assertThrows(ToolNotFoundException::class.java) {
                toolLoop.execute(
                    initialMessages = listOf(UserMessage("Run")),
                    initialTools = listOf(knownTool),
                    outputParser = { it }
                )
            }
        }

        @Test
        fun `immediate throw policy throws on unknown tool in a parallel batch`() {
            val knownTool = MockTool(
                name = "known_tool",
                description = "Known tool",
                onCall = { Tool.Result.text("""{"status": "ok"}""") }
            )

            val mockCaller = multiToolCallSender(
                listOf(
                    ToolCall("1", "known_tool", "{}"),
                    ToolCall("2", "nonexistent_tool", "{}"),
                )
            )

            val toolLoop = ParallelToolLoop(
                llmMessageSender = mockCaller,
                objectMapper = objectMapper,
                injectionStrategy = ToolInjectionStrategy.NONE,
                maxIterations = 20,
                toolDecorator = null,
                asyncer = asyncer,
                parallelConfig = parallelConfig,
                toolNotFoundPolicy = ImmediateThrowPolicy,
            )

            val exception = assertThrows(ToolNotFoundException::class.java) {
                toolLoop.execute(
                    initialMessages = listOf(UserMessage("Run both")),
                    initialTools = listOf(knownTool),
                    outputParser = { it }
                )
            }
            assertEquals("nonexistent_tool", exception.requestedTool)
        }

        @Test
        fun `auto correction policy throws after max retries in a parallel batch`() {
            val knownTool = MockTool(
                name = "known_tool",
                description = "Known tool",
                onCall = { Tool.Result.text("""{"status": "ok"}""") }
            )

            // The model keeps asking for tools that don't exist
            val llmCalls = AtomicInteger(0)
            val mockCaller = object : LlmMessageSender {
                override fun call(messages: List<Message>, tools: List<Tool>): LlmMessageResponse =
                    llmCalls.incrementAndGet().let { LlmMessageResponse(
                        message = AssistantMessageWithToolCalls(
                            content = " ",
                            toolCalls = listOf(
                                ToolCall("1", "unknown_a", "{}"),
                                ToolCall("2", "unknown_b", "{}"),
                            ),
                        ),
                        textContent = "",
                    ) }
            }

            val toolLoop = ParallelToolLoop(
                llmMessageSender = mockCaller,
                objectMapper = objectMapper,
                injectionStrategy = ToolInjectionStrategy.NONE,
                maxIterations = 5,
                toolDecorator = null,
                asyncer = asyncer,
                parallelConfig = parallelConfig,
                toolNotFoundPolicy = AutoCorrectionPolicy(maxRetries = 2),
            )

            val exception = assertThrows(ToolNotFoundException::class.java) {
                toolLoop.execute(
                    initialMessages = listOf(UserMessage("Run")),
                    initialTools = listOf(knownTool),
                    outputParser = { it }
                )
            }
            // Batch 1: unknown_a and unknown_b are failures 1 and 2, fed back to the model.
            // Batch 2: unknown_a is failure 3, which exceeds maxRetries = 2.
            assertEquals(2, llmCalls.get())
            assertEquals("unknown_a", exception.requestedTool)
        }

        @Test
        fun `immediate throw policy runs no tool in a batch with an unknown call`() {
            val knownToolCalls = AtomicInteger(0)
            val knownTool = MockTool(
                name = "known_tool",
                description = "Known tool",
                onCall = {
                    knownToolCalls.incrementAndGet()
                    Tool.Result.text("""{"status": "ok"}""")
                }
            )

            val toolLoop = parallelToolLoop(
                multiToolCallSender(
                    listOf(
                        ToolCall("1", "known_tool", "{}"),
                        ToolCall("2", "nonexistent_tool", "{}"),
                        ToolCall("3", "known_tool", "{}"),
                    )
                ),
                ImmediateThrowPolicy,
            )

            assertThrows(ToolNotFoundException::class.java) {
                toolLoop.execute(
                    initialMessages = listOf(UserMessage("Run all")),
                    initialTools = listOf(knownTool),
                    outputParser = { it }
                )
            }
            assertEquals(0, knownToolCalls.get())
        }

        @Test
        fun `policy is called once per tool call in call order`() {
            val knownTool = MockTool(
                name = "known_tool",
                description = "Known tool",
                onCall = { Tool.Result.text("""{"status": "ok"}""") }
            )
            val policy = RecordingPolicy(throwOn = null)

            val result = parallelToolLoop(
                multiToolCallSender(
                    listOf(
                        ToolCall("1", "unknown_a", "{}"),
                        ToolCall("2", "known_tool", "{}"),
                        ToolCall("3", "unknown_b", "{}"),
                    )
                ),
                policy,
            ).execute(
                initialMessages = listOf(UserMessage("Run all")),
                initialTools = listOf(knownTool),
                outputParser = { it }
            )

            assertEquals(listOf("handle:unknown_a", "found", "handle:unknown_b"), policy.events)
            val toolResults = result.conversationHistory.filterIsInstance<ToolResultMessage>()
            assertEquals(listOf("1", "2", "3"), toolResults.map { it.toolCallId })
            assertTrue(toolResults[0].content.contains("no tool unknown_a"))
            assertEquals("""{"status": "ok"}""", toolResults[1].content)
            assertTrue(toolResults[2].content.contains("no tool unknown_b"))
        }

        @Test
        fun `a throwing policy is not called for tool calls after the first unknown one`() {
            val knownToolCalls = AtomicInteger(0)
            val knownTool = MockTool(
                name = "known_tool",
                description = "Known tool",
                onCall = {
                    knownToolCalls.incrementAndGet()
                    Tool.Result.text("""{"status": "ok"}""")
                }
            )
            val policy = RecordingPolicy(throwOn = "unknown_a")

            val exception = assertThrows(ToolNotFoundException::class.java) {
                parallelToolLoop(
                    multiToolCallSender(
                        listOf(
                            ToolCall("1", "known_tool", "{}"),
                            ToolCall("2", "unknown_a", "{}"),
                            ToolCall("3", "known_tool", "{}"),
                            ToolCall("4", "unknown_b", "{}"),
                        )
                    ),
                    policy,
                ).execute(
                    initialMessages = listOf(UserMessage("Run all")),
                    initialTools = listOf(knownTool),
                    outputParser = { it }
                )
            }
            assertEquals("unknown_a", exception.requestedTool)
            assertEquals(listOf("found", "handle:unknown_a"), policy.events)
            assertEquals(0, knownToolCalls.get())
        }

        @Test
        fun `a ToolNotFoundException thrown by a tool in a batch reaches the caller`() {
            val knownTool = MockTool(
                name = "known_tool",
                description = "Known tool",
                onCall = { Tool.Result.text("""{"status": "ok"}""") }
            )
            // For example a tool that delegates to another tool by name
            val delegatingTool = MockTool(
                name = "delegating_tool",
                description = "Delegates to a tool that doesn't exist",
                onCall = { throw ToolNotFoundException("missing_delegate", listOf("known_tool")) }
            )

            val exception = assertThrows(ToolNotFoundException::class.java) {
                parallelToolLoop(
                    multiToolCallSender(
                        listOf(
                            ToolCall("1", "known_tool", "{}"),
                            ToolCall("2", "delegating_tool", "{}"),
                        )
                    ),
                    AutoCorrectionPolicy(),
                ).execute(
                    initialMessages = listOf(UserMessage("Run both")),
                    initialTools = listOf(knownTool, delegatingTool),
                    outputParser = { it }
                )
            }
            assertEquals("missing_delegate", exception.requestedTool)
        }

        private fun parallelToolLoop(
            llmMessageSender: LlmMessageSender,
            toolNotFoundPolicy: ToolNotFoundPolicy,
        ) = ParallelToolLoop(
            llmMessageSender = llmMessageSender,
            objectMapper = objectMapper,
            injectionStrategy = ToolInjectionStrategy.NONE,
            maxIterations = 20,
            toolDecorator = null,
            asyncer = asyncer,
            parallelConfig = parallelConfig,
            toolNotFoundPolicy = toolNotFoundPolicy,
        )
    }

    /**
     * Records every policy call. Feeds back to the model, or throws for the [throwOn] tool name.
     */
    private class RecordingPolicy(private val throwOn: String?) : ToolNotFoundPolicy {
        val events: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

        override fun handle(requestedName: String, availableTools: List<Tool>): ToolNotFoundAction {
            events.add("handle:$requestedName")
            return if (requestedName == throwOn) {
                ToolNotFoundAction.Throw(ToolNotFoundException(requestedName, availableTools.map { it.definition.name }))
            } else {
                ToolNotFoundAction.FeedbackToModel("There is no tool $requestedName")
            }
        }

        override fun onToolFound() {
            events.add("found")
        }
    }

    @Nested
    inner class InjectionStrategyTest {

        @Test
        fun `injection strategy applied once using last successful result`() {
            var strategyCallCount = 0
            var lastToolName: String? = null

            val strategy = object : ToolInjectionStrategy {
                override fun evaluateToolResult(context: ToolInjectionContext): List<Tool> {
                    strategyCallCount++
                    lastToolName = context.lastToolCall.toolName
                    return emptyList()
                }
            }

            val toolA = MockTool(
                name = "tool_a",
                description = "Tool A",
                onCall = { Tool.Result.text("""{"tool": "a"}""") }
            )

            val toolB = MockTool(
                name = "tool_b",
                description = "Tool B",
                onCall = { Tool.Result.text("""{"tool": "b"}""") }
            )

            val mockCaller = multiToolCallSender(
                listOf(
                    ToolCall("1", "tool_a", "{}"),
                    ToolCall("2", "tool_b", "{}"),
                )
            )

            val toolLoop = ParallelToolLoop(
                llmMessageSender = mockCaller,
                objectMapper = objectMapper,
                injectionStrategy = strategy,
                maxIterations = 20,
                toolDecorator = null,
                asyncer = asyncer,
                parallelConfig = parallelConfig,
            )

            toolLoop.execute(
                initialMessages = listOf(UserMessage("Run both")),
                initialTools = listOf(toolA, toolB),
                outputParser = { it }
            )

            // Strategy called once (after all tools complete)
            assertEquals(1, strategyCallCount)
            // Using last tool's context
            assertEquals("tool_b", lastToolName)
        }
    }

    @Nested
    inner class TerminationHandling {

        /**
         * When one tool throws TerminateAgentException, it should propagate
         * after all parallel tools complete (most severe signal wins).
         */
        @Test
        fun `agent termination propagates after all tools complete`() {
            val toolCallOrder = ConcurrentHashMap<String, Int>()
            val callIndex = AtomicInteger(0)

            val toolA = MockTool(
                name = "tool_a",
                description = "Tool A - throws agent termination",
                onCall = {
                    toolCallOrder["tool_a"] = callIndex.incrementAndGet()
                    throw TerminateAgentException("Critical failure in tool A")
                }
            )

            val toolB = MockTool(
                name = "tool_b",
                description = "Tool B - completes normally",
                onCall = {
                    toolCallOrder["tool_b"] = callIndex.incrementAndGet()
                    Tool.Result.text("""{"status": "ok"}""")
                }
            )

            val mockCaller = multiToolCallSender(
                listOf(
                    ToolCall("1", "tool_a", "{}"),
                    ToolCall("2", "tool_b", "{}"),
                )
            )

            val toolLoop = ParallelToolLoop(
                llmMessageSender = mockCaller,
                objectMapper = objectMapper,
                injectionStrategy = ToolInjectionStrategy.NONE,
                maxIterations = 20,
                toolDecorator = null,
                asyncer = asyncer,
                parallelConfig = parallelConfig,
            )

            val exception = assertThrows(TerminateAgentException::class.java) {
                toolLoop.execute(
                    initialMessages = listOf(UserMessage("Run both")),
                    initialTools = listOf(toolA, toolB),
                    outputParser = { it }
                )
            }

            assertEquals("Critical failure in tool A", exception.reason)
            // Both tools were called (parallel execution completes before throwing)
            assertEquals(2, toolCallOrder.size)
        }

        /**
         * When one tool throws TerminateActionException, it should propagate
         * after all parallel tools complete.
         */
        @Test
        fun `action termination propagates after all tools complete`() {
            val toolCallOrder = ConcurrentHashMap<String, Int>()
            val callIndex = AtomicInteger(0)

            val toolA = MockTool(
                name = "tool_a",
                description = "Tool A - throws action termination",
                onCall = {
                    toolCallOrder["tool_a"] = callIndex.incrementAndGet()
                    throw TerminateActionException("Skip remaining work")
                }
            )

            val toolB = MockTool(
                name = "tool_b",
                description = "Tool B - completes normally",
                onCall = {
                    toolCallOrder["tool_b"] = callIndex.incrementAndGet()
                    Tool.Result.text("""{"status": "ok"}""")
                }
            )

            val mockCaller = multiToolCallSender(
                listOf(
                    ToolCall("1", "tool_a", "{}"),
                    ToolCall("2", "tool_b", "{}"),
                )
            )

            val toolLoop = ParallelToolLoop(
                llmMessageSender = mockCaller,
                objectMapper = objectMapper,
                injectionStrategy = ToolInjectionStrategy.NONE,
                maxIterations = 20,
                toolDecorator = null,
                asyncer = asyncer,
                parallelConfig = parallelConfig,
            )

            val exception = assertThrows(TerminateActionException::class.java) {
                toolLoop.execute(
                    initialMessages = listOf(UserMessage("Run both")),
                    initialTools = listOf(toolA, toolB),
                    outputParser = { it }
                )
            }

            assertEquals("Skip remaining work", exception.reason)
            assertEquals(2, toolCallOrder.size)
        }

        /**
         * Agent termination takes priority over action termination
         * when both occur in parallel tools.
         */
        @Test
        fun `agent termination has priority over action termination`() {
            val toolA = MockTool(
                name = "tool_a",
                description = "Tool A - throws action termination",
                onCall = { throw TerminateActionException("Action should stop") }
            )

            val toolB = MockTool(
                name = "tool_b",
                description = "Tool B - throws agent termination",
                onCall = { throw TerminateAgentException("Agent must stop") }
            )

            val mockCaller = multiToolCallSender(
                listOf(
                    ToolCall("1", "tool_a", "{}"),
                    ToolCall("2", "tool_b", "{}"),
                )
            )

            val toolLoop = ParallelToolLoop(
                llmMessageSender = mockCaller,
                objectMapper = objectMapper,
                injectionStrategy = ToolInjectionStrategy.NONE,
                maxIterations = 20,
                toolDecorator = null,
                asyncer = asyncer,
                parallelConfig = parallelConfig,
            )

            // Agent termination should win
            val exception = assertThrows(TerminateAgentException::class.java) {
                toolLoop.execute(
                    initialMessages = listOf(UserMessage("Run both")),
                    initialTools = listOf(toolA, toolB),
                    outputParser = { it }
                )
            }

            assertEquals("Agent must stop", exception.reason)
        }

        /**
         * Verifies that ACTION scope graceful signal throws TerminateActionException
         * before the batch starts.
         */
        @Test
        fun `graceful ACTION signal throws TerminateActionException before batch`() {
            val mockProcess = setupMockAgentProcess()

            // Pre-set the termination signal before executing
            mockProcess.terminateAction("Graceful action stop")

            val toolCalled = AtomicInteger(0)
            val tool = MockTool(
                name = "test_tool",
                description = "Should not be called",
                onCall = {
                    toolCalled.incrementAndGet()
                    Tool.Result.text("done")
                }
            )

            val mockCaller = multiToolCallSender(
                listOf(
                    ToolCall("1", "test_tool", "{}"),
                    ToolCall("2", "test_tool", "{}"),
                )
            )

            val toolLoop = ParallelToolLoop(
                llmMessageSender = mockCaller,
                objectMapper = objectMapper,
                injectionStrategy = ToolInjectionStrategy.NONE,
                maxIterations = 20,
                toolDecorator = null,
                asyncer = asyncer,
                parallelConfig = parallelConfig,
            )

            val exception = assertThrows(TerminateActionException::class.java) {
                toolLoop.execute(
                    initialMessages = listOf(UserMessage("Run tools")),
                    initialTools = listOf(tool),
                    outputParser = { it }
                )
            }

            assertEquals("Graceful action stop", exception.reason)
            // No tools should be called - signal checked before batch
            assertEquals(0, toolCalled.get())
        }

        /**
         * Verifies that AGENT scope graceful signal allows tool loop to complete normally.
         * The signal is handled at agent process level, not tool loop level.
         */
        @Test
        fun `tool loop completes when AGENT signal is set`() {
            val mockProcess = setupMockAgentProcess()

            // Pre-set the AGENT termination signal
            mockProcess.terminateAgent("Graceful agent stop")

            val toolCalled = AtomicInteger(0)
            val tool = MockTool(
                name = "test_tool",
                description = "Should be called",
                onCall = {
                    toolCalled.incrementAndGet()
                    Tool.Result.text("done")
                }
            )

            val mockCaller = MockLlmMessageSender(
                responses = listOf(
                    MockLlmMessageSender.toolCallResponse("1", "test_tool", "{}"),
                    MockLlmMessageSender.textResponse("Complete")
                )
            )

            val toolLoop = ParallelToolLoop(
                llmMessageSender = mockCaller,
                objectMapper = objectMapper,
                injectionStrategy = ToolInjectionStrategy.NONE,
                maxIterations = 20,
                toolDecorator = null,
                asyncer = asyncer,
                parallelConfig = parallelConfig,
            )

            val result = toolLoop.execute(
                initialMessages = listOf(UserMessage("Run tool")),
                initialTools = listOf(tool),
                outputParser = { it }
            )

            assertEquals("Complete", result.result)
            // Tool should be called - AGENT signal ignored by tool loop
            assertEquals(1, toolCalled.get())
        }
    }

    /**
     * Creates a mock sender that returns multiple tool calls, then a final text response.
     */
    private fun multiToolCallSender(toolCalls: List<ToolCall>): LlmMessageSender {
        return object : LlmMessageSender {
            private var called = false

            override fun call(messages: List<Message>, tools: List<Tool>): LlmMessageResponse {
                if (!called) {
                    called = true
                    return LlmMessageResponse(
                        message = AssistantMessageWithToolCalls(
                            content = " ",
                            toolCalls = toolCalls,
                        ),
                        textContent = "",
                    )
                }
                return LlmMessageResponse(
                    message = AssistantMessage("All done"),
                    textContent = "All done",
                )
            }
        }
    }
}
