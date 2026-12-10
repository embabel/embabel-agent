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
package com.embabel.agent.api.common.support

import com.embabel.agent.api.annotation.support.Wumpus
import com.embabel.agent.api.common.ActionContext
import com.embabel.agent.api.common.InteractionId
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.api.common.PlatformServices
import com.embabel.agent.api.tool.ToolCallContext
import com.embabel.agent.api.tool.ToolObject
import com.embabel.agent.core.Action
import com.embabel.agent.core.AgentPlatform
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.ProcessContext
import com.embabel.agent.core.ToolGroupRequirement
import com.embabel.agent.core.internal.streaming.StreamingLlmOperations
import com.embabel.agent.core.support.LlmInteraction
import com.embabel.agent.spi.support.springai.ChatClientLlmOperations
import com.embabel.chat.UserMessage
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.Thinking
import com.embabel.common.ai.prompt.PromptContributor
import com.embabel.common.core.thinking.ThinkingResponse
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import reactor.core.publisher.Flux

class OperationContextDelegateTest {

    private data class TestResult(val value: String)

    private fun createDelegateWithDefaults(context: OperationContext): OperationContextDelegate {
        return OperationContextDelegate(
            context = context,
            llm = LlmOptions(),
            toolGroups = emptySet(),
            toolObjects = emptyList(),
            promptContributors = emptyList(),
            contextualPromptContributors = emptyList(),
            generateExamples = false,
        )
    }

    @Nested
    inner class ConfigurationMethods {

        @Test
        fun `withLlm should update llm options`() {
            val llm = LlmOptions.withModel("my-model").withTemperature(1.0)
            val delegate = createDelegateWithDefaults(mockk<OperationContext>())
                .withLlm(llm)
            assertEquals(llm, delegate.llm, "LlmOptions not set correctly")
        }

        @Test
        fun `withInteractionId should set interaction id`() {
            val interactionId = InteractionId("test-interaction")
            val delegate = createDelegateWithDefaults(mockk<OperationContext>())
                .withInteractionId(interactionId)
            assertNotNull(delegate, "Delegate should be created successfully")
        }

        @Test
        fun `withToolObject should add tool object`() {
            val wumpus = Wumpus("test-wumpus")
            val delegate = createDelegateWithDefaults(mockk<OperationContext>())
                .withToolObject(ToolObject(wumpus))
            assertEquals(1, delegate.toolObjects.size, "Must have one tool object")
            assertEquals(wumpus, delegate.toolObjects[0].objects[0], "Tool object instance not set correctly")
        }

        @Test
        fun `withToolGroup should add tool group`() {
            val toolGroup = ToolGroupRequirement("test-group")
            val delegate = createDelegateWithDefaults(mockk<OperationContext>())
                .withToolGroup(toolGroup)
            assertEquals(1, delegate.toolGroups.size, "Must have one tool group")
            assertTrue(delegate.toolGroups.contains(toolGroup), "Tool group not added correctly")
        }

        @Test
        fun `withPromptContributors should add prompt contributors`() {
            val contributor = PromptContributor.fixed("Test system prompt")
            val delegate = createDelegateWithDefaults(mockk<OperationContext>())
                .withPromptContributors(listOf(contributor))
            assertEquals(1, delegate.promptContributors.size, "Must have one prompt contributor")
            assertEquals("Test system prompt", delegate.promptContributors[0].contribution())
        }

        @Test
        fun `withGenerateExamples should set generate examples`() {
            val delegate = createDelegateWithDefaults(mockk<OperationContext>())
                .withGenerateExamples(true)
            assertEquals(true, delegate.generateExamples, "generateExamples should be true")
        }

        @Test
        fun `withValidation should set validation flag`() {
            val delegate = createDelegateWithDefaults(mockk<OperationContext>())
                .withValidation(false)
            assertEquals(false, delegate.validation, "validation should be false")
        }

        @Test
        fun `withMessages should add messages`() {
            val message = UserMessage("Test message")
            val delegate = createDelegateWithDefaults(mockk<OperationContext>())
                .withMessages(listOf(message))
            assertEquals(1, delegate.messages.size, "Must have one message")
            assertEquals(message, delegate.messages[0], "Message not added correctly")
        }

        @Test
        fun `multiple withMessages calls should accumulate messages`() {
            val message1 = UserMessage("First message")
            val message2 = UserMessage("Second message")
            val delegate = createDelegateWithDefaults(mockk<OperationContext>())
                .withMessages(listOf(message1))
                .withMessages(listOf(message2))
            assertEquals(2, delegate.messages.size, "Must have two messages")
            assertEquals(message1, delegate.messages[0], "First message not in correct position")
            assertEquals(message2, delegate.messages[1], "Second message not in correct position")
        }
    }

