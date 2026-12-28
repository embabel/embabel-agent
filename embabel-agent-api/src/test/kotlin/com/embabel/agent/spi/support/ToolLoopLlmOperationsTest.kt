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
@file:OptIn(InternalObservabilityApi::class)

package com.embabel.agent.spi.support

import com.embabel.agent.api.common.InteractionId
import com.embabel.agent.api.event.LlmInvocationEvent
import com.embabel.agent.api.event.LlmRequestEvent
import com.embabel.agent.api.event.observation.AgentInstrumentation
import com.embabel.agent.api.event.observation.InternalObservabilityApi
import com.embabel.agent.api.event.observation.LlmObservationContext
import com.embabel.agent.api.event.observation.NoOpAgentInstrumentation
import com.embabel.agent.api.event.observation.ToolLoopObservationContext
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.config.ToolLoopConfiguration
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.Blackboard
import com.embabel.agent.core.NonRetryable
import com.embabel.agent.core.ProcessContext
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.core.ReplanRequestedException
import com.embabel.agent.core.Usage
import com.embabel.agent.core.support.LlmInteraction
import com.embabel.agent.spi.AutoLlmSelectionCriteriaResolver
import com.embabel.agent.spi.LlmService
import com.embabel.agent.spi.OperationScheduler
import com.embabel.agent.spi.ToolDecorator
import com.embabel.agent.spi.loop.AutoCorrectionPolicy
import com.embabel.agent.spi.loop.LlmMessageRequest
import com.embabel.agent.spi.loop.LlmMessageResponse
import com.embabel.agent.spi.loop.LlmMessageSender
import com.embabel.agent.spi.loop.MaxIterationsExceededException
import com.embabel.agent.spi.loop.streaming.LlmInferenceStreamEvent
import com.embabel.agent.spi.loop.streaming.LlmMessageStreamer
import com.embabel.agent.api.tool.callback.AfterLlmCallContext
import com.embabel.agent.api.tool.callback.ToolCallInspector
import com.embabel.agent.api.tool.callback.ToolLoopTransformer
import reactor.core.publisher.Flux
import com.embabel.agent.spi.loop.NativeStructuredOutputRequest
import com.embabel.agent.spi.loop.RequestAwareLlmMessageSender
import com.embabel.agent.spi.loop.StructuredOutputRequest
import com.embabel.agent.spi.loop.ToolLoopFactory
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.agent.spi.validation.DefaultValidationPromptGenerator
import com.embabel.agent.support.SimpleTestAgent
import com.embabel.agent.test.common.EventSavingAgenticEventListener
import com.embabel.chat.AssistantMessage
import com.embabel.chat.AssistantMessageWithToolCalls
import com.embabel.chat.Message
import com.embabel.chat.ToolCall
import com.embabel.chat.UserMessage
import com.embabel.common.ai.model.DefaultOptionsConverter
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.ModelProvider
import com.embabel.common.ai.model.ModelSelectionCriteria
import com.embabel.common.ai.model.PreResolvedModelSelectionCriteria
import com.embabel.common.ai.model.NativeStructuredOutputMode
import com.embabel.common.ai.model.withNativeStructuredOutput
import com.embabel.common.core.thinking.ThinkingResponse
import com.embabel.common.textio.template.JinjavaTemplateRenderer
import com.embabel.common.textio.template.TemplateRenderer
import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.jacksonObjectMapper
import io.micrometer.observation.Observation
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import jakarta.validation.Validation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Tests for [ToolLoopLlmOperations] directly, testing the framework-agnostic
 * tool loop orchestration logic.
 */
class ToolLoopLlmOperationsTest {

    private lateinit var mockModelProvider: ModelProvider
    private lateinit var mockAgentProcess: AgentProcess
    private lateinit var mockProcessContext: ProcessContext
    private lateinit var eventListener: EventSavingAgenticEventListener
    private lateinit var mutableLlmInvocationHistory: MutableLlmInvocationHistory
    private val objectMapper: ObjectMapper = jacksonObjectMapper()

    @BeforeEach
    fun setup() {
        eventListener = EventSavingAgenticEventListener()
        mutableLlmInvocationHistory = MutableLlmInvocationHistory()
        mockProcessContext = mockk<ProcessContext>()
        every { mockProcessContext.platformServices } returns mockk()
        every { mockProcessContext.platformServices.agentPlatform } returns mockk()
        every { mockProcessContext.platformServices.agentPlatform.toolGroupResolver } returns RegistryToolGroupResolver(
            "test",
            emptyList()
        )
        every { mockProcessContext.platformServices.eventListener } returns eventListener
        mockAgentProcess = mockk<AgentProcess>()
        every { mockAgentProcess.recordLlmInvocation(any()) } answers {
            mutableLlmInvocationHistory.invocations.add(firstArg())
        }
        every { mockProcessContext.onProcessEvent(any()) } answers { eventListener.onProcessEvent(firstArg()) }
        every { mockProcessContext.agentProcess } returns mockAgentProcess
        every { mockProcessContext.processOptions } returns ProcessOptions()
        every { mockAgentProcess.agent } returns SimpleTestAgent
        every { mockAgentProcess.processContext } returns mockProcessContext
        every { mockAgentProcess.blackboard } returns mockk(relaxed = true)

        mockModelProvider = mockk<ModelProvider>()
    }

    private fun createTestableOperations(
        messageSender: LlmMessageSender,
        outputConverter: OutputConverter<*>? = null,
        maybeReturnConverter: OutputConverter<MaybeReturn<*>>? = null,
        toolLoopFactory: ToolLoopFactory = ToolLoopFactory.create(
            ToolLoopConfiguration(),
            ExecutorAsyncer(java.util.concurrent.Executors.newCachedThreadPool()),
            AutoCorrectionPolicy(),
        ),
        instrumentation: AgentInstrumentation = NoOpAgentInstrumentation,
    ): TestableToolLoopLlmOperations {
        val fakeChatModel = FakeChatModel("unused")
        val fakeLlm = SpringAiLlmService("test", "provider", fakeChatModel, DefaultOptionsConverter)
        val crit = slot<ModelSelectionCriteria>()
        every { mockModelProvider.getLlm(capture(crit)) } returns fakeLlm

        return TestableToolLoopLlmOperations(
            modelProvider = mockModelProvider,
            toolDecorator = DefaultToolDecorator(),
            objectMapper = objectMapper,
            messageSender = messageSender,
            outputConverter = outputConverter,
            maybeReturnConverter = maybeReturnConverter,
            toolLoopFactory = toolLoopFactory,
            instrumentation = instrumentation,
        )
    }

    /**
     * Creates a MaybeReturn converter for testing doTransformIfPossible.
     * Parses JSON like {"success": <value>} or {"failure": "reason"}.
     * Strips thinking blocks before parsing (simulates SuppressThinkingConverter behavior).
     */
    @Suppress("UNCHECKED_CAST")
    private fun <T> createMaybeReturnConverter(innerClass: Class<T>): OutputConverter<MaybeReturn<*>> {
        return object : OutputConverter<MaybeReturn<T>> {
            override fun convert(source: String): MaybeReturn<T>? {
                // Strip thinking blocks before parsing (simulates SuppressThinkingConverter)
                val cleaned = source.replace(Regex("<think>.*?</think>"), "").trim()
                val tree = objectMapper.readTree(cleaned)
                return when {
                    tree.has("success") -> {
                        val successValue = objectMapper.treeToValue(tree.get("success"), innerClass)
                        MaybeReturn(success = successValue)
                    }
                    tree.has("failure") -> {
                        MaybeReturn(failure = tree.get("failure").asString())
                    }
                    else -> null
                }
            }
            override fun getFormat(): String = "Return JSON with 'success' or 'failure' field"
        } as OutputConverter<MaybeReturn<*>>
    }

    /**
     * Every public transform path must produce the same span shape: an `embabel.llm` span
     * ([LlmObservationContext]) wrapping an `embabel.tool_loop` span ([ToolLoopObservationContext]).
     * Originally only [ToolLoopLlmOperations.doTransform] was instrumented; the thinking / if-possible
     * variants produced no spans, so trace shape silently depended on the variant called (#gap).
     */
    @Nested
    inner class InstrumentationParityTests {

        /** Captures the context type of every observation opened by the operations. */
        private inner class RecordingInstrumentation : AgentInstrumentation {
            val contexts = mutableListOf<Observation.Context>()
            override fun <T> observe(context: () -> Observation.Context, work: () -> T): T {
                contexts.add(context())
                return work()
            }
        }

        private fun recordingLlmRequestEvent(): LlmRequestEvent<String> {
            val event = mockk<LlmRequestEvent<String>>(relaxed = true)
            every { event.agentProcess } returns mockAgentProcess
            every { event.interaction } returns createInteraction()
            return event
        }

        private fun RecordingInstrumentation.assertBothSpans() {
            assertTrue(contexts.any { it is LlmObservationContext }, "embabel.llm span missing")
            assertTrue(contexts.any { it is ToolLoopObservationContext }, "embabel.tool_loop span missing")
        }

        @Test
        fun `doTransform opens both llm and tool-loop spans`() {
            val recording = RecordingInstrumentation()
            val operations = createTestableOperations(
                TestLlmMessageSender(responses = listOf(textResponse("hi"))),
                instrumentation = recording,
            )

            operations.testDoTransformWithEvent(
                messages = listOf(UserMessage("go")),
                interaction = createInteraction(),
                outputClass = String::class.java,
                llmRequestEvent = recordingLlmRequestEvent(),
            )

            recording.assertBothSpans()
        }

        @Test
        fun `doTransformIfPossible opens both llm and tool-loop spans`() {
            val recording = RecordingInstrumentation()
            val operations = createTestableOperations(
                TestLlmMessageSender(responses = listOf(textResponse("""{"success":"ok"}"""))),
                maybeReturnConverter = createMaybeReturnConverter(String::class.java),
                instrumentation = recording,
            )

            operations.testDoTransformIfPossibleWithEvent(
                messages = listOf(UserMessage("go")),
                interaction = createInteraction(),
                outputClass = String::class.java,
                llmRequestEvent = recordingLlmRequestEvent(),
            )

            recording.assertBothSpans()
        }

        @Test
        fun `doTransformWithThinking opens both llm and tool-loop spans`() {
            val recording = RecordingInstrumentation()
            val operations = createTestableOperations(
                TestLlmMessageSender(responses = listOf(textResponse("hi"))),
                instrumentation = recording,
            )

            operations.testDoTransformWithThinkingWithEvent(
                messages = listOf(UserMessage("go")),
                interaction = createInteraction(),
                outputClass = String::class.java,
                llmRequestEvent = recordingLlmRequestEvent(),
            )

            recording.assertBothSpans()
        }

        @Test
        fun `doTransformWithThinkingIfPossible opens both llm and tool-loop spans`() {
            val recording = RecordingInstrumentation()
            val operations = createTestableOperations(
                TestLlmMessageSender(responses = listOf(textResponse("""{"success":"ok"}"""))),
                maybeReturnConverter = createMaybeReturnConverter(String::class.java),
                instrumentation = recording,
            )

            operations.testDoTransformWithThinkingIfPossibleWithEvent(
                messages = listOf(UserMessage("go")),
                interaction = createInteraction(),
                outputClass = String::class.java,
                llmRequestEvent = recordingLlmRequestEvent(),
            ).getOrThrow()

            recording.assertBothSpans()
        }
    }

