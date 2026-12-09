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
import com.embabel.chat.UserMessage
import com.embabel.common.ai.model.DefaultOptionsConverter
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.ModelProvider
import io.mockk.every
import io.mockk.mockk
import jakarta.validation.constraints.NotBlank
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.springframework.ai.retry.TransientAiException
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue

class CompletedToolCallsTest {

    data class Reply(@field:NotBlank val text: String)

    private val objectMapper = jacksonObjectMapper()

    private val emailsSent = mutableListOf<String>()

    private val sendEmail = TestTool("send_email", "Sends an email") { args ->
        emailsSent += args
        Tool.Result.text("""{"sent": true}""")
    }

    @Nested
    inner class RetryAfterToolRan {

        @Test
        fun `transient model error does not run the tool again`() {
            val sender = scriptedSender(
                { toolCall("call_1") },
                { throw TransientAiException("503 from provider") },
                { toolCall("call_2") },
                { text("done") },
            )
            val result = createObject(sender, String::class.java)
            assertEquals("done", result)
            assertEquals(1, emailsSent.size)
        }

        @Test
        fun `output that does not parse does not run the tool again`() {
            val sender = scriptedSender(
                { toolCall("call_1") },
                { text("not json") },
                { toolCall("call_2") },
                { text("""{"text": "sent"}""") },
            )
            val result = createObject(sender, Reply::class.java)
            assertEquals(Reply("sent"), result)
            assertEquals(1, emailsSent.size)
        }

        @Test
        fun `validation retry does not run the tool again`() {
            val sender = scriptedSender(
                { toolCall("call_1") },
                { text("""{"text": ""}""") },
                { toolCall("call_2") },
                { text("""{"text": "sent"}""") },
            )
            val result = createObject(sender, Reply::class.java)
            assertEquals(Reply("sent"), result)
            assertEquals(1, emailsSent.size)
        }

        @Test
        fun `same arguments with different formatting count as the same call`() {
            val sender = scriptedSender(
                { toolCall("call_1", """{"to":"a@example.com","subject":"hi"}""") },
                { throw TransientAiException("503 from provider") },
                { toolCall("call_2", """{ "subject": "hi", "to": "a@example.com" }""") },
                { text("done") },
            )
            createObject(sender, String::class.java)
            assertEquals(1, emailsSent.size)
        }

        @Test
        fun `different arguments on retry run the tool`() {
            val sender = scriptedSender(
                { toolCall("call_1", """{"to":"a@example.com"}""") },
                { throw TransientAiException("503 from provider") },
                { toolCall("call_2", """{"to":"b@example.com"}""") },
                { text("done") },
            )
            createObject(sender, String::class.java)
            assertEquals(2, emailsSent.size)
        }
    }

    @Nested
    inner class RetryAfterToolFailed {

        @Test
        fun `tool that threw runs again on retry`() {
            var calls = 0
            val flakyTool = TestTool("send_email", "Sends an email") {
                calls++
                if (calls == 1) throw IllegalStateException("SMTP down")
                Tool.Result.text("""{"sent": true}""")
            }
            val sender = scriptedSender(
                { toolCall("call_1") },
                { throw TransientAiException("503 from provider") },
                { toolCall("call_2") },
                { text("done") },
            )
            createObject(sender, String::class.java, flakyTool)
            assertEquals(2, calls)
        }

        @Test
        fun `tool that returned an error runs again on retry`() {
            var calls = 0
            val flakyTool = TestTool("send_email", "Sends an email") {
                calls++
                if (calls == 1) Tool.Result.error("SMTP down") else Tool.Result.text("""{"sent": true}""")
            }
            val sender = scriptedSender(
                { toolCall("call_1") },
                { throw TransientAiException("503 from provider") },
                { toolCall("call_2") },
                { text("done") },
            )
            createObject(sender, String::class.java, flakyTool)
            assertEquals(2, calls)
        }
    }

    @Nested
    inner class WithoutRetry {

        @Test
        fun `repeated call in one attempt still runs each time`() {
            val sender = scriptedSender(
                { toolCall("call_1") },
                { toolCall("call_2") },
                { text("done") },
            )
            createObject(sender, String::class.java)
            assertEquals(2, emailsSent.size)
        }
    }

    private fun scriptedSender(vararg turns: (List<Message>) -> LlmMessageResponse): LlmMessageSender {
        var turn = 0
        return LlmMessageSender { messages, _ -> turns[turn++](messages) }
    }

    private fun toolCall(id: String, arguments: String = """{"to":"a@example.com"}""") = LlmMessageResponse(
        message = AssistantMessageWithToolCalls(
            content = " ",
            toolCalls = listOf(ToolCall(id, "send_email", arguments)),
        ),
        textContent = "",
    )

    private fun text(content: String) = LlmMessageResponse(message = AssistantMessage(content), textContent = content)

    private fun <O> createObject(sender: LlmMessageSender, outputClass: Class<O>, tool: Tool = sendEmail): O {
        val modelProvider = mockk<ModelProvider>()
        every { modelProvider.getLlm(any()) } returns
            SpringAiLlmService("test", "provider", FakeChatModel("unused"), DefaultOptionsConverter)
        val operations = TestableToolLoopLlmOperations(
            modelProvider = modelProvider,
            toolDecorator = DefaultToolDecorator(),
            objectMapper = objectMapper,
            messageSender = sender,
            outputConverter = if (outputClass == Reply::class.java) replyConverter() else null,
        )
        return operations.createObject(
            messages = listOf(UserMessage("Email the customer once")),
            interaction = LlmInteraction(
                id = InteractionId("completed-tool-calls"),
                tools = listOf(tool),
                llm = LlmOptions(),
            ),
            outputClass = outputClass,
            agentProcess = agentProcess(),
            action = null,
        )
    }

    private fun replyConverter() = object : OutputConverter<Reply> {
        override fun convert(source: String): Reply = objectMapper.readValue(source)
        override fun getFormat(): String = "Return JSON with a text field"
    }

    private fun agentProcess(): AgentProcess {
        val listener = EventSavingAgenticEventListener()
        val processContext = mockk<ProcessContext>()
        val agentProcess = mockk<AgentProcess>(relaxed = true)
        every { processContext.platformServices } returns mockk()
        every { processContext.platformServices.agentPlatform } returns mockk()
        every { processContext.platformServices.agentPlatform.toolGroupResolver } returns
            RegistryToolGroupResolver("test", emptyList())
        every { processContext.platformServices.eventListener } returns listener
        every { processContext.platformServices.operationScheduler } returns OperationScheduler.PRONTO
        every { processContext.onProcessEvent(any()) } answers { listener.onProcessEvent(firstArg()) }
        every { processContext.agentProcess } returns agentProcess
        every { processContext.processOptions } returns ProcessOptions()
        every { agentProcess.agent } returns SimpleTestAgent
        every { agentProcess.processContext } returns processContext
        return agentProcess
    }
}