    @Nested
    inner class ImmutabilityTest {

        @Test
        fun `configuration methods should return new instance`() {
            val delegate1 = createDelegateWithDefaults(mockk<OperationContext>())
            val llm = LlmOptions.withModel("different-model")
            val delegate2 = delegate1.withLlm(llm)

            assertNotSame(delegate1, delegate2, "withLlm should return a new instance")
            assertNotEquals(delegate1.llm, delegate2.llm, "LLM options should differ")
        }

        @Test
        fun `withToolObject should not modify original`() {
            val delegate1 = createDelegateWithDefaults(mockk<OperationContext>())
            val wumpus = Wumpus("test-wumpus")
            val delegate2 = delegate1.withToolObject(ToolObject(wumpus))

            assertEquals(0, delegate1.toolObjects.size, "Original delegate should have no tool objects")
            assertEquals(1, delegate2.toolObjects.size, "New delegate should have one tool object")
        }

        @Test
        fun `withPromptContributors should not modify original`() {
            val delegate1 = createDelegateWithDefaults(mockk<OperationContext>())
            val contributor = PromptContributor.fixed("Test")
            val delegate2 = delegate1.withPromptContributors(listOf(contributor))

            assertEquals(0, delegate1.promptContributors.size, "Original delegate should have no contributors")
            assertEquals(1, delegate2.promptContributors.size, "New delegate should have one contributor")
        }
    }

    @Nested
    inner class PropertyAccessTest {

        @Test
        fun `should expose toolObjects property`() {
            val wumpus = Wumpus("test-wumpus")
            val delegate = createDelegateWithDefaults(mockk<OperationContext>())
                .withToolObject(ToolObject(wumpus))
            assertNotNull(delegate.toolObjects)
            assertEquals(1, delegate.toolObjects.size)
        }

        @Test
        fun `should expose messages property`() {
            val message = UserMessage("Test")
            val delegate = createDelegateWithDefaults(mockk<OperationContext>())
                .withMessages(listOf(message))
            assertNotNull(delegate.messages)
            assertEquals(1, delegate.messages.size)
        }

        @Test
        fun `should expose llm property`() {
            val llm = LlmOptions.withModel("test-model").withTemperature(1.0)
            val delegate = createDelegateWithDefaults(mockk<OperationContext>())
                .withLlm(llm)
            assertEquals(llm, delegate.llm, "LlmOptions not set correctly")
        }

        @Test
        fun `should expose promptContributors property`() {
            val contributor = PromptContributor.fixed("Test")
            val delegate = createDelegateWithDefaults(mockk<OperationContext>())
                .withPromptContributors(listOf(contributor))
            assertNotNull(delegate.promptContributors)
            assertEquals(1, delegate.promptContributors.size)
        }

        @Test
        fun `should expose toolGroups property`() {
            val toolGroup = ToolGroupRequirement("test-group")
            val delegate = createDelegateWithDefaults(mockk<OperationContext>())
                .withToolGroup(toolGroup)
            assertNotNull(delegate.toolGroups)
            assertEquals(1, delegate.toolGroups.size)
        }

        @Test
        fun `should expose generateExamples property`() {
            val delegate = createDelegateWithDefaults(mockk<OperationContext>())
                .withGenerateExamples(true)
            assertEquals(true, delegate.generateExamples)
        }

        @Test
        fun `should expose validation property`() {
            val delegate = createDelegateWithDefaults(mockk<OperationContext>())
                .withValidation(false)
            assertEquals(false, delegate.validation)
        }
    }