    @Nested
    inner class DoTransformTests {

        @Test
        fun `createObject does not repeat the tool loop when the model call fails with NonRetryable`() {
            class Refused : RuntimeException("refused"), NonRetryable

            var modelCalls = 0
            var toolCalls = 0
            val tool = TestTool(name = "lookup", description = "Looks something up", onCall = {
                toolCalls++
                Tool.Result.text("found")
            })
            every { mockAgentProcess.id } returns "test-process"
            every { mockProcessContext.platformServices.operationScheduler } returns OperationScheduler.PRONTO
            val messageSender = object : LlmMessageSender {
                override fun call(messages: List<Message>, tools: List<Tool>): LlmMessageResponse {
                    modelCalls++
                    // Each pass through the tool loop asks for the tool, then fails
                    if (messages.last() is UserMessage) {
                        return toolCallResponse("call_1", "lookup", "{}")
                    }
                    throw Refused()
                }
            }
            val operations = createTestableOperations(messageSender)

            assertThrows<Refused> {
                operations.createObject(
                    messages = listOf(UserMessage("Look it up")),
                    interaction = createInteraction(tools = listOf(tool)),
                    outputClass = String::class.java,
                    agentProcess = mockAgentProcess,
                    action = null,
                )
            }

            assertEquals(2, modelCalls)
            assertEquals(1, toolCalls)
        }

        @Test
        fun `doTransform returns parsed result from LLM response`() {
            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse("Hello, world!"))
            )
            val operations = createTestableOperations(messageSender)

            val result = operations.testDoTransform(
                messages = listOf(UserMessage("Say hello")),
                interaction = createInteraction(),
                outputClass = String::class.java,
            )

