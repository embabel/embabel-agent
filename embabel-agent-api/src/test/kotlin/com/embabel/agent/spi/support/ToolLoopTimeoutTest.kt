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
import com.embabel.agent.api.event.observation.InternalObservabilityApi
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.ProcessContext
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.core.support.LlmInteraction
import com.embabel.agent.spi.LlmService
import com.embabel.agent.spi.OperationScheduler
import com.embabel.agent.spi.loop.LlmMessageResponse
import com.embabel.agent.spi.loop.LlmMessageSender
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.agent.support.SimpleTestAgent
import com.embabel.agent.test.common.EventSavingAgenticEventListener
import com.embabel.chat.AssistantMessage
import com.embabel.chat.AssistantMessageWithToolCalls
import com.embabel.chat.Message
import com.embabel.chat.ToolCall
import com.embabel.chat.ToolResultMessage
import com.embabel.chat.UserMessage
import com.embabel.common.ai.model.DefaultOptionsConverter
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.ModelProvider
import com.embabel.common.ai.model.ModelSelectionCriteria
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

class ToolLoopTimeoutTest {

    private val timeout = Duration.ofMillis(300)
    private lateinit var agentProcess: AgentProcess
    private lateinit var modelProvider: ModelProvider

    @BeforeEach
    fun setup() {
        val eventListener = EventSavingAgenticEventListener()
        val processContext = mockk<ProcessContext>()
        every { processContext.platformServices } returns mockk(relaxed = true)
        every { processContext.platformServices.agentPlatform } returns mockk()
        every { processContext.platformServices.operationScheduler } returns OperationScheduler.PRONTO
        every { processContext.platformServices.agentPlatform.toolGroupResolver } returns
            RegistryToolGroupResolver("test", emptyList())
        every { processContext.platformServices.eventListener } returns eventListener
        every { processContext.onProcessEvent(any()) } answers { eventListener.onProcessEvent(firstArg()) }
        every { processContext.processOptions } returns ProcessOptions()
        agentProcess = mockk<AgentProcess>(relaxed = true)
        every { agentProcess.agent } returns SimpleTestAgent
        every { agentProcess.processContext } returns processContext
        every { processContext.agentProcess } returns agentProcess

        modelProvider = mockk<ModelProvider>()
        val fakeLlm: LlmService<*> =
            SpringAiLlmService("test", "provider", FakeChatModel("unused"), DefaultOptionsConverter)
        val criteria = slot<ModelSelectionCriteria>()
        every { modelProvider.getLlm(capture(criteria)) } returns fakeLlm
    }

    private fun operations(sender: LlmMessageSender) = TestableToolLoopLlmOperations(
        modelProvider = modelProvider,
        toolDecorator = DefaultToolDecorator(),
        objectMapper = jacksonObjectMapper(),
        messageSender = sender,
        outputConverter = null,
        dataBindingProperties = LlmDataBindingProperties(maxAttempts = 3, fixedBackoffMillis = 1L),
    )

    private fun createObject(operations: TestableToolLoopLlmOperations, tool: Tool?): String =
        operations.createObject(
            messages = listOf(UserMessage("go")),
            interaction = LlmInteraction(
                id = InteractionId("timeout-test"),
                tools = listOfNotNull(tool),
                llm = LlmOptions().withTimeout(timeout),
            ),
            outputClass = String::class.java,
            agentProcess = agentProcess,
            action = null,
        )

    private fun toolCallResponse() = LlmMessageResponse(
        message = AssistantMessageWithToolCalls(
            content = " ",
            toolCalls = listOf(ToolCall("call_1", "slow_tool", "{}")),
        ),
        textContent = "",
    )

    private fun textResponse(text: String) =
        LlmMessageResponse(message = AssistantMessage(text), textContent = text)

    private fun toolThenAnswer(): LlmMessageSender =
        LlmMessageSender { messages: List<Message>, _: List<Tool> ->
            if (messages.any { it is ToolResultMessage }) textResponse("finished") else toolCallResponse()
        }

    @Test
    fun `a tool slower than the timeout does not time out the call or run again`() {
        val invocations = AtomicInteger()
        val slowTool = TestTool("slow_tool", "Slow") {
            invocations.incrementAndGet()
            Thread.sleep(timeout.toMillis() * 2)
            Tool.Result.text("done")
        }

        val result = createObject(operations(toolThenAnswer()), slowTool)

        assertEquals("finished", result)
        assertEquals(1, invocations.get())
    }

    @Test
    fun `a model request slower than the timeout still times out`() {
        val requests = AtomicInteger()
        val slowModel = LlmMessageSender { _: List<Message>, _: List<Tool> ->
            requests.incrementAndGet()
            Thread.sleep(timeout.toMillis() * 4)
            textResponse("too late")
        }

        val exception = assertThrows<RuntimeException> { createObject(operations(slowModel), null) }

        assertTrue(exception.message!!.contains("timed out"), exception.message)
        assertEquals(3, requests.get())
    }

    @Test
    fun `a slow model request after a tool call still times out`() {
        val calls = AtomicInteger()
        val model = LlmMessageSender { _: List<Message>, _: List<Tool> ->
            if (calls.getAndIncrement() % 2 == 0) {
                toolCallResponse()
            } else {
                Thread.sleep(timeout.toMillis() * 4)
                textResponse("too late")
            }
        }
        val tool = TestTool("slow_tool", "Fast") { Tool.Result.text("done") }

        val exception = assertThrows<RuntimeException> { createObject(operations(model), tool) }

        assertTrue(exception.message!!.contains("timed out"), exception.message)
    }
}