    @Nested
    inner class ToolCallContextTest {

        private fun createMockedContext(): Pair<ActionContext, ProcessContext> {
            val mockProcessContext = mockk<ProcessContext>(relaxed = true)
            val mockAgentProcess = mockk<AgentProcess>(relaxed = true)
            val mockChatClientOps = mockk<com.embabel.agent.spi.support.springai.ChatClientLlmOperations>(relaxed = true)
            val mockPlatformServices = mockk<PlatformServices>(relaxed = true)
            val mockAgentPlatform = mockk<AgentPlatform>(relaxed = true)

            every { mockPlatformServices.llmOperations } returns mockChatClientOps
            every { mockAgentPlatform.platformServices } returns mockPlatformServices
            every { mockProcessContext.agentProcess } returns mockAgentProcess

            val mockContext = mockk<ActionContext>(relaxed = true)
            every { mockContext.processContext } returns mockProcessContext
            every { mockContext.agentProcess } returns mockAgentProcess
            every { mockContext.agentPlatform() } returns mockAgentPlatform
            every { mockContext.action } returns mockk(relaxed = true)

            return mockContext to mockProcessContext
        }

        @Test
        fun `withToolCallContext sets context on resulting LlmInteraction`() {
            val (mockContext, mockProcessContext) = createMockedContext()

            val capturedInteraction = mutableListOf<LlmInteraction>()
            every {
                mockProcessContext.createObject<TestResult>(any(), capture(capturedInteraction), any(), any(), any())
            } returns TestResult("result")

            val ctx = ToolCallContext.of("tenantId" to "acme", "locale" to "en-AU")

            OperationContextDelegate(
                context = mockContext,
                llm = LlmOptions(),
                toolGroups = emptySet(),
                toolObjects = emptyList(),
                promptContributors = emptyList(),
            )
                .withToolCallContext(ctx)
                .createObject(listOf(UserMessage("test")), TestResult::class.java)

            assertEquals(1, capturedInteraction.size)
            val interaction = capturedInteraction.first()
            assertEquals("acme", interaction.toolCallContext.get<String>("tenantId"))
            assertEquals("en-AU", interaction.toolCallContext.get<String>("locale"))
        }

        @Test
        fun `withToolCallContext accumulates across multiple calls`() {
            val (mockContext, mockProcessContext) = createMockedContext()

            val capturedInteraction = mutableListOf<LlmInteraction>()
            every {
                mockProcessContext.createObject<TestResult>(any(), capture(capturedInteraction), any(), any(), any())
            } returns TestResult("result")

            OperationContextDelegate(
                context = mockContext,
                llm = LlmOptions(),
                toolGroups = emptySet(),
                toolObjects = emptyList(),
                promptContributors = emptyList(),
            )
                .withToolCallContext(ToolCallContext.of("tenantId" to "acme"))
                .withToolCallContext(ToolCallContext.of("locale" to "en-AU"))
                .createObject(listOf(UserMessage("test")), TestResult::class.java)

            val interaction = capturedInteraction.first()
            assertEquals("acme", interaction.toolCallContext.get<String>("tenantId"))
            assertEquals("en-AU", interaction.toolCallContext.get<String>("locale"))
        }

        @Test
        fun `withToolCallContext interaction value wins on conflict`() {
            val (mockContext, mockProcessContext) = createMockedContext()

            val capturedInteraction = mutableListOf<LlmInteraction>()
            every {
                mockProcessContext.createObject<TestResult>(any(), capture(capturedInteraction), any(), any(), any())
            } returns TestResult("result")

            OperationContextDelegate(
                context = mockContext,
                llm = LlmOptions(),
                toolGroups = emptySet(),
                toolObjects = emptyList(),
                promptContributors = emptyList(),
            )
                .withToolCallContext(ToolCallContext.of("tenantId" to "first"))
                .withToolCallContext(ToolCallContext.of("tenantId" to "override"))
                .createObject(listOf(UserMessage("test")), TestResult::class.java)

            val interaction = capturedInteraction.first()
            assertEquals("override", interaction.toolCallContext.get<String>("tenantId"))
        }

        @Test
        fun `no context produces EMPTY toolCallContext on LlmInteraction`() {
            val (mockContext, mockProcessContext) = createMockedContext()

            val capturedInteraction = mutableListOf<LlmInteraction>()
            every {
                mockProcessContext.createObject<TestResult>(any(), capture(capturedInteraction), any(), any(), any())
            } returns TestResult("result")

            OperationContextDelegate(
                context = mockContext,
                llm = LlmOptions(),
                toolGroups = emptySet(),
                toolObjects = emptyList(),
                promptContributors = emptyList(),
            ).createObject(listOf(UserMessage("test")), TestResult::class.java)

            assertTrue(capturedInteraction.first().toolCallContext.isEmpty)
        }
    }