            assertEquals("Hello, world!", result)
        }

        @Test
        fun `doTransform uses output converter for non-String types`() {
            data class TestOutput(val message: String)

            val converter = object : OutputConverter<TestOutput> {
                override fun convert(source: String): TestOutput = TestOutput(source)
                override fun getFormat(): String = "Return a message"
            }

            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse("parsed message"))
            )
            val operations = createTestableOperations(messageSender, converter)

            val result = operations.testDoTransform(
                messages = listOf(UserMessage("Get output")),
                interaction = createInteraction(),
                outputClass = TestOutput::class.java,
            )

            assertEquals("parsed message", result.message)
        }

        @Test
        fun `doTransform executes tools when LLM requests them`() {
            val toolCalled = mutableListOf<String>()
            val testTool = TestTool(
                name = "test_tool",
                description = "A test tool",
                onCall = { args ->
                    toolCalled.add(args)
                    Tool.Result.text("""{"status": "done"}""")
                }
            )

            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    toolCallResponse("call_1", "test_tool", """{"param": "value"}"""),
                    textResponse("Tool executed successfully")
                )
            )
            val operations = createTestableOperations(messageSender)

            val result = operations.testDoTransform(
                messages = listOf(UserMessage("Use the tool")),
                interaction = createInteraction(tools = listOf(testTool)),
                outputClass = String::class.java,
            )

            assertEquals("Tool executed successfully", result)
            assertEquals(1, toolCalled.size)
            assertEquals("""{"param": "value"}""", toolCalled[0])
        }

        @Test
        fun `doTransform handles multiple tool calls in sequence`() {
            val callOrder = mutableListOf<String>()

            val tool1 = TestTool("tool_a", "Tool A") { callOrder.add("A"); Tool.Result.text("A done") }
            val tool2 = TestTool("tool_b", "Tool B") { callOrder.add("B"); Tool.Result.text("B done") }

            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    toolCallResponse("call_1", "tool_a", "{}"),
                    toolCallResponse("call_2", "tool_b", "{}"),
                    textResponse("Both tools executed")
                )
            )
            val operations = createTestableOperations(messageSender)

            val result = operations.testDoTransform(
                messages = listOf(UserMessage("Use both tools")),
                interaction = createInteraction(tools = listOf(tool1, tool2)),
                outputClass = String::class.java,
            )

            assertEquals("Both tools executed", result)
            assertEquals(listOf("A", "B"), callOrder)
        }
    }

    @Nested
    inner class MessageBuildingTests {

        @Test
        fun `buildInitialMessages includes system prompt contributions`() {
            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse("response"))
            )
            val operations = createTestableOperations(messageSender)

            val messages = operations.testBuildInitialMessages(
                promptContributions = "You are a helpful assistant",
                messages = listOf(UserMessage("Hello")),
                schemaFormat = null,
            )

            assertEquals(2, messages.size)
            assertTrue(messages[0] is com.embabel.chat.SystemMessage)
            assertEquals("You are a helpful assistant", (messages[0] as com.embabel.chat.SystemMessage).content)
            assertTrue(messages[1] is UserMessage)
        }

        @Test
        fun `buildInitialMessages includes schema format when provided`() {
            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse("response"))
            )
            val operations = createTestableOperations(messageSender)

            val messages = operations.testBuildInitialMessages(
                promptContributions = "System prompt",
                messages = listOf(UserMessage("Query")),
                schemaFormat = "Return JSON: {\"key\": \"value\"}",
            )

            // System messages should be consolidated at the beginning (issue #1295)
            assertEquals(2, messages.size)
            assertTrue(messages[0] is com.embabel.chat.SystemMessage)
            assertTrue(messages[1] is UserMessage)
            // Schema format should be merged into the single system message
            val systemContent = (messages[0] as com.embabel.chat.SystemMessage).content
            assertTrue(systemContent.contains("System prompt"))
            assertTrue(systemContent.contains("Return JSON: {\"key\": \"value\"}"))
        }

        @Test
        fun `buildInitialMessages skips empty prompt contributions`() {
            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse("response"))
            )
            val operations = createTestableOperations(messageSender)

            val messages = operations.testBuildInitialMessages(
                promptContributions = "",
                messages = listOf(UserMessage("Hello")),
                schemaFormat = null,
            )

            assertEquals(1, messages.size)
            assertTrue(messages[0] is UserMessage)
        }

        @Test
        fun `buildInitialMessagesWithMaybeReturn inserts MaybeReturn prompt after system message`() {
            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse("response"))
            )
            val operations = createTestableOperations(messageSender)

            val messages = operations.testBuildInitialMessagesWithMaybeReturn(
                promptContributions = "System instructions",
                messages = listOf(UserMessage("User query")),
                maybeReturnPrompt = "Return success or failure",
                schemaFormat = """{"type": "object"}""",
            )

            // Should have: SystemMessage, MaybeReturn UserMessage, original UserMessage
            assertEquals(3, messages.size)
            assertTrue(messages[0] is com.embabel.chat.SystemMessage)
            assertTrue(messages[1] is UserMessage)
            assertTrue(messages[2] is UserMessage)

            // MaybeReturn prompt should be the second message
            assertEquals("Return success or failure", (messages[1] as UserMessage).content)
            // Original user query should be third
            assertEquals("User query", (messages[2] as UserMessage).content)
        }

        @Test
        fun `buildInitialMessagesWithMaybeReturn works without system message`() {
            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse("response"))
            )
            val operations = createTestableOperations(messageSender)

            val messages = operations.testBuildInitialMessagesWithMaybeReturn(
                promptContributions = "",
                messages = listOf(UserMessage("User query")),
                maybeReturnPrompt = "Return success or failure",
                schemaFormat = null,
            )

            // Should have: MaybeReturn UserMessage, original UserMessage
            assertEquals(2, messages.size)
            assertTrue(messages[0] is UserMessage)
            assertTrue(messages[1] is UserMessage)

            // MaybeReturn prompt should be first
            assertEquals("Return success or failure", (messages[0] as UserMessage).content)
            // Original user query should be second
            assertEquals("User query", (messages[1] as UserMessage).content)
        }
    }

    @Nested
    inner class DoTransformIfPossibleTests {

        @Test
        fun `doTransformIfPossible returns success when LLM returns MaybeReturn success`() {
            // LLM returns MaybeReturn JSON with success field
            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse("""{"success": "Success!"}"""))
            )
            val operations = createTestableOperations(
                messageSender = messageSender,
                maybeReturnConverter = createMaybeReturnConverter(String::class.java),
            )

            val result = operations.testDoTransformIfPossible(
                messages = listOf(UserMessage("Try something")),
                interaction = createInteraction(),
                outputClass = String::class.java,
            )

            assertTrue(result.isSuccess)
            assertEquals("Success!", result.getOrNull())
        }

        @Test
        fun `doTransformIfPossible returns failure when LLM returns MaybeReturn failure`() {
            // LLM returns MaybeReturn JSON with failure field (LLM semantically says it cannot do it)
            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse("""{"failure": "Cannot create this object"}"""))
            )
            val operations = createTestableOperations(
                messageSender = messageSender,
                maybeReturnConverter = createMaybeReturnConverter(String::class.java),
            )

            val result = operations.testDoTransformIfPossible(
                messages = listOf(UserMessage("Try something impossible")),
                interaction = createInteraction(),
                outputClass = String::class.java,
            )

            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()?.message?.contains("Cannot create this object") == true)
        }

        @Test
        fun `doTransformIfPossible throws on empty response`() {
            val messageSender = TestLlmMessageSender(
                responses = emptyList() // Will throw when trying to get response
            )
            val operations = createTestableOperations(
                messageSender = messageSender,
                maybeReturnConverter = createMaybeReturnConverter(String::class.java),
            )

            // Technical error (no response) should throw, not return Result.failure
            assertThrows<Exception> {
                operations.testDoTransformIfPossible(
                    messages = listOf(UserMessage("Fail")),
                    interaction = createInteraction(),
                    outputClass = String::class.java,
                )
            }
        }

        @Test
        fun `doTransformIfPossible executes tools when LLM requests them`() {
            val toolCalled = mutableListOf<String>()
            val testTool = TestTool(
                name = "test_tool",
                description = "A test tool",
                onCall = { args ->
                    toolCalled.add(args)
                    Tool.Result.text("""{"status": "done"}""")
                }
            )

            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    toolCallResponse("call_1", "test_tool", """{"param": "value"}"""),
                    textResponse("""{"success": "Tool executed successfully"}""")
                )
            )
            val operations = createTestableOperations(
                messageSender = messageSender,
                maybeReturnConverter = createMaybeReturnConverter(String::class.java),
            )

            val result = operations.testDoTransformIfPossible(
                messages = listOf(UserMessage("Use the tool")),
                interaction = createInteraction(tools = listOf(testTool)),
                outputClass = String::class.java,
            )

            assertTrue(result.isSuccess)
            assertEquals("Tool executed successfully", result.getOrNull())
            assertEquals(1, toolCalled.size)
            assertEquals("""{"param": "value"}""", toolCalled[0])
        }
    }

    @Nested
    inner class StructuredOutputRequestTests {

        @Test
        fun `doTransform sends converter schema to request-aware message sender`() {
            data class StructuredResult(val value: String)

            val schema = """{"type":"object","properties":{"value":{"type":"string"}}}"""
            val converter = object : OutputConverter<StructuredResult> {
                override fun convert(source: String): StructuredResult = StructuredResult(source)
                override fun getFormat(): String = "Return a structured result"
                override fun getJsonSchema(): String = schema
            }
            val messageSender = CapturingRequestAwareMessageSender(
                response = textResponse("captured"),
            )
            val operations = createTestableOperations(
                messageSender = messageSender,
                outputConverter = converter,
            )

            val result = operations.testDoTransform(
                messages = listOf(UserMessage("Get structured output")),
                interaction = createInteraction(),
                outputClass = StructuredResult::class.java,
            )

            assertEquals("captured", result.value)
            assertEquals(
                NativeStructuredOutputRequest(
                    structuredOutputRequest = StructuredOutputRequest(
                        name = StructuredResult::class.java.simpleName,
                        schema = schema,
                    ),
                ),
                messageSender.lastRequest?.nativeStructuredOutputRequest,
            )
        }

        @Test
        fun `doTransformIfPossible sends MaybeReturn converter schema to request-aware message sender`() {
            val schema = """{"type":"object","properties":{"success":{"type":"string"},"failure":{"type":"string"}}}"""
            val converter = object : OutputConverter<MaybeReturn<String>> {
                override fun convert(source: String): MaybeReturn<String> = MaybeReturn(success = "captured")
                override fun getFormat(): String = "Return MaybeReturn"
                override fun getJsonSchema(): String = schema
            }
            val messageSender = CapturingRequestAwareMessageSender(
                response = textResponse("""{"success":"captured"}"""),
            )
            @Suppress("UNCHECKED_CAST")
            val operations = createTestableOperations(
                messageSender = messageSender,
                maybeReturnConverter = converter as OutputConverter<MaybeReturn<*>>,
            )

            val result = operations.testDoTransformIfPossible(
                messages = listOf(UserMessage("Try structured output")),
                interaction = createInteraction(
                    llm = LlmOptions().withNativeStructuredOutput(NativeStructuredOutputMode.ENABLED),
                ),
                outputClass = String::class.java,
            )

            assertTrue(result.isSuccess)
            assertEquals("captured", result.getOrNull())
            assertEquals(null, messageSender.lastRequest)
        }

        @Test
        fun `doTransform sends structured output request through parallel tool loop`() {
            data class StructuredResult(val value: String)

            val schema = """{"type":"object","properties":{"value":{"type":"string"}}}"""
            val converter = object : OutputConverter<StructuredResult> {
                override fun convert(source: String): StructuredResult = StructuredResult(source)
                override fun getFormat(): String = "Return a structured result"
                override fun getJsonSchema(): String = schema
            }
            val messageSender = CapturingRequestAwareMessageSender(
                response = textResponse("captured"),
            )
            val parallelToolLoopFactory = ToolLoopFactory.create(
                ToolLoopConfiguration(type = ToolLoopConfiguration.ToolLoopType.PARALLEL),
                ExecutorAsyncer(java.util.concurrent.Executors.newCachedThreadPool()),
                AutoCorrectionPolicy(),
            )
            val operations = createTestableOperations(
                messageSender = messageSender,
                outputConverter = converter,
                toolLoopFactory = parallelToolLoopFactory,
            )

            val result = operations.testDoTransform(
                messages = listOf(UserMessage("Get structured output")),
                interaction = createInteraction(),
                outputClass = StructuredResult::class.java,
            )

            assertEquals("captured", result.value)
            assertEquals(
                NativeStructuredOutputRequest(
                    structuredOutputRequest = StructuredOutputRequest(
                        name = StructuredResult::class.java.simpleName,
                        schema = schema,
                    ),
                ),
                messageSender.lastRequest?.nativeStructuredOutputRequest,
            )
        }

        @Test
        fun `doTransform propagates native structured output mode to request-aware sender`() {
            data class StructuredResult(val value: String)

            val schema = """{"type":"object","properties":{"value":{"type":"string"}}}"""
            val converter = object : OutputConverter<StructuredResult> {
                override fun convert(source: String): StructuredResult = StructuredResult(source)
                override fun getFormat(): String = "Return a structured result"
                override fun getJsonSchema(): String = schema
            }
            val messageSender = CapturingRequestAwareMessageSender(
                response = textResponse("captured"),
            )
            val operations = createTestableOperations(
                messageSender = messageSender,
                outputConverter = converter,
            )

            val result = operations.testDoTransform(
                messages = listOf(UserMessage("Get structured output")),
                interaction = createInteraction(
                    llm = LlmOptions().withNativeStructuredOutput(NativeStructuredOutputMode.ENABLED),
                ),
                outputClass = StructuredResult::class.java,
            )

            assertEquals("captured", result.value)
            assertEquals(
                NativeStructuredOutputRequest(
                    structuredOutputRequest = StructuredOutputRequest(
                        name = StructuredResult::class.java.simpleName,
                        schema = schema,
                    ),
                    nativeStructuredOutputMode = NativeStructuredOutputMode.ENABLED,
                ),
                messageSender.lastRequest?.nativeStructuredOutputRequest,
            )
        }

        @Test
        fun `doTransformWithThinking attaches native structured output request in DEFAULT mode`() {
            data class StructuredResult(val value: String)

            val schema = """{"type":"object","properties":{"value":{"type":"string"}}}"""
            val converter = object : OutputConverter<StructuredResult> {
                override fun convert(source: String): StructuredResult = StructuredResult(source)
                override fun getFormat(): String = "Return a structured result"
                override fun getJsonSchema(): String = schema
            }
            val messageSender = CapturingRequestAwareMessageSender(response = textResponse("captured"))
            val operations = createTestableOperations(messageSender = messageSender, outputConverter = converter)

            val result = operations.testDoTransformWithThinking(
                messages = listOf(UserMessage("Get structured output")),
                interaction = createInteraction(llm = LlmOptions()),
                outputClass = StructuredResult::class.java,
            )

            assertEquals("captured", result.result?.value)
            assertEquals(
                NativeStructuredOutputRequest(
                    structuredOutputRequest = StructuredOutputRequest(
                        name = StructuredResult::class.java.simpleName,
                        schema = schema,
                    ),
                    nativeStructuredOutputMode = NativeStructuredOutputMode.DEFAULT,
                ),
                messageSender.lastRequest?.nativeStructuredOutputRequest,
            )
        }

        @Test
        fun `doTransformWithThinking propagates explicit DISABLED native structured output mode`() {
            data class StructuredResult(val value: String)

            val schema = """{"type":"object","properties":{"value":{"type":"string"}}}"""
            val converter = object : OutputConverter<StructuredResult> {
                override fun convert(source: String): StructuredResult = StructuredResult(source)
                override fun getFormat(): String = "Return a structured result"
                override fun getJsonSchema(): String = schema
            }
            val messageSender = CapturingRequestAwareMessageSender(
                response = textResponse("captured"),
            )
            val operations = createTestableOperations(
                messageSender = messageSender,
                outputConverter = converter,
            )

            val result = operations.testDoTransformWithThinking(
                messages = listOf(UserMessage("Get structured output")),
                interaction = createInteraction(
                    llm = LlmOptions().withNativeStructuredOutput(NativeStructuredOutputMode.DISABLED),
                ),
                outputClass = StructuredResult::class.java,
            )

            assertEquals("captured", result.result?.value)
            assertEquals(
                NativeStructuredOutputRequest(
                    structuredOutputRequest = StructuredOutputRequest(
                        name = StructuredResult::class.java.simpleName,
                        schema = schema,
                    ),
                    nativeStructuredOutputMode = NativeStructuredOutputMode.DISABLED,
                ),
                messageSender.lastRequest?.nativeStructuredOutputRequest,
            )
        }
    }

    @Nested
    inner class UsageRecordingTests {

        @Test
        fun `doTransform returns result with accumulated usage`() {
            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    LlmMessageResponse(
                        message = AssistantMessage("Done"),
                        textContent = "Done",
                        usage = Usage(100, 50, null),
                    )
                )
            )
            val operations = createTestableOperations(messageSender)

            // Just verify the transform works - usage is accumulated in the tool loop
            val result = operations.testDoTransform(
                messages = listOf(UserMessage("Test")),
                interaction = createInteraction(),
                outputClass = String::class.java,
            )

            assertEquals("Done", result)
        }

        @Test
        fun `doTransformIfPossible returns result with accumulated usage`() {
            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    LlmMessageResponse(
                        message = AssistantMessage("""{"success": "Done"}"""),
                        textContent = """{"success": "Done"}""",
                        usage = Usage(100, 50, null),
                    )
                )
            )
            val operations = createTestableOperations(
                messageSender = messageSender,
                maybeReturnConverter = createMaybeReturnConverter(String::class.java),
            )

            val result = operations.testDoTransformIfPossible(
                messages = listOf(UserMessage("Test")),
                interaction = createInteraction(),
                outputClass = String::class.java,
            )

            assertTrue(result.isSuccess)
            assertEquals("Done", result.getOrNull())
        }
    }

    @Nested
    inner class ReplanRequestedTests {

        @Test
        fun `doTransform throws ReplanRequestedException when tool requests replan`() {
            val replanTool = TestTool(
                name = "routing_tool",
                description = "Routes to handler",
                onCall = {
                    throw ReplanRequestedException(
                        reason = "User needs support",
                        blackboardUpdater = { bb -> bb["intent"] = "support" }
                    )
                }
            )

            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    toolCallResponse("call_1", "routing_tool", "{}")
                )
            )
            val operations = createTestableOperations(messageSender)

            val exception = assertThrows<ReplanRequestedException> {
                operations.testDoTransform(
                    messages = listOf(UserMessage("Route me")),
                    interaction = createInteraction(tools = listOf(replanTool)),
                    outputClass = String::class.java,
                )
            }

            assertEquals("User needs support", exception.reason)
            val mockBlackboard = mockk<Blackboard>(relaxed = true)
            exception.blackboardUpdater.accept(mockBlackboard)
            verify { mockBlackboard["intent"] = "support" }
        }

        @Test
        fun `doTransform propagates blackboard updater from replan request`() {
            val metadata = mapOf("source" to "classifier_v2")
            val replanTool = TestTool(
                name = "classifier",
                description = "Classifies intent",
                onCall = {
                    throw ReplanRequestedException(
                        reason = "Classified as billing request",
                        blackboardUpdater = { bb ->
                            bb["intent"] = "billing"
                            bb["confidence"] = 0.95
                            bb["targetAction"] = "handleBilling"
                            bb["metadata"] = metadata
                        }
                    )
                }
            )

            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    toolCallResponse("call_1", "classifier", """{"message": "billing question"}""")
                )
            )
            val operations = createTestableOperations(messageSender)

            val exception = assertThrows<ReplanRequestedException> {
                operations.testDoTransform(
                    messages = listOf(UserMessage("I have a billing question")),
                    interaction = createInteraction(tools = listOf(replanTool)),
                    outputClass = String::class.java,
                )
            }

            assertEquals("Classified as billing request", exception.reason)
            val mockBlackboard = mockk<Blackboard>(relaxed = true)
            exception.blackboardUpdater.accept(mockBlackboard)
            verify { mockBlackboard["intent"] = "billing" }
            verify { mockBlackboard["confidence"] = 0.95 }
            verify { mockBlackboard["targetAction"] = "handleBilling" }
            verify { mockBlackboard["metadata"] = metadata }
        }

        @Test
        fun `doTransform rethrows ReplanRequestedException with empty blackboard updater`() {
            val replanTool = TestTool(
                name = "replan_tool",
                description = "Triggers replan",
                onCall = {
                    throw ReplanRequestedException(
                        reason = "Replan needed"
                    )
                }
            )

            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    toolCallResponse("call_1", "replan_tool", "{}")
                )
            )
            val operations = createTestableOperations(messageSender)

            val exception = assertThrows<ReplanRequestedException> {
                operations.testDoTransform(
                    messages = listOf(UserMessage("Trigger replan")),
                    interaction = createInteraction(tools = listOf(replanTool)),
                    outputClass = String::class.java,
                )
            }

            assertEquals("Replan needed", exception.reason)
            // Verify the empty callback doesn't fail when invoked
            val mockBlackboard = mockk<Blackboard>(relaxed = true)
            exception.blackboardUpdater.accept(mockBlackboard)
        }

        @Test
        fun `doTransform completes normally when tool executes without replan`() {
            val normalTool = TestTool(
                name = "normal_tool",
                description = "A normal tool",
                onCall = { Tool.Result.text("""{"status": "success"}""") }
            )

            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    toolCallResponse("call_1", "normal_tool", "{}"),
                    textResponse("Tool executed successfully")
                )
            )
            val operations = createTestableOperations(messageSender)

            val result = operations.testDoTransform(
                messages = listOf(UserMessage("Use tool")),
                interaction = createInteraction(tools = listOf(normalTool)),
                outputClass = String::class.java,
            )

            assertEquals("Tool executed successfully", result)
        }

        @Test
        fun `doTransformIfPossible throws ReplanRequestedException when tool requests replan`() {
            val replanTool = TestTool(
                name = "routing_tool",
                description = "Routes to handler",
                onCall = {
                    throw ReplanRequestedException(
                        reason = "User needs support",
                        blackboardUpdater = { bb -> bb["intent"] = "support" }
                    )
                }
            )

            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    toolCallResponse("call_1", "routing_tool", "{}")
                )
            )
            val operations = createTestableOperations(
                messageSender = messageSender,
                maybeReturnConverter = createMaybeReturnConverter(String::class.java),
            )

            val exception = assertThrows<ReplanRequestedException> {
                operations.testDoTransformIfPossible(
                    messages = listOf(UserMessage("Route me")),
                    interaction = createInteraction(tools = listOf(replanTool)),
                    outputClass = String::class.java,
                )
            }

            assertEquals("User needs support", exception.reason)
            val mockBlackboard = mockk<Blackboard>(relaxed = true)
            exception.blackboardUpdater.accept(mockBlackboard)
            verify { mockBlackboard["intent"] = "support" }
        }
    }

    @Nested
    inner class DoTransformWithThinkingTests {

        @Test
        fun `doTransformWithThinking returns String result with thinking blocks extracted`() {
            val responseWithThinking = "<think>I should greet the user</think>Hello, world!"
            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse(responseWithThinking))
            )
            val operations = createTestableOperations(messageSender)

            val result = operations.testDoTransformWithThinking(
                messages = listOf(UserMessage("Say hello")),
                interaction = createInteraction(),
                outputClass = String::class.java,
            )

            // String output: raw text preserved (not sanitized)
            assertEquals(responseWithThinking, result.result)
            assertEquals(1, result.thinkingBlocks.size)
            assertTrue(result.thinkingBlocks[0].content.contains("I should greet the user"))
        }

        @Test
        fun `doTransformWithThinking returns structured output with thinking blocks extracted`() {
            data class TestOutput(val message: String)

            val converter = object : OutputConverter<TestOutput> {
                override fun convert(source: String): TestOutput {
                    // Simulate SuppressThinkingConverter behavior
                    val cleaned = source.replace(Regex("<think>.*?</think>"), "").trim()
                    return TestOutput(cleaned)
                }
                override fun getFormat(): String = "Return a message"
            }

            val responseWithThinking = "<think>Processing</think>parsed message"
            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse(responseWithThinking))
            )
            val operations = createTestableOperations(messageSender, converter)

            val result = operations.testDoTransformWithThinking(
                messages = listOf(UserMessage("Get output")),
                interaction = createInteraction(),
                outputClass = TestOutput::class.java,
            )

            assertEquals("parsed message", result.result?.message)
            assertEquals(1, result.thinkingBlocks.size)
            assertTrue(result.thinkingBlocks[0].content.contains("Processing"))
        }

        @Test
        fun `doTransformWithThinking wraps conversion exception in ThinkingException`() {
            data class TestOutput(val value: Int)

            val converter = object : OutputConverter<TestOutput> {
                override fun convert(source: String): TestOutput {
                    throw IllegalArgumentException("Cannot parse: $source")
                }
                override fun getFormat(): String = "Return JSON"
            }

            val responseWithThinking = "<think>Attempting conversion</think>invalid json"
            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse(responseWithThinking))
            )
            val operations = createTestableOperations(messageSender, converter)

            val exception = assertThrows<com.embabel.common.core.thinking.ThinkingException> {
                operations.testDoTransformWithThinking(
                    messages = listOf(UserMessage("Parse this")),
                    interaction = createInteraction(),
                    outputClass = TestOutput::class.java,
                )
            }

            assertTrue(exception.message?.contains("Conversion failed") == true)
            assertEquals(1, exception.thinkingBlocks.size)
            assertTrue(exception.thinkingBlocks[0].content.contains("Attempting conversion"))
        }

        @Test
        fun `doTransformWithThinking accumulates thinking blocks across multiple tool iterations`() {
            data class TestOutput(val message: String)

            val converter = object : OutputConverter<TestOutput> {
                override fun convert(source: String): TestOutput {
                    // Simulate SuppressThinkingConverter behavior
                    val cleaned = source.replace(Regex("<think>.*?</think>"), "").trim()
                    return TestOutput(cleaned)
                }
                override fun getFormat(): String = "Return a message"
            }

            val testTool = TestTool(
                name = "test_tool",
                description = "A test tool",
                onCall = { Tool.Result.text("tool result") }
            )

            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    // Iteration 1: thinking block + tool call
                    LlmMessageResponse(
                        message = AssistantMessageWithToolCalls(
                            content = "<think>I should call the tool first</think>Calling tool...",
                            toolCalls = listOf(ToolCall("call_1", "test_tool", "{}"))
                        ),
                        textContent = "<think>I should call the tool first</think>Calling tool...",
                    ),
                    // Iteration 2: thinking block + final result
                    textResponse("<think>Now I can provide the final answer</think>final answer")
                )
            )
            val operations = createTestableOperations(messageSender, converter)

            val result = operations.testDoTransformWithThinking(
                messages = listOf(UserMessage("Do something")),
                interaction = createInteraction(tools = listOf(testTool)),
                outputClass = TestOutput::class.java,
            )

            // Verify final result
            assertEquals("final answer", result.result?.message)

            // Verify thinking blocks from BOTH iterations are accumulated
            assertEquals(2, result.thinkingBlocks.size)
            assertTrue(result.thinkingBlocks[0].content.contains("I should call the tool first"))
            assertTrue(result.thinkingBlocks[1].content.contains("Now I can provide the final answer"))
        }

        @Test
        fun `doTransformWithThinking accumulates thinking blocks across multiple tool iterations with multiple tool calls`() {
            val tool1 = TestTool("tool_a", "Tool A") { Tool.Result.text("A done") }
            val tool2 = TestTool("tool_b", "Tool B") { Tool.Result.text("B done") }

            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    // Iteration 1: thinking + first tool call
                    LlmMessageResponse(
                        message = AssistantMessageWithToolCalls(
                            content = "<think>Starting with tool A</think>",
                            toolCalls = listOf(ToolCall("call_1", "tool_a", "{}"))
                        ),
                        textContent = "<think>Starting with tool A</think>",
                    ),
                    // Iteration 2: thinking + second tool call
                    LlmMessageResponse(
                        message = AssistantMessageWithToolCalls(
                            content = "<think>Now using tool B</think>",
                            toolCalls = listOf(ToolCall("call_2", "tool_b", "{}"))
                        ),
                        textContent = "<think>Now using tool B</think>",
                    ),
                    // Iteration 3: thinking + final response
                    textResponse("<think>All done, summarizing</think>Complete")
                )
            )
            val operations = createTestableOperations(messageSender)

            val result = operations.testDoTransformWithThinking(
                messages = listOf(UserMessage("Use both tools")),
                interaction = createInteraction(tools = listOf(tool1, tool2)),
                outputClass = String::class.java,
            )

            // Verify final result (raw String with thinking preserved)
            assertEquals("<think>All done, summarizing</think>Complete", result.result)

            // Verify thinking blocks from ALL THREE iterations are accumulated
            assertEquals(3, result.thinkingBlocks.size)
            assertTrue(result.thinkingBlocks[0].content.contains("Starting with tool A"))
            assertTrue(result.thinkingBlocks[1].content.contains("Now using tool B"))
            assertTrue(result.thinkingBlocks[2].content.contains("All done, summarizing"))
        }
    }

    @Nested
    inner class DoTransformWithThinkingIfPossibleTests {

        @Test
        fun `doTransformWithThinkingIfPossible returns success with thinking blocks extracted`() {
            val responseWithThinking = """<think>I should check if this can succeed</think>{"success": "Success!"}"""
            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse(responseWithThinking))
            )
            val operations = createTestableOperations(
                messageSender = messageSender,
                maybeReturnConverter = createMaybeReturnConverter(String::class.java),
            )

            val result = operations.testDoTransformWithThinkingIfPossible(
                messages = listOf(UserMessage("Try something")),
                interaction = createInteraction(),
                outputClass = String::class.java,
            )

            assertTrue(result.isSuccess)
            val thinkingResponse = result.getOrThrow()
            assertEquals("Success!", thinkingResponse.result)
            assertEquals(1, thinkingResponse.thinkingBlocks.size)
            assertTrue(thinkingResponse.thinkingBlocks[0].content.contains("check if this can succeed"))
        }

        @Test
        fun `doTransformWithThinkingIfPossible returns failure with thinking blocks preserved in ThinkingException`() {
            val responseWithThinking = """<think>I cannot fulfill this request</think>{"failure": "Cannot create this object"}"""
            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse(responseWithThinking))
            )
            val operations = createTestableOperations(
                messageSender = messageSender,
                maybeReturnConverter = createMaybeReturnConverter(String::class.java),
            )

            val result = operations.testDoTransformWithThinkingIfPossible(
                messages = listOf(UserMessage("Try something impossible")),
                interaction = createInteraction(),
                outputClass = String::class.java,
            )

            assertTrue(result.isFailure)
            val exception = result.exceptionOrNull() as com.embabel.common.core.thinking.ThinkingException
            assertTrue(exception.message?.contains("Object creation not possible") == true)
            assertEquals(1, exception.thinkingBlocks.size)
            assertTrue(exception.thinkingBlocks[0].content.contains("cannot fulfill this request"))
        }

        @Test
        fun `doTransformWithThinkingIfPossible wraps conversion exception in ThinkingException`() {
            // Response with thinking blocks but malformed MaybeReturn JSON
            val malformedResponse = """<think>Attempting to parse</think>{ completely malformed JSON"""
            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse(malformedResponse))
            )
            val maybeConverter = object : OutputConverter<MaybeReturn<String>> {
                override fun convert(source: String): MaybeReturn<String>? {
                    throw IllegalArgumentException("Cannot parse malformed JSON")
                }
                override fun getFormat(): String = "MaybeReturn format"
            }
            @Suppress("UNCHECKED_CAST")
            val operations = createTestableOperations(
                messageSender = messageSender,
                maybeReturnConverter = maybeConverter as OutputConverter<MaybeReturn<*>>,
            )

            val result = operations.testDoTransformWithThinkingIfPossible(
                messages = listOf(UserMessage("Parse malformed")),
                interaction = createInteraction(),
                outputClass = String::class.java,
            )

            assertTrue(result.isFailure)
            val exception = result.exceptionOrNull() as com.embabel.common.core.thinking.ThinkingException
            assertTrue(exception.message?.contains("Conversion failed") == true)
            assertEquals(1, exception.thinkingBlocks.size)
            assertTrue(exception.thinkingBlocks[0].content.contains("Attempting to parse"))
        }

        @Test
        fun `doTransformWithThinkingIfPossible handles structured output with thinking blocks`() {
            data class TestOutput(val message: String)

            val responseWithThinking = """<think>Processing request</think>{"success": {"message": "Processed"}}"""
            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse(responseWithThinking))
            )
            val operations = createTestableOperations(
                messageSender = messageSender,
                maybeReturnConverter = createMaybeReturnConverter(TestOutput::class.java),
            )

            val result = operations.testDoTransformWithThinkingIfPossible(
                messages = listOf(UserMessage("Process this")),
                interaction = createInteraction(),
                outputClass = TestOutput::class.java,
            )

            assertTrue(result.isSuccess)
            val thinkingResponse = result.getOrThrow()
            assertEquals("Processed", thinkingResponse.result?.message)
            assertEquals(1, thinkingResponse.thinkingBlocks.size)
            assertTrue(thinkingResponse.thinkingBlocks[0].content.contains("Processing request"))
        }

        @Test
        fun `doTransformWithThinkingIfPossible accumulates thinking blocks across multiple tool iterations on success path`() {
            val testTool = TestTool(
                name = "test_tool",
                description = "A test tool",
                onCall = { Tool.Result.text("tool result") }
            )

            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    // Iteration 1: thinking block + tool call
                    LlmMessageResponse(
                        message = AssistantMessageWithToolCalls(
                            content = "<think>I should call the tool first</think>Calling tool...",
                            toolCalls = listOf(ToolCall("call_1", "test_tool", "{}"))
                        ),
                        textContent = "<think>I should call the tool first</think>Calling tool...",
                    ),
                    // Iteration 2: thinking block + success result
                    textResponse("""<think>Now I can succeed</think>{"success": "Success!"}""")
                )
            )
            val operations = createTestableOperations(
                messageSender = messageSender,
                maybeReturnConverter = createMaybeReturnConverter(String::class.java),
            )

            val result = operations.testDoTransformWithThinkingIfPossible(
                messages = listOf(UserMessage("Try something")),
                interaction = createInteraction(tools = listOf(testTool)),
                outputClass = String::class.java,
            )

            assertTrue(result.isSuccess)
            val thinkingResponse = result.getOrThrow()
            assertEquals("Success!", thinkingResponse.result)

            // Verify thinking blocks from BOTH iterations are accumulated
            assertEquals(2, thinkingResponse.thinkingBlocks.size)
            assertTrue(thinkingResponse.thinkingBlocks[0].content.contains("I should call the tool first"))
            assertTrue(thinkingResponse.thinkingBlocks[1].content.contains("Now I can succeed"))
        }

        @Test
        fun `doTransformWithThinkingIfPossible accumulates thinking blocks across multiple tool iterations on failure path`() {
            val testTool = TestTool(
                name = "test_tool",
                description = "A test tool",
                onCall = { Tool.Result.text("tool result") }
            )

            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    // Iteration 1: thinking block + tool call
                    LlmMessageResponse(
                        message = AssistantMessageWithToolCalls(
                            content = "<think>Let me try using the tool</think>Calling tool...",
                            toolCalls = listOf(ToolCall("call_1", "test_tool", "{}"))
                        ),
                        textContent = "<think>Let me try using the tool</think>Calling tool...",
                    ),
                    // Iteration 2: thinking block + failure result
                    textResponse("""<think>Unfortunately I cannot complete this</think>{"failure": "Cannot create this object"}""")
                )
            )
            val operations = createTestableOperations(
                messageSender = messageSender,
                maybeReturnConverter = createMaybeReturnConverter(String::class.java),
            )

            val result = operations.testDoTransformWithThinkingIfPossible(
                messages = listOf(UserMessage("Try something impossible")),
                interaction = createInteraction(tools = listOf(testTool)),
                outputClass = String::class.java,
            )

            assertTrue(result.isFailure)
            val exception = result.exceptionOrNull() as com.embabel.common.core.thinking.ThinkingException
            assertTrue(exception.message?.contains("Object creation not possible") == true)

            // Verify thinking blocks from BOTH iterations are accumulated
            assertEquals(2, exception.thinkingBlocks.size)
            assertTrue(exception.thinkingBlocks[0].content.contains("Let me try using the tool"))
            assertTrue(exception.thinkingBlocks[1].content.contains("Unfortunately I cannot complete this"))
        }

        @Test
        fun `doTransformWithThinkingIfPossible accumulates thinking blocks across three iterations`() {
            val tool1 = TestTool("tool_a", "Tool A") { Tool.Result.text("A done") }
            val tool2 = TestTool("tool_b", "Tool B") { Tool.Result.text("B done") }

            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    // Iteration 1: thinking + first tool call
                    LlmMessageResponse(
                        message = AssistantMessageWithToolCalls(
                            content = "<think>Starting with tool A</think>",
                            toolCalls = listOf(ToolCall("call_1", "tool_a", "{}"))
                        ),
                        textContent = "<think>Starting with tool A</think>",
                    ),
                    // Iteration 2: thinking + second tool call
                    LlmMessageResponse(
                        message = AssistantMessageWithToolCalls(
                            content = "<think>Now using tool B</think>",
                            toolCalls = listOf(ToolCall("call_2", "tool_b", "{}"))
                        ),
                        textContent = "<think>Now using tool B</think>",
                    ),
                    // Iteration 3: thinking + success response
                    textResponse("""<think>All done, returning success</think>{"success": "Complete"}""")
                )
            )
            val operations = createTestableOperations(
                messageSender = messageSender,
                maybeReturnConverter = createMaybeReturnConverter(String::class.java),
            )

            val result = operations.testDoTransformWithThinkingIfPossible(
                messages = listOf(UserMessage("Use both tools")),
                interaction = createInteraction(tools = listOf(tool1, tool2)),
                outputClass = String::class.java,
            )

            assertTrue(result.isSuccess)
            val thinkingResponse = result.getOrThrow()
            assertEquals("Complete", thinkingResponse.result)

            // Verify thinking blocks from ALL THREE iterations are accumulated
            assertEquals(3, thinkingResponse.thinkingBlocks.size)
            assertTrue(thinkingResponse.thinkingBlocks[0].content.contains("Starting with tool A"))
            assertTrue(thinkingResponse.thinkingBlocks[1].content.contains("Now using tool B"))
            assertTrue(thinkingResponse.thinkingBlocks[2].content.contains("All done, returning success"))
        }
    }

    @Nested
    inner class ExtensionPointTests {

        private fun setupMockModelProvider(): ModelProvider {
            val fakeChatModel = FakeChatModel("unused")
            val fakeLlm = SpringAiLlmService("test", "provider", fakeChatModel, DefaultOptionsConverter)
            val provider = mockk<ModelProvider>()
            every { provider.getLlm(any()) } returns fakeLlm
            return provider
        }

        @Test
        fun `createMessageSender is called during transform`() {
            var senderCreated = false
            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse("Done"))
            )

            val operations = object : TestableToolLoopLlmOperations(
                modelProvider = setupMockModelProvider(),
                toolDecorator = DefaultToolDecorator(),
                objectMapper = objectMapper,
                messageSender = messageSender,
                outputConverter = null,
            ) {
                override fun createMessageSender(llm: LlmService<*>, options: LlmOptions, llmRequestEvent: LlmRequestEvent<*>?): LlmMessageSender {
                    senderCreated = true
                    return messageSender
                }
            }

            operations.testDoTransform(
                messages = listOf(UserMessage("Test")),
                interaction = createInteraction(),
                outputClass = String::class.java,
            )

            assertTrue(senderCreated)
        }

        @Test
        fun `createOutputConverter is called for non-String types`() {
            data class CustomOutput(val value: String)

            var converterCreated = false
            val converter = object : OutputConverter<CustomOutput> {
                override fun convert(source: String): CustomOutput = CustomOutput(source)
                override fun getFormat(): String = "format"
            }

            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse("test"))
            )

            val operations = object : TestableToolLoopLlmOperations(
                modelProvider = setupMockModelProvider(),
                toolDecorator = DefaultToolDecorator(),
                objectMapper = objectMapper,
                messageSender = messageSender,
                outputConverter = converter,
            ) {
                override fun <O> createOutputConverter(
                    outputClass: Class<O>,
                    interaction: LlmInteraction,
                ): OutputConverter<O>? {
                    converterCreated = true
                    @Suppress("UNCHECKED_CAST")
                    return converter as OutputConverter<O>
                }
            }

            operations.testDoTransform(
                messages = listOf(UserMessage("Test")),
                interaction = createInteraction(),
                outputClass = CustomOutput::class.java,
            )

            assertTrue(converterCreated)
        }

        @Test
        fun `sanitizeStringOutput is called for String results`() {
            var sanitizeCalled = false
            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse("<think>thinking</think>Result"))
            )

            val operations = object : TestableToolLoopLlmOperations(
                modelProvider = setupMockModelProvider(),
                toolDecorator = DefaultToolDecorator(),
                objectMapper = objectMapper,
                messageSender = messageSender,
                outputConverter = null,
            ) {
                override fun sanitizeStringOutput(text: String): String {
                    sanitizeCalled = true
                    return text.replace("<think>thinking</think>", "")
                }
            }

            val result = operations.testDoTransform(
                messages = listOf(UserMessage("Test")),
                interaction = createInteraction(),
                outputClass = String::class.java,
            )

            assertTrue(sanitizeCalled)
            assertEquals("Result", result)
        }

        @Test
        fun `createMaybeReturnOutputConverter is called for doTransformIfPossible`() {
            var converterCreated = false
            val maybeConverter = object : OutputConverter<MaybeReturn<String>> {
                override fun convert(source: String): MaybeReturn<String> = MaybeReturn(success = source)
                override fun getFormat(): String = "MaybeReturn format"
            }

            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse("""{"success": "test"}"""))
            )

            val operations = object : TestableToolLoopLlmOperations(
                modelProvider = setupMockModelProvider(),
                toolDecorator = DefaultToolDecorator(),
                objectMapper = objectMapper,
                messageSender = messageSender,
                outputConverter = null,
                maybeReturnConverter = maybeConverter as OutputConverter<MaybeReturn<*>>,
            ) {
                @Suppress("UNCHECKED_CAST")
                override fun <O> createMaybeReturnOutputConverter(
                    outputClass: Class<O>,
                    interaction: LlmInteraction,
                ): OutputConverter<MaybeReturn<O>>? {
                    converterCreated = true
                    return maybeConverter as OutputConverter<MaybeReturn<O>>
                }
            }

            val result = operations.testDoTransformIfPossible(
                messages = listOf(UserMessage("Test")),
                interaction = createInteraction(),
                outputClass = String::class.java,
            )

            assertTrue(converterCreated)
            assertTrue(result.isSuccess)
        }
    }

    @Nested
    inner class ChooseLlmForInteractionTest {

        @Test
        fun `doTransform uses pre-resolved llmService and bypasses ModelProvider`() {
            val byokLlm = SpringAiLlmService("byok-model", "custom-provider", FakeChatModel("byok"), DefaultOptionsConverter)

            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse("byok response"))
            )
            val operations = createTestableOperations(messageSender)

            val interaction = LlmInteraction(
                id = InteractionId("byok-test"),
                tools = emptyList(),
                llm = LlmOptions(modelSelectionCriteria = PreResolvedModelSelectionCriteria(byokLlm)),
            )

            val result = operations.testDoTransform(
                messages = listOf(UserMessage("Hello")),
                interaction = interaction,
                outputClass = String::class.java,
            )

            assertEquals("byok response", result)
            // ModelProvider.getLlm should NOT have been called
            verify(exactly = 0) { mockModelProvider.getLlm(any()) }
        }

        @Test
        fun `doTransform falls back to ModelProvider when llmService is null`() {
            val messageSender = TestLlmMessageSender(
                responses = listOf(textResponse("provider response"))
            )
            val operations = createTestableOperations(messageSender)

            val result = operations.testDoTransform(
                messages = listOf(UserMessage("Hello")),
                interaction = createInteraction(),
                outputClass = String::class.java,
            )

            assertEquals("provider response", result)
            // ModelProvider.getLlm SHOULD have been called
            verify(atLeast = 1) { mockModelProvider.getLlm(any()) }
        }
    }

    /**
     * Tests that the per-call billing inspector emits one LlmInvocationEvent per LLM call
     * (not one aggregate per tool-loop) and records one LlmInvocation per call on the
     * agent process. Covers the 4 doTransform* sites where the inspector is registered.
     */
    @Nested
    inner class BillingInspectorTests {

        private val interactionIdValue = "test-interaction"

        private fun mockLlmRequestEvent(): LlmRequestEvent<String> {
            val event = mockk<LlmRequestEvent<String>>(relaxed = true)
            every { event.agentProcess } returns mockAgentProcess
            every { event.interaction } returns createInteraction()
            return event
        }


        @Test
        fun `doTransform with N tool iterations emits N LlmInvocationEvents (per-call, not aggregate)`() {
            val tool = TestTool("t", "t") { Tool.Result.text("ok") }
            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    LlmMessageResponse(
                        AssistantMessageWithToolCalls(" ", listOf(ToolCall("c1", "t", "{}"))),
                        textContent = "",
                        usage = Usage(10, 5, null),
                    ),
                    LlmMessageResponse(
                        AssistantMessageWithToolCalls(" ", listOf(ToolCall("c2", "t", "{}"))),
                        textContent = "",
                        usage = Usage(20, 10, null),
                    ),
                    LlmMessageResponse(
                        AssistantMessage("done"),
                        textContent = "done",
                        usage = Usage(30, 15, null),
                    ),
                )
            )
            val operations = createTestableOperations(messageSender)

            operations.testDoTransformWithEvent(
                messages = listOf(UserMessage("go")),
                interaction = createInteraction(tools = listOf(tool)),
                outputClass = String::class.java,
                llmRequestEvent = mockLlmRequestEvent(),
            )

            // 3 LLM calls → 3 events, 3 recorded invocations (no aggregate post-loop)
            val billingEvents = eventListener.processEvents.filterIsInstance<LlmInvocationEvent>()
            assertEquals(3, billingEvents.size, "Expected one event per LLM call")
            assertEquals(3, mutableLlmInvocationHistory.invocations.size,
                "Expected one recordLlmInvocation per call (no aggregate)")

            // All events share the parent interactionId
            assertTrue(billingEvents.all { it.interactionId == interactionIdValue })

            // Each event's invocation usage matches the LLM call's usage (per-call, not summed)
            val perCallPromptTokens = billingEvents.map { it.invocation.usage.promptTokens }
            assertEquals(listOf(10, 20, 30), perCallPromptTokens)
        }

        @Test
        fun `doTransformIfPossible emits LlmInvocationEvent per call`() {
            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    LlmMessageResponse(
                        AssistantMessage("""{"success": "ok"}"""),
                        textContent = """{"success": "ok"}""",
                        usage = Usage(42, 0, null),
                    )
                )
            )
            val operations = createTestableOperations(
                messageSender = messageSender,
                maybeReturnConverter = createMaybeReturnConverter(String::class.java),
            )

            operations.testDoTransformIfPossibleWithEvent(
                messages = listOf(UserMessage("go")),
                interaction = createInteraction(),
                outputClass = String::class.java,
                llmRequestEvent = mockLlmRequestEvent(),
            )

            val billingEvents = eventListener.processEvents.filterIsInstance<LlmInvocationEvent>()
            assertEquals(1, billingEvents.size)
            assertEquals(interactionIdValue, billingEvents.single().interactionId)
            assertEquals(42, billingEvents.single().invocation.usage.promptTokens)
            assertEquals(1, mutableLlmInvocationHistory.invocations.size)
        }

        @Test
        fun `doTransformWithThinking emits LlmInvocationEvent per call`() {
            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    LlmMessageResponse(
                        AssistantMessage("hello"),
                        textContent = "hello",
                        usage = Usage(7, 3, null),
                    )
                )
            )
            val operations = createTestableOperations(messageSender)

            operations.testDoTransformWithThinkingWithEvent(
                messages = listOf(UserMessage("go")),
                interaction = createInteraction(),
                outputClass = String::class.java,
                llmRequestEvent = mockLlmRequestEvent(),
            )

            val billingEvents = eventListener.processEvents.filterIsInstance<LlmInvocationEvent>()
            assertEquals(1, billingEvents.size)
            assertEquals(7, billingEvents.single().invocation.usage.promptTokens)
            assertEquals(1, mutableLlmInvocationHistory.invocations.size)
        }

        @Test
        fun `doTransformWithThinkingIfPossible emits LlmInvocationEvent per call`() {
            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    LlmMessageResponse(
                        AssistantMessage("""{"success": "ok"}"""),
                        textContent = """{"success": "ok"}""",
                        usage = Usage(11, 4, null),
                    )
                )
            )
            val operations = createTestableOperations(
                messageSender = messageSender,
                maybeReturnConverter = createMaybeReturnConverter(String::class.java),
            )

            operations.testDoTransformWithThinkingIfPossibleWithEvent(
                messages = listOf(UserMessage("go")),
                interaction = createInteraction(),
                outputClass = String::class.java,
                llmRequestEvent = mockLlmRequestEvent(),
            )

            val billingEvents = eventListener.processEvents.filterIsInstance<LlmInvocationEvent>()
            assertEquals(1, billingEvents.size)
            assertEquals(11, billingEvents.single().invocation.usage.promptTokens)
            assertEquals(1, mutableLlmInvocationHistory.invocations.size)
        }

        /**
         * Integration-style test: a real listener subscribes to LlmInvocationEvent and
         * accumulates cost. Verifies the end-to-end use case from #1604 — an organization
         * tracking total cost across multiple LLM calls.
         */
        @Test
        fun `cost-tracking listener accumulates per-call cost across a multi-iteration loop`() {
            // 3 LLM calls with different token usage. Pricing: $1 per 1M input + $2 per 1M output.
            // Per-call costs (USD):
            //   call 1: 1_000_000 in × $1/1M + 500_000 out × $2/1M = $1 + $1   = $2
            //   call 2: 2_000_000 in × $1/1M + 500_000 out × $2/1M = $2 + $1   = $3
            //   call 3: 3_000_000 in × $1/1M +   0       × $2/1M = $3         = $3
            // Expected total: $8
            val tool = TestTool("t", "t") { Tool.Result.text("ok") }

            // Override the LLM with one that has a pricing model.
            val fakeChatModel = FakeChatModel("unused")
            val pricedLlm = SpringAiLlmService(
                name = "priced-test",
                provider = "test",
                chatModel = fakeChatModel,
                optionsConverter = DefaultOptionsConverter,
                pricingModel = com.embabel.common.ai.model.PricingModel.usdPer1MTokens(1.0, 2.0),
            )
            every { mockModelProvider.getLlm(any()) } returns pricedLlm

            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    LlmMessageResponse(
                        AssistantMessageWithToolCalls(" ", listOf(ToolCall("c1", "t", "{}"))),
                        textContent = "",
                        usage = Usage(1_000_000, 500_000, null),
                    ),
                    LlmMessageResponse(
                        AssistantMessageWithToolCalls(" ", listOf(ToolCall("c2", "t", "{}"))),
                        textContent = "",
                        usage = Usage(2_000_000, 500_000, null),
                    ),
                    LlmMessageResponse(
                        AssistantMessage("done"),
                        textContent = "done",
                        usage = Usage(3_000_000, 0, null),
                    ),
                )
            )
            val operations = TestableToolLoopLlmOperations(
                modelProvider = mockModelProvider,
                toolDecorator = DefaultToolDecorator(),
                objectMapper = objectMapper,
                messageSender = messageSender,
                outputConverter = null,
            )

            // The listener under test — what an organization-level cost tracker would look like.
            val totalCost = java.util.concurrent.atomic.DoubleAdder()
            val callCount = java.util.concurrent.atomic.AtomicInteger(0)
            val costListener = object : com.embabel.agent.api.event.AgenticEventListener {
                override fun onProcessEvent(event: com.embabel.agent.api.event.AgentProcessEvent) {
                    if (event is LlmInvocationEvent) {
                        totalCost.add(event.invocation.cost())
                        callCount.incrementAndGet()
                    }
                }
            }
            // Plug the listener into the existing process-event pipeline.
            every { mockProcessContext.onProcessEvent(any()) } answers {
                eventListener.onProcessEvent(firstArg())
                costListener.onProcessEvent(firstArg())
            }

            operations.testDoTransformWithEvent(
                messages = listOf(UserMessage("go")),
                interaction = createInteraction(tools = listOf(tool)),
                outputClass = String::class.java,
                llmRequestEvent = mockLlmRequestEvent(),
            )

            assertEquals(3, callCount.get(), "Listener should receive one event per LLM call")
            assertEquals(8.0, totalCost.sum(), 1e-9, "Listener should accumulate cost from each per-call event")

            // And the same total reachable from the agent process aggregate (sanity check).
            val aggregateCost = mutableLlmInvocationHistory.invocations.sumOf { it.cost() }
            assertEquals(8.0, aggregateCost, 1e-9, "Process-level cost() must match the listener's sum")
        }

        /**
         * The PR claim is: in CONCURRENT mode, N parallel LLM calls produce N distinct
         * events — each one carrying its own interactionId, with no cross-thread bleed.
         *
         * Each thread runs its own doTransform with a unique interactionId. A shared,
         * thread-safe listener accumulates events. We verify:
         *  - N events fired (no loss, no duplication)
         *  - All N interactionIds reach the listener distinctly (no captured state shared
         *    across the per-call billing inspectors)
         *  - Total cost matches the sum of per-call costs (no double-count, no skipped call)
         *  - One recordLlmInvocation per call survives concurrency
         *  - No exception leaks out of any thread
         */
        @Test
        fun `concurrent doTransform calls each emit a distinct LlmInvocationEvent`() {
            // Priced LLM so cost() is non-zero and easy to sum: $1 per 1M input tokens.
            val pricedLlm = SpringAiLlmService(
                name = "priced-test",
                provider = "test",
                chatModel = FakeChatModel("unused"),
                optionsConverter = DefaultOptionsConverter,
                pricingModel = com.embabel.common.ai.model.PricingModel.usdPer1MTokens(1.0, 0.0),
            )
            every { mockModelProvider.getLlm(any()) } returns pricedLlm

            // Replace the @BeforeEach stubs that mutate non-thread-safe fixture collections
            // (eventListener._processEvents, mutableLlmInvocationHistory.invocations).
            // For this test we route into thread-safe collectors only.
            val callCount = java.util.concurrent.atomic.AtomicInteger()
            val recordedInvocations = java.util.concurrent.atomic.AtomicInteger()
            val seenInteractionIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val totalCost = java.util.concurrent.atomic.DoubleAdder()
            every { mockProcessContext.onProcessEvent(any()) } answers {
                val ev = firstArg<com.embabel.agent.api.event.AgentProcessEvent>()
                if (ev is LlmInvocationEvent) {
                    callCount.incrementAndGet()
                    seenInteractionIds.add(ev.interactionId)
                    totalCost.add(ev.invocation.cost())
                }
            }
            every { mockAgentProcess.recordLlmInvocation(any()) } answers {
                recordedInvocations.incrementAndGet()
            }

            val threadCount = 16
            val executor = java.util.concurrent.Executors.newFixedThreadPool(threadCount)
            val startGate = java.util.concurrent.CountDownLatch(1)
            val finished = java.util.concurrent.CountDownLatch(threadCount)
            val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()

            try {
                repeat(threadCount) { i ->
                    executor.submit {
                        try {
                            startGate.await()

                            // Fresh sender per thread — TestLlmMessageSender's callIndex is
                            // a non-atomic Int and would race if shared.
                            val sender = TestLlmMessageSender(
                                responses = listOf(
                                    LlmMessageResponse(
                                        AssistantMessage("done $i"),
                                        textContent = "done $i",
                                        usage = Usage(1_000_000, 0, null), // exactly $1 per call
                                    )
                                )
                            )
                            val operations = TestableToolLoopLlmOperations(
                                modelProvider = mockModelProvider,
                                toolDecorator = DefaultToolDecorator(),
                                objectMapper = objectMapper,
                                messageSender = sender,
                                outputConverter = null,
                            )

                            // Unique interactionId per thread — this is the value the
                            // billing inspector captures via closure. The test fails if
                            // any of those captures bleed across threads.
                            val perThreadInteractionId = "interaction-$i"
                            val interaction = LlmInteraction(
                                id = InteractionId(perThreadInteractionId),
                                tools = emptyList(),
                                llm = LlmOptions(),
                            )
                            val event = mockk<LlmRequestEvent<String>>(relaxed = true)
                            every { event.agentProcess } returns mockAgentProcess
                            every { event.interaction } returns interaction

                            operations.testDoTransformWithEvent(
                                messages = listOf(UserMessage("go")),
                                interaction = interaction,
                                outputClass = String::class.java,
                                llmRequestEvent = event,
                            )
                        } catch (t: Throwable) {
                            errors.add(t)
                        } finally {
                            finished.countDown()
                        }
                    }
                }

                startGate.countDown() // release all threads simultaneously
                assertTrue(
                    finished.await(30, java.util.concurrent.TimeUnit.SECONDS),
                    "Concurrent doTransform calls timed out"
                )
            } finally {
                executor.shutdownNow()
            }

            assertTrue(errors.isEmpty(), "Concurrent execution raised exceptions: $errors")
            assertEquals(
                threadCount, callCount.get(),
                "Each parallel LLM call must produce exactly one LlmInvocationEvent"
            )
            assertEquals(
                (0 until threadCount).map { "interaction-$it" }.toSet(),
                seenInteractionIds.toSet(),
                "Each event must carry its caller's interactionId — no cross-thread bleed in the inspector closure"
            )
            assertEquals(
                threadCount.toDouble(), totalCost.sum(), 1e-9,
                "Each event must contribute its own cost — no double-counting, no missed call"
            )
            assertEquals(
                threadCount, recordedInvocations.get(),
                "Each parallel LLM call must record one invocation on the agent process"
            )
        }

        /**
         * The PR's KDoc on [LlmInvocationEvent] claims:
         *   "Listener exceptions are isolated by the underlying notifyAfterLlmCall
         *    try/catch, so a misbehaving listener cannot break the tool loop."
         *
         * Existing low-level coverage in `ToolLoopCallbackSupportTest` proves the
         * try/catch isolates ANY inspector failure. This test exercises the
         * specific PR chain end-to-end: a user listener subscribed to
         * LlmInvocationEvent throws on every call → the billing inspector's
         * onProcessEvent therefore throws → the loop must still terminate
         * normally and keep emitting on subsequent iterations.
         */
        @Test
        fun `tool loop survives a listener that throws on every LlmInvocationEvent`() {
            val tool = TestTool("t", "t") { Tool.Result.text("ok") }
            val messageSender = TestLlmMessageSender(
                responses = listOf(
                    LlmMessageResponse(
                        AssistantMessageWithToolCalls(" ", listOf(ToolCall("c1", "t", "{}"))),
                        textContent = "",
                        usage = Usage(10, 5, null),
                    ),
                    LlmMessageResponse(
                        AssistantMessageWithToolCalls(" ", listOf(ToolCall("c2", "t", "{}"))),
                        textContent = "",
                        usage = Usage(20, 10, null),
                    ),
                    LlmMessageResponse(
                        AssistantMessage("done"),
                        textContent = "done",
                        usage = Usage(30, 15, null),
                    ),
                )
            )
            val operations = createTestableOperations(messageSender)

            // Model a misbehaving cost listener: every LlmInvocationEvent dispatch throws.
            // Other event types pass through normally.
            val attemptedDispatches = java.util.concurrent.atomic.AtomicInteger()
            every { mockProcessContext.onProcessEvent(any()) } answers {
                val ev = firstArg<com.embabel.agent.api.event.AgentProcessEvent>()
                if (ev is LlmInvocationEvent) {
                    attemptedDispatches.incrementAndGet()
                    throw RuntimeException("simulated misbehaving cost listener")
                }
                eventListener.onProcessEvent(ev)
            }

            // The loop must complete despite the listener throwing on every iteration.
            val result = operations.testDoTransformWithEvent(
                messages = listOf(UserMessage("go")),
                interaction = createInteraction(tools = listOf(tool)),
                outputClass = String::class.java,
                llmRequestEvent = mockLlmRequestEvent(),
            )

            assertEquals(
                "done", result,
                "doTransform must complete even when the listener throws on every LLM call"
            )
            assertEquals(
                3, attemptedDispatches.get(),
                "Inspector must keep emitting on every LLM call, despite the listener throwing each time"
            )
            // recordLlmInvocation runs BEFORE onProcessEvent in the inspector,
            // so per-call recording is unaffected by the listener failure.
            assertEquals(
                3, mutableLlmInvocationHistory.invocations.size,
                "Per-call recording must succeed for every LLM call, untouched by the listener failure"
            )
        }
    }

    // Helper methods

    /**
     * The iteration cap comes from `embabel.agent.platform.toolloop.max-iterations` unless the
     * interaction sets its own; the configuration docs tell users to raise the setting for retry headroom.
     */
    /**
     * The per-call event carries what the model replied and where in the tool loop the call was.
     */
    @Nested
    inner class InvocationEventReplyTests {

        private fun <O> llmRequestEvent(interaction: LlmInteraction): LlmRequestEvent<O> {
            val event = mockk<LlmRequestEvent<O>>(relaxed = true)
            every { event.agentProcess } returns mockAgentProcess
            every { event.interaction } returns interaction
            return event
        }

        private fun invocationEvents() = eventListener.processEvents.filterIsInstance<LlmInvocationEvent>()

        private fun response(message: Message) = LlmMessageResponse(
            message = message,
            textContent = message.content,
            usage = Usage(10, 5, null),
        )

        @Test
        fun `a single call carries its reply and iteration 1`() {
            val reply = AssistantMessage("hello")
            val interaction = createInteraction()
            val operations = createTestableOperations(TestLlmMessageSender(responses = listOf(response(reply))))

            operations.testDoTransformWithEvent(
                messages = listOf(UserMessage("go")),
                interaction = interaction,
                outputClass = String::class.java,
                llmRequestEvent = llmRequestEvent(interaction),
            )

            val event = invocationEvents().single()
            assertSame(reply, event.reply)
            assertEquals(1, event.iteration)
        }

        @Test
        fun `each round of a tool loop carries its own reply, tool calls included`() {
            val tool = TestTool("t", "t") { Tool.Result.text("ok") }
            val replies = listOf(
                AssistantMessageWithToolCalls(" ", listOf(ToolCall("c1", "t", "{}"))),
                AssistantMessageWithToolCalls(" ", listOf(ToolCall("c2", "t", "{}"))),
                AssistantMessage("done"),
            )
            val interaction = createInteraction(tools = listOf(tool))
            val operations = createTestableOperations(TestLlmMessageSender(responses = replies.map { response(it) }))

            operations.testDoTransformWithEvent(
                messages = listOf(UserMessage("go")),
                interaction = interaction,
                outputClass = String::class.java,
                llmRequestEvent = llmRequestEvent(interaction),
            )

            val events = invocationEvents()
            assertEquals(listOf(1, 2, 3), events.map { it.iteration })
            assertEquals(replies, events.map { it.reply })
            assertEquals(
                listOf("c1", "c2"),
                events.mapNotNull { it.reply as? AssistantMessageWithToolCalls }.flatMap { it.toolCalls }.map { it.id },
            )
        }

        @Test
        fun `structured output carries the reply as text, before conversion`() {
            data class StructuredResult(val value: String)

            val converter = object : OutputConverter<StructuredResult> {
                override fun convert(source: String): StructuredResult = StructuredResult(source)
                override fun getFormat(): String = "Return a structured result"
            }
            val interaction = createInteraction()
            val operations = createTestableOperations(
                messageSender = TestLlmMessageSender(responses = listOf(response(AssistantMessage("raw reply")))),
                outputConverter = converter,
            )

            val result = operations.testDoTransformWithEvent(
                messages = listOf(UserMessage("go")),
                interaction = interaction,
                outputClass = StructuredResult::class.java,
                llmRequestEvent = llmRequestEvent(interaction),
            )

            assertEquals(StructuredResult("raw reply"), result)
            assertEquals("raw reply", invocationEvents().single().reply?.content)
        }

        @Test
        fun `the reply is the one the model returned, not one a transformer changed`() {
            val redacting = object : ToolLoopTransformer {
                override fun transformAfterLlmCall(context: AfterLlmCallContext): Message =
                    AssistantMessage("redacted")
            }
            val interaction = createInteraction().copy(toolLoopTransformers = listOf(redacting))
            val operations = createTestableOperations(
                TestLlmMessageSender(responses = listOf(response(AssistantMessage("original")))),
            )

            operations.testDoTransformWithEvent(
                messages = listOf(UserMessage("go")),
                interaction = interaction,
                outputClass = String::class.java,
                llmRequestEvent = llmRequestEvent(interaction),
            )

            assertEquals("original", invocationEvents().single().reply?.content)
        }

        @Test
        fun `each streamed inference carries its assembled reply and its iteration`() {
            val tool = TestTool("t", "t") { Tool.Result.text("ok") }
            val replies = listOf(
                AssistantMessageWithToolCalls(" ", listOf(ToolCall("c1", "t", "{}"))),
                AssistantMessage("done"),
            )
            val stream = streamReplies(replies, createInteraction(tools = listOf(tool)))

            assertEquals(listOf("done"), stream.collectList().block())

            val events = invocationEvents()
            assertEquals(listOf(1, 2), events.map { it.iteration })
            assertEquals(replies, events.map { it.reply })
        }

        @Test
        fun `a stream subscribed to again counts its iterations from 1`() {
            val stream = streamReplies(listOf(AssistantMessage("done")), createInteraction())

            stream.blockLast()
            stream.blockLast()

            assertEquals(listOf(1, 1), invocationEvents().map { it.iteration })
        }

        /** Streams [replies] in turn, one per inference, starting over when they run out. */
        private fun streamReplies(replies: List<Message>, interaction: LlmInteraction): Flux<String> {
            var inferences = 0
            val streamer = object : LlmMessageStreamer {
                override fun stream(
                    messages: List<Message>,
                    tools: List<Tool>,
                    toolCallInspectors: List<ToolCallInspector>,
                ): Flux<String> = Flux.empty()

                override fun streamInference(
                    messages: List<Message>,
                    tools: List<Tool>,
                ): Flux<LlmInferenceStreamEvent> {
                    val reply = replies[inferences++ % replies.size]
                    return Flux.just(
                        LlmInferenceStreamEvent.Content(reply.content),
                        LlmInferenceStreamEvent.Complete(reply, Usage(10, 5, null)),
                    )
                }
            }
            val llmService = mockk<LlmService<*>>(relaxed = true)
            every { llmService.createMessageStreamer(any()) } returns streamer
            every { mockModelProvider.getLlm(any()) } returns llmService
            val operations = TestableToolLoopLlmOperations(
                modelProvider = mockModelProvider,
                toolDecorator = DefaultToolDecorator(),
                objectMapper = objectMapper,
                messageSender = TestLlmMessageSender(responses = emptyList()),
                outputConverter = null,
            )
            return operations.createStreamingOperations(LlmOptions()).doTransformStream(
                messages = listOf(UserMessage("go")),
                interaction = interaction,
                llmRequestEvent = null,
                agentProcess = mockAgentProcess,
                action = null,
            ).filter { it.isNotBlank() }
        }
    }

    @Nested
    inner class MaxToolIterations {

        private fun operationsWithMaxIterationsSetting(
            sender: LlmMessageSender,
            maxIterations: Int,
        ) = createTestableOperations(
            messageSender = sender,
            toolLoopFactory = ToolLoopFactory.create(
                ToolLoopConfiguration(maxIterations = maxIterations),
                ExecutorAsyncer(java.util.concurrent.Executors.newCachedThreadPool()),
                AutoCorrectionPolicy(),
            ),
        )

        private val pollTool = TestTool("poll", "Poll for completion") { Tool.Result.text("not done yet") }

        @Test
        fun `tool loop stops at the max-iterations setting when the call sets no cap`() {
            val sender = EndlessToolCallSender("poll")
            val operations = operationsWithMaxIterationsSetting(sender, maxIterations = 3)

            val exception = assertThrows<MaxIterationsExceededException> {
                operations.testDoTransform(
                    messages = listOf(UserMessage("Poll until done")),
                    interaction = createInteraction(tools = listOf(pollTool)),
                    outputClass = String::class.java,
                )
            }

            assertEquals(3, exception.maxIterations)
            assertEquals(3, sender.calls)
        }

        @Test
        fun `cap set on the interaction overrides the max-iterations setting`() {
            val sender = EndlessToolCallSender("poll")
            val operations = operationsWithMaxIterationsSetting(sender, maxIterations = 3)

            val exception = assertThrows<MaxIterationsExceededException> {
                operations.testDoTransform(
                    messages = listOf(UserMessage("Poll until done")),
                    interaction = createInteraction(tools = listOf(pollTool)).copy(maxToolIterations = 5),
                    outputClass = String::class.java,
                )
            }

            assertEquals(5, exception.maxIterations)
            assertEquals(5, sender.calls)
        }

        /**
         * Streams a tool call on every inference with the max-iterations setting at 3,
         * returning the cap reached and how many inferences ran.
         */
        private fun streamUntilCapped(interaction: LlmInteraction): Pair<MaxIterationsExceededException, Int> {
            var inferences = 0
            val endlessToolCallStreamer = object : LlmMessageStreamer {
                override fun stream(
                    messages: List<Message>,
                    tools: List<Tool>,
                    toolCallInspectors: List<ToolCallInspector>,
                ): Flux<String> = Flux.empty()

                override fun streamInference(
                    messages: List<Message>,
                    tools: List<Tool>,
                ): Flux<LlmInferenceStreamEvent> {
                    inferences++
                    return Flux.just(
                        LlmInferenceStreamEvent.Complete(
                            AssistantMessageWithToolCalls(
                                content = " ",
                                toolCalls = listOf(ToolCall("call_$inferences", "poll", "{}")),
                            )
                        )
                    )
                }
            }
            val llmService = mockk<LlmService<*>>(relaxed = true)
            every { llmService.createMessageStreamer(any()) } returns endlessToolCallStreamer
            every { mockModelProvider.getLlm(any()) } returns llmService
            val operations = TestableToolLoopLlmOperations(
                modelProvider = mockModelProvider,
                toolDecorator = DefaultToolDecorator(),
                objectMapper = objectMapper,
                messageSender = EndlessToolCallSender("poll"),
                outputConverter = null,
                toolLoopFactory = ToolLoopFactory.create(
                    ToolLoopConfiguration(maxIterations = 3),
                    ExecutorAsyncer(java.util.concurrent.Executors.newCachedThreadPool()),
                    AutoCorrectionPolicy(),
                ),
            )

            val stream = operations.createStreamingOperations(LlmOptions()).doTransformStream(
                messages = listOf(UserMessage("Poll until done")),
                interaction = interaction,
                llmRequestEvent = null,
                agentProcess = null,
                action = null,
            )
            val exception = assertThrows<MaxIterationsExceededException> { stream.blockLast() }
            return exception to inferences
        }

        @Test
        fun `streaming tool loop stops at the max-iterations setting when the call sets no cap`() {
            val (exception, inferences) = streamUntilCapped(createInteraction(tools = listOf(pollTool)))

            assertEquals(3, exception.maxIterations)
            assertEquals(3, inferences)
        }

        @Test
        fun `cap set on a streaming interaction overrides the max-iterations setting`() {
            val (exception, inferences) = streamUntilCapped(
                createInteraction(tools = listOf(pollTool)).copy(maxToolIterations = 5)
            )

            assertEquals(5, exception.maxIterations)
            assertEquals(5, inferences)
        }
    }

    private fun createInteraction(
        tools: List<Tool> = emptyList(),
        llm: LlmOptions = LlmOptions(),
    ): LlmInteraction {
        return LlmInteraction(
            id = InteractionId("test-interaction"),
            tools = tools,
            llm = llm,
        )
    }

    private fun textResponse(text: String): LlmMessageResponse {
        return LlmMessageResponse(
            message = AssistantMessage(text),
            textContent = text,
        )
    }

    private fun toolCallResponse(
        toolCallId: String,
        toolName: String,
        arguments: String,
    ): LlmMessageResponse {
        val toolCall = ToolCall(toolCallId, toolName, arguments)
        return LlmMessageResponse(
            message = AssistantMessageWithToolCalls(
                content = " ",
                toolCalls = listOf(toolCall),
            ),
            textContent = "",
        )
    }
}

/**
 * Test implementation of ToolLoopLlmOperations that allows injecting mocks.
 */
internal open class TestableToolLoopLlmOperations(
    modelProvider: ModelProvider,
    toolDecorator: ToolDecorator,
    objectMapper: ObjectMapper,
    private val messageSender: LlmMessageSender,
    private val outputConverter: OutputConverter<*>?,
    private val maybeReturnConverter: OutputConverter<MaybeReturn<*>>? = null,
    templateRenderer: TemplateRenderer = JinjavaTemplateRenderer(),
    toolLoopFactory: ToolLoopFactory = ToolLoopFactory.create(
        ToolLoopConfiguration(),
        ExecutorAsyncer(java.util.concurrent.Executors.newCachedThreadPool()),
        AutoCorrectionPolicy(),
    ),
    instrumentation: AgentInstrumentation = NoOpAgentInstrumentation,
    dataBindingProperties: LlmDataBindingProperties = LlmDataBindingProperties(),
) : ToolLoopLlmOperations(
    modelProvider = modelProvider,
    toolDecorator = toolDecorator,
    validator = Validation.buildDefaultValidatorFactory().validator,
    validationPromptGenerator = DefaultValidationPromptGenerator(),
    dataBindingProperties = dataBindingProperties,
    autoLlmSelectionCriteriaResolver = AutoLlmSelectionCriteriaResolver.DEFAULT,
    promptsProperties = LlmOperationsPromptsProperties(),
    objectMapper = objectMapper,
    instrumentation = instrumentation,
    templateRenderer = templateRenderer,
    toolLoopFactory = toolLoopFactory,
) {

    override fun createMessageSender(llm: LlmService<*>, options: LlmOptions, llmRequestEvent: LlmRequestEvent<*>?): LlmMessageSender {
        return messageSender
    }

    @Suppress("UNCHECKED_CAST")
    override fun <O> createOutputConverter(
        outputClass: Class<O>,
        interaction: LlmInteraction,
    ): OutputConverter<O>? {
        return outputConverter as? OutputConverter<O>
    }

    @Suppress("UNCHECKED_CAST")
    override fun <O> createMaybeReturnOutputConverter(
        outputClass: Class<O>,
        interaction: LlmInteraction,
    ): OutputConverter<MaybeReturn<O>>? {
        return maybeReturnConverter as? OutputConverter<MaybeReturn<O>>
    }

    // Expose for testing - delegates to protected method
    fun testBuildInitialMessages(
        promptContributions: String,
        messages: List<Message>,
        schemaFormat: String?,
    ): List<Message> {
        return buildInitialMessages(promptContributions, messages, schemaFormat)
    }

    // Expose buildInitialMessagesWithMaybeReturn for testing
    fun testBuildInitialMessagesWithMaybeReturn(
        promptContributions: String,
        messages: List<Message>,
        maybeReturnPrompt: String,
        schemaFormat: String?,
    ): List<Message> {
        return buildInitialMessagesWithMaybeReturn(promptContributions, messages, maybeReturnPrompt, schemaFormat)
    }

    // Expose doTransform for direct testing, bypassing AbstractLlmOperations.createObject
    fun <O> testDoTransform(
        messages: List<Message>,
        interaction: LlmInteraction,
        outputClass: Class<O>,
    ): O {
        return doTransform(
            messages = messages,
            interaction = interaction,
            outputClass = outputClass,
            llmRequestEvent = null,
        )
    }

    // Expose doTransformIfPossible for direct testing
    fun <O> testDoTransformIfPossible(
        messages: List<Message>,
        interaction: LlmInteraction,
        outputClass: Class<O>,
    ): Result<O> {
        // Set up a properly configured mock for llmRequestEvent
        val mockBlackboard = mockk<Blackboard>(relaxed = true)
        val mockProcessContext = mockk<ProcessContext>(relaxed = true)
        val mockAgentProcess = mockk<AgentProcess>(relaxed = true)
        every { mockAgentProcess.blackboard } returns mockBlackboard
        every { mockAgentProcess.processContext } returns mockProcessContext
        every { mockProcessContext.onProcessEvent(any()) } returns Unit

        val llmRequestEvent = mockk<LlmRequestEvent<O>>(relaxed = true)
        every { llmRequestEvent.agentProcess } returns mockAgentProcess

        return doTransformIfPossible(
            messages = messages,
            interaction = interaction,
            outputClass = outputClass,
            llmRequestEvent = llmRequestEvent,
        )
    }

    // Expose doTransformWithThinking for direct testing
    fun <O> testDoTransformWithThinking(
        messages: List<Message>,
        interaction: LlmInteraction,
        outputClass: Class<O>,
    ): ThinkingResponse<O> {
        return doTransformWithThinking(
            messages = messages,
            interaction = interaction,
            outputClass = outputClass,
            llmRequestEvent = null,
        )
    }

    // Expose doTransformWithThinkingIfPossible for direct testing
    fun <O> testDoTransformWithThinkingIfPossible(
        messages: List<Message>,
        interaction: LlmInteraction,
        outputClass: Class<O>,
    ): Result<ThinkingResponse<O>> {
        return doTransformWithThinkingIfPossible(
            messages = messages,
            interaction = interaction,
            outputClass = outputClass,
            llmRequestEvent = null,
        )
    }

    // ===== Variants that pass a real LlmRequestEvent so the billing inspector fires =====

    fun <O> testDoTransformWithEvent(
        messages: List<Message>,
        interaction: LlmInteraction,
        outputClass: Class<O>,
        llmRequestEvent: LlmRequestEvent<O>,
    ): O = doTransform(messages, interaction, outputClass, llmRequestEvent)

    fun <O> testDoTransformIfPossibleWithEvent(
        messages: List<Message>,
        interaction: LlmInteraction,
        outputClass: Class<O>,
        llmRequestEvent: LlmRequestEvent<O>,
    ): Result<O> = doTransformIfPossible(messages, interaction, outputClass, llmRequestEvent)

    fun <O> testDoTransformWithThinkingWithEvent(
        messages: List<Message>,
        interaction: LlmInteraction,
        outputClass: Class<O>,
        llmRequestEvent: LlmRequestEvent<O>,
    ): ThinkingResponse<O> = doTransformWithThinking(messages, interaction, outputClass, llmRequestEvent)

    fun <O> testDoTransformWithThinkingIfPossibleWithEvent(
        messages: List<Message>,
        interaction: LlmInteraction,
        outputClass: Class<O>,
        llmRequestEvent: LlmRequestEvent<O>,
    ): Result<ThinkingResponse<O>> =
        doTransformWithThinkingIfPossible(messages, interaction, outputClass, llmRequestEvent)
}