    /**
     * A per-call cap must reach the tool loop, so an agentic tool's `withMaxIterations` and
     * `PromptRunner.withMaxToolIterations` change where the loop stops.
     */
    @Nested
    inner class MaxToolIterationsTest {

        private fun createMockedContext(): Pair<ActionContext, ProcessContext> {
            val mockProcessContext = mockk<ProcessContext>(relaxed = true)
            val mockAgentProcess = mockk<AgentProcess>(relaxed = true)
            val mockAgentPlatform = mockk<AgentPlatform>(relaxed = true)
            every { mockProcessContext.agentProcess } returns mockAgentProcess

            val mockContext = mockk<ActionContext>(relaxed = true)
            every { mockContext.processContext } returns mockProcessContext
            every { mockContext.agentProcess } returns mockAgentProcess
            every { mockContext.agentPlatform() } returns mockAgentPlatform
            every { mockContext.action } returns mockk(relaxed = true)
            return mockContext to mockProcessContext
        }

        private fun delegate(context: OperationContext) = OperationContextDelegate(
            context = context,
            llm = LlmOptions(),
            toolGroups = emptySet(),
            toolObjects = emptyList(),
            promptContributors = emptyList(),
        )

        @Test
        fun `createObject carries the cap to the LlmInteraction`() {
            val (mockContext, mockProcessContext) = createMockedContext()
            val captured = slot<LlmInteraction>()
            every {
                mockProcessContext.createObject<TestResult>(any(), capture(captured), any(), any(), any())
            } returns TestResult("result")

            delegate(mockContext)
                .withMaxToolIterations(7)
                .createObject(listOf(UserMessage("test")), TestResult::class.java)

            assertEquals(7, captured.captured.maxToolIterations)
        }

        @Test
        fun `createObjectIfPossible carries the cap to the LlmInteraction`() {
            val (mockContext, mockProcessContext) = createMockedContext()
            val captured = slot<LlmInteraction>()
            every {
                mockProcessContext.createObjectIfPossible<TestResult>(any(), capture(captured), any(), any(), any())
            } returns Result.success(TestResult("result"))

            delegate(mockContext)
                .withMaxToolIterations(7)
                .createObjectIfPossible(listOf(UserMessage("test")), TestResult::class.java)

            assertEquals(7, captured.captured.maxToolIterations)
        }

        @Test
        fun `createObjectWithThinking carries the cap to the LlmInteraction`() {
            val (mockContext, mockProcessContext) = createMockedContext()
            val captured = slot<LlmInteraction>()
            every {
                mockProcessContext.createObjectWithThinking<TestResult>(any(), capture(captured), any(), any(), any())
            } returns ThinkingResponse(result = TestResult("result"), thinkingBlocks = emptyList())

            delegate(mockContext)
                .withMaxToolIterations(7)
                .createObjectWithThinking(listOf(UserMessage("test")), TestResult::class.java)

            assertEquals(7, captured.captured.maxToolIterations)
        }

        @Test
        fun `without a cap the LlmInteraction leaves it to the max-iterations setting`() {
            val (mockContext, mockProcessContext) = createMockedContext()
            val captured = slot<LlmInteraction>()
            every {
                mockProcessContext.createObject<TestResult>(any(), capture(captured), any(), any(), any())
            } returns TestResult("result")

            delegate(mockContext).createObject(listOf(UserMessage("test")), TestResult::class.java)

            assertNull(captured.captured.maxToolIterations)
        }

        @Test
        fun `generateStream carries the cap to the LlmInteraction`() {
            val (mockContext, _) = createMockedContext()
            val llmOperations = mockk<ChatClientLlmOperations>()
            val streamingOperations = mockk<StreamingLlmOperations>()
            every { mockContext.agentPlatform().platformServices.llmOperations } returns llmOperations
            every { llmOperations.createStreamingOperations(any()) } returns streamingOperations
            val captured = slot<LlmInteraction>()
            every { streamingOperations.generateStream(any(), capture(captured), any(), any()) } returns Flux.empty()

            delegate(mockContext)
                .withMaxToolIterations(7)
                .withMessages(listOf(UserMessage("test")))
                .generateStream()

            assertEquals(7, captured.captured.maxToolIterations)
        }

        @Test
        fun `a cap that is not positive is rejected when set`() {
            val (mockContext, _) = createMockedContext()

            assertThrows(IllegalArgumentException::class.java) {
                delegate(mockContext).withMaxToolIterations(0)
            }
        }
    }

    @Nested
    inner class ThinkingMethodsTest {

        private fun createMockedContext(): Triple<ActionContext, ChatClientLlmOperations, AgentProcess> {
            val mockAgentProcess = mockk<AgentProcess>(relaxed = true)
            val mockAction = mockk<Action>(relaxed = true)
            val mockChatClientOps = mockk<ChatClientLlmOperations>(relaxed = true)
            val mockPlatformServices = mockk<PlatformServices>(relaxed = true)
            val mockAgentPlatform = mockk<AgentPlatform>(relaxed = true)

            every { mockPlatformServices.llmOperations } returns mockChatClientOps
            every { mockAgentPlatform.platformServices } returns mockPlatformServices

            val mockContext = mockk<ActionContext>(relaxed = true)
            every { mockContext.agentProcess } returns mockAgentProcess
            every { mockContext.agentPlatform() } returns mockAgentPlatform
            every { mockContext.action } returns mockAction

            return Triple(mockContext, mockChatClientOps, mockAgentProcess)
        }

        @Test
        fun `createObjectWithThinking should call ProcessContext createObjectWithThinking`() {
            val (mockContext, _, _) = createMockedContext()
            val mockProcessContext = mockk<ProcessContext>(relaxed = true)

            every { mockContext.processContext } returns mockProcessContext
            every {
                mockProcessContext.createObjectWithThinking<TestResult>(
                    any(), any(), any(), any(), any()
                )
            } returns ThinkingResponse(result = TestResult("test"), thinkingBlocks = emptyList())

            val delegate = OperationContextDelegate(
                context = mockContext,
                llm = LlmOptions(),
                toolGroups = emptySet(),
                toolObjects = emptyList(),
                promptContributors = emptyList(),
            )

            val result = delegate.createObjectWithThinking(listOf(UserMessage("test")), TestResult::class.java)

            verify {
                mockProcessContext.createObjectWithThinking<TestResult>(
                    any(), any(), any(), any(), any()
                )
            }
            assertEquals("test", result.result?.value)
        }

        @Nested
        inner class ThinkingInteractionTest {

            @Test
            fun `preserves tokenBudget from llm options`() {
                val (mockContext, _, _) = createMockedContext()
                val mockProcessContext = mockk<ProcessContext>(relaxed = true)
                every { mockContext.processContext } returns mockProcessContext

                val capturedInteraction = slot<LlmInteraction>()
                every {
                    mockProcessContext.createObjectWithThinking<TestResult>(
                        any(), capture(capturedInteraction), any(), any(), any()
                    )
                } returns ThinkingResponse(result = TestResult("test"), thinkingBlocks = emptyList())

                OperationContextDelegate(
                    context = mockContext,
                    llm = LlmOptions().withThinking(Thinking.withTokenBudget(4000).applyExtraction()),
                    toolGroups = emptySet(),
                    toolObjects = emptyList(),
                    promptContributors = emptyList(),
                ).createObjectWithThinking(listOf(UserMessage("test")), TestResult::class.java)

                val thinking = capturedInteraction.captured.llm.thinking
                assertNotNull(thinking, "Thinking must be set on the interaction LlmOptions")
                assertEquals(4000, thinking!!.tokenBudget, "tokenBudget must be preserved, not discarded")
                assertTrue(thinking.extractThinking, "extractThinking must be true")
            }

            @Test
            fun `enables extraction when no thinking configured on llm`() {
                val (mockContext, _, _) = createMockedContext()
                val mockProcessContext = mockk<ProcessContext>(relaxed = true)
                every { mockContext.processContext } returns mockProcessContext

                val capturedInteraction = slot<LlmInteraction>()
                every {
                    mockProcessContext.createObjectWithThinking<TestResult>(
                        any(), capture(capturedInteraction), any(), any(), any()
                    )
                } returns ThinkingResponse(result = TestResult("test"), thinkingBlocks = emptyList())

                OperationContextDelegate(
                    context = mockContext,
                    llm = LlmOptions(),
                    toolGroups = emptySet(),
                    toolObjects = emptyList(),
                    promptContributors = emptyList(),
                ).createObjectWithThinking(listOf(UserMessage("test")), TestResult::class.java)

                val thinking = capturedInteraction.captured.llm.thinking
                assertNotNull(thinking, "Thinking must be set on the interaction LlmOptions")
                assertTrue(thinking!!.extractThinking, "extractThinking must be true even without explicit thinking config")
                assertNull(thinking.tokenBudget, "tokenBudget should remain null when not configured")
            }

            @Nested
            inner class TagHintInjectionTest {

                private fun captureInteractionWith(
                    thinking: com.embabel.common.ai.model.Thinking,
                    outputClass: Class<*> = TestResult::class.java,
                    thinksNatively: Boolean = false,
                ): LlmInteraction {
                    val (mockContext, llmOperations, _) = createMockedContext()
                    every { llmOperations.thinksNatively(any()) } returns thinksNatively
                    val mockProcessContext = mockk<ProcessContext>(relaxed = true)
                    every { mockContext.processContext } returns mockProcessContext
                    val capturedInteraction = slot<LlmInteraction>()
                    every {
                        mockProcessContext.createObjectWithThinking<Any>(
                            any(), capture(capturedInteraction), any(), any(), any()
                        )
                    } returns ThinkingResponse(result = TestResult("test"), thinkingBlocks = emptyList())
                    OperationContextDelegate(
                        context = mockContext,
                        llm = LlmOptions().withThinking(thinking),
                        toolGroups = emptySet(),
                        toolObjects = emptyList(),
                        promptContributors = emptyList(),
                    ).createObjectWithThinking(listOf(UserMessage("test")), outputClass)
                    return capturedInteraction.captured
                }

                @Test
                fun `injects tag hint when includedTags set and injectSystemPrompt true`() {
                    val interaction = captureInteractionWith(
                        Thinking.withIncludedTags("analysis", "plan")
                    )
                    val hint = interaction.promptContributors.map { it.contribution() }
                        .single { it.contains("<analysis>") }
                    assertTrue(hint.contains("outside any JSON object"), "Reasoning must be placed outside the JSON object")
                    assertTrue(hint.contains("MUST NOT put the reasoning inside a JSON object"), "Reasoning must not go into JSON fields")
                    assertTrue(hint.contains("JSON-only instructions below to the JSON object only"), "JSON-only rules must apply to the object only")
                }

                @Test
                fun `plain text output gets tag hint without JSON placement rules`() {
                    val interaction = captureInteractionWith(
                        Thinking.withIncludedTags("analysis"),
                        outputClass = String::class.java,
                    )
                    val hint = interaction.promptContributors.map { it.contribution() }
                        .single { it.contains("<analysis>") }
                    assertEquals("You must provide your reasoning wrapped in <analysis></analysis> tags.", hint)
                }

                @Test
                fun `does not inject tag hint when injectSystemPrompt false`() {
                    val interaction = captureInteractionWith(
                        Thinking.withIncludedTags("analysis").withInjectSystemPrompt(false)
                    )
                    val contributions = interaction.promptContributors.map { it.contribution() }
                    assertFalse(
                        contributions.any { it.contains("<analysis>") },
                        "Expected no tag hint when injectSystemPrompt=false"
                    )
                }

                /** Claude 4.7 and later decline prompts that demand reasoning in tags (issue #1716). */
                @Test
                fun `does not inject tag hint when the model thinks natively`() {
                    listOf(TestResult::class.java, String::class.java).forEach { outputClass ->
                        val interaction = captureInteractionWith(
                            Thinking.withIncludedTags("think"),
                            outputClass = outputClass,
                            thinksNatively = true,
                        )
                        val contributions = interaction.promptContributors.map { it.contribution() }
                        assertFalse(
                            contributions.any { it.contains("<think>") },
                            "Expected no tag hint for $outputClass on a natively thinking model, got $contributions"
                        )
                        assertTrue(interaction.llm.thinking!!.extractThinking, "Tagged reasoning is still extracted if present")
                    }
                }

                @Test
                fun `does not inject tag hint when includedTags is null`() {
                    val interaction = captureInteractionWith(Thinking.withExtraction())
                    val contributions = interaction.promptContributors.map { it.contribution() }
                    assertFalse(
                        contributions.any { it.contains("<") && it.contains(">") },
                        "Expected no tag hint when includedTags is null"
                    )
                }
            }
        }

        @Test
        fun `createObjectIfPossibleWithThinking should call ProcessContext createObjectIfPossibleWithThinking`() {
            val (mockContext, _, _) = createMockedContext()
            val mockProcessContext = mockk<ProcessContext>(relaxed = true)

            every { mockContext.processContext } returns mockProcessContext
            every {
                mockProcessContext.createObjectIfPossibleWithThinking<TestResult>(
                    any(), any(), any(), any(), any()
                )
            } returns Result.success(ThinkingResponse(result = TestResult("test"), thinkingBlocks = emptyList()))

            val delegate = OperationContextDelegate(
                context = mockContext,
                llm = LlmOptions(),
                toolGroups = emptySet(),
                toolObjects = emptyList(),
                promptContributors = emptyList(),
            )

            val result =
                delegate.createObjectIfPossibleWithThinking(listOf(UserMessage("test")), TestResult::class.java)

            verify {
                mockProcessContext.createObjectIfPossibleWithThinking<TestResult>(
                    any(), any(), any(), any(), any()
                )
            }
            assertEquals("test", result.result?.value)
        }
    }
}