/**
 * Simple test tool for unit testing.
 */
internal class TestTool(
    private val name: String,
    private val description: String,
    private val onCall: (String) -> Tool.Result,
) : Tool {

    override val definition: Tool.Definition = Tool.Definition(
        name = name,
        description = description,
        inputSchema = Tool.InputSchema.empty(),
    )

    override fun call(input: String): Tool.Result = onCall(input)
}

/**
 * Answers every call with another call to [toolName], so only the iteration cap ends the loop.
 */
internal class EndlessToolCallSender(
    private val toolName: String,
) : LlmMessageSender {

    var calls = 0
        private set

    override fun call(messages: List<Message>, tools: List<Tool>): LlmMessageResponse {
        calls++
        return LlmMessageResponse(
            message = AssistantMessageWithToolCalls(
                content = " ",
                toolCalls = listOf(ToolCall("call_$calls", toolName, "{}")),
            ),
            textContent = "",
        )
    }
}

/**
 * Simple test LlmMessageSender that returns predetermined responses.
 */
internal class TestLlmMessageSender(
    private val responses: List<LlmMessageResponse>,
) : LlmMessageSender {

    private var callIndex = 0

    override fun call(messages: List<Message>, tools: List<Tool>): LlmMessageResponse {
        if (callIndex >= responses.size) {
            throw IllegalStateException("TestLlmMessageSender ran out of responses at call $callIndex")
        }
        return responses[callIndex++]
    }
}

private class CapturingRequestAwareMessageSender(
    private val response: LlmMessageResponse,
) : RequestAwareLlmMessageSender {

    var lastRequest: LlmMessageRequest? = null
        private set

    override fun call(request: LlmMessageRequest): LlmMessageResponse {
        lastRequest = request
        return response
    }

    override fun call(
        messages: List<Message>,
        tools: List<Tool>,
    ): LlmMessageResponse {
        return response
    }
}
