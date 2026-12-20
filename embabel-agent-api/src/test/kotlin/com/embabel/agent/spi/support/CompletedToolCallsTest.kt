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
import com.embabel.agent.api.tool.ToolCallContext
import com.embabel.agent.api.tool.agentic.DomainBoundTool
import com.embabel.agent.api.tool.agentic.DomainToolTracker
import com.embabel.agent.api.tool.config.ToolLoopConfiguration
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.ProcessContext
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.core.support.LlmInteraction
import com.embabel.agent.spi.OperationScheduler
import com.embabel.agent.spi.loop.AutoCorrectionPolicy
import com.embabel.agent.spi.loop.LlmMessageResponse
import com.embabel.agent.spi.loop.LlmMessageSender
import com.embabel.agent.spi.loop.ToolLoopFactory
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
import io.mockk.every
import io.mockk.mockk
import jakarta.validation.constraints.NotBlank
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.ai.retry.TransientAiException
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class CompletedToolCallsTest {

    data class Reply(@field:NotBlank val text: String)

    private val objectMapper = jacksonObjectMapper()

    private val emailsSent = mutableListOf<String>()

    private val sendEmail = TestTool("send_email", "Sends an email") { args ->
        synchronized(emailsSent) { emailsSent += args }
        Tool.Result.text("""{"sent": true}""")
    }

    private val eventsLogged = mutableListOf<String>()

    private val logEvent = TestTool("log_event", "Logs an event") { args ->
        synchronized(eventsLogged) { eventsLogged += args }
        Tool.Result.text("""{"logged": true}""")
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

        @ParameterizedTest(name = "{0} matches {1}")
        @CsvSource(
            delimiter = '|',
            value = [
                "''|{}",
                "{\"n\":1}|{\"n\":1.0}",
                "{\"to\":\"a@example.com\",\"cc\":null}|{\"to\":\"a@example.com\"}",
            ],
        )
        fun `equivalent arguments count as the same call`(first: String, second: String) {
            val sender = scriptedSender(
                { toolCall("call_1", first) },
                { throw TransientAiException("503 from provider") },
                { toolCall("call_2", second) },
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
    inner class NotReused {

        @Test
        fun `result with an artifact runs again on retry`() {
            var calls = 0
            val lookup = TestTool("send_email", "Sends an email") {
                calls++
                Tool.Result.withArtifact("""{"sent": true}""", "receipt-$calls")
            }
            val sender = scriptedSender(
                { toolCall("call_1") },
                { throw TransientAiException("503 from provider") },
                { toolCall("call_2") },
                { text("done") },
            )
            createObject(sender, String::class.java, lookup)
            assertEquals(2, calls)
        }

        @Test
        fun `domain-bound tool is not guarded`() {
            val domainBound = DomainBoundTool(
                sourceType = String::class.java,
                methodName = "length",
                methodDescription = "Length of the bound string",
                inputSchema = Tool.InputSchema.empty(),
                tracker = DomainToolTracker(),
            )
            assertSame(domainBound, CompletedToolCalls().guard(domainBound))
        }
    }

    @Nested
    inner class ParallelTools {

        @Test
        fun `tool that throws on a worker thread runs again on retry`() {
            val callerThread = Thread.currentThread()
            val toolThreads = mutableListOf<Thread>()
            var emailCalls = 0
            val flakyEmail = TestTool("send_email", "Sends an email") {
                synchronized(toolThreads) {
                    toolThreads += Thread.currentThread()
                    emailCalls++
                    if (emailCalls == 1) throw IllegalStateException("SMTP down")
                }
                Tool.Result.text("""{"sent": true}""")
            }
            val sender = scriptedSender(
                { toolCalls("send_email", "log_event") },
                { throw TransientAiException("503 from provider") },
                { toolCalls("send_email", "log_event") },
                { text("done") },
            )
            createObject(sender, String::class.java, listOf(flakyEmail, logEvent), parallel = true)
            assertEquals(2, emailCalls)
            assertEquals(1, eventsLogged.size)
            assertTrue(toolThreads.none { it == callerThread })
        }

        @Test
        fun `parallel calls that succeeded are not run again`() {
            val sender = scriptedSender(
                { toolCalls("send_email", "log_event") },
                { throw TransientAiException("503 from provider") },
                { toolCalls("send_email", "log_event") },
                { text("done") },
            )
            createObject(sender, String::class.java, listOf(sendEmail, logEvent), parallel = true)
            assertEquals(1, emailsSent.size)
            assertEquals(1, eventsLogged.size)
        }

        @Test
        fun `retry waits for a timed-out parallel tool and does not run it again`() {
            val runs = AtomicInteger()
            val slowEmail = TestTool("send_email", "Sends an email") {
                runs.incrementAndGet()
                Thread.sleep(500)
                Tool.Result.text("""{"sent": true}""")
            }
            // Two calls, so the parallel loop runs them on workers with the per-tool timeout.
            val sender = scriptedSender(
                { toolCalls("send_email", "log_event") },
                { throw TransientAiException("503 from provider") },
                { toolCalls("send_email", "log_event") },
                { text("done") },
            )
            createObject(
                sender, String::class.java, listOf(slowEmail, logEvent),
                parallel = true, perToolTimeout = Duration.ofMillis(50),
            )
            assertEquals(1, runs.get())
            assertEquals(1, eventsLogged.size)
        }

        @Test
        fun `retry waits no longer than the LLM timeout for a hung tool`() {
            val release = CountDownLatch(1)
            val runs = AtomicInteger()
            val hungEmail = TestTool("send_email", "Sends an email") {
                runs.incrementAndGet()
                release.await()
                Tool.Result.text("""{"sent": true}""")
            }
            val sender = scriptedSender(
                { toolCalls("send_email", "log_event") },
                { throw TransientAiException("503 from provider") },
                { toolCalls("send_email", "log_event") },
                { text("done") },
            )
            val executor = Executors.newSingleThreadExecutor()
            try {
                val call = executor.submit<String> {
                    createObject(
                        sender, String::class.java, listOf(hungEmail, logEvent),
                        parallel = true, perToolTimeout = Duration.ofMillis(50),
                        llmTimeout = Duration.ofSeconds(1),
                    )
                }
                // Without a bound the retry would wait for the hung tool forever
                assertEquals("done", call.get(10, TimeUnit.SECONDS))
                // The hung call was still running, so the retry ran it again
                assertEquals(2, runs.get())
            } finally {
                release.countDown()
                executor.shutdownNow()
            }
        }
    }

    @Nested
    inner class SlowToolAndLlmTimeout {

        @Test
        fun `slow tool that outlasts the LLM timeout runs exactly once`() {
            val runs = AtomicInteger()
            val slowEmail = TestTool("send_email", "Sends an email") {
                runs.incrementAndGet()
                // Longer than the LLM timeout, so the first attempt times out while the tool runs,
                // and shorter than the retry's wait for it
                Thread.sleep(1_500)
                Tool.Result.text("""{"sent": true}""")
            }
            // The timed-out attempt keeps running in the background, so answer by content, not by turn
            val sender = LlmMessageSender { messages, _ ->
                if (messages.any { it is ToolResultMessage }) text("done") else toolCall("call_1")
            }
            val result = createObject(
                sender, String::class.java, listOf(slowEmail),
                llmTimeout = Duration.ofSeconds(1),
            )
            assertEquals("done", result)
            assertEquals(1, runs.get())
        }
    }

    @Nested
    inner class InterruptedWait {

        @Test
        fun `interrupt while waiting ends the call without another attempt`() {
            val release = CountDownLatch(1)
            val hungEmail = TestTool("send_email", "Sends an email") {
                release.await()
                Tool.Result.text("""{"sent": true}""")
            }
            val modelCalls = AtomicInteger()
            val failedOnce = CountDownLatch(1)
            val sender = LlmMessageSender { _, _ ->
                when (modelCalls.incrementAndGet()) {
                    1 -> toolCalls("send_email", "log_event")
                    2 -> {
                        failedOnce.countDown()
                        throw TransientAiException("503 from provider")
                    }
                    else -> text("done")
                }
            }
            val executor = Executors.newSingleThreadExecutor()
            try {
                val caller = AtomicReference<Thread>()
                val call = executor.submit<Pair<Throwable?, Boolean>> {
                    caller.set(Thread.currentThread())
                    val thrown = runCatching {
                        createObject(
                            sender, String::class.java, listOf(hungEmail, logEvent),
                            parallel = true, perToolTimeout = Duration.ofMillis(50),
                            llmTimeout = Duration.ofSeconds(30),
                        )
                    }.exceptionOrNull()
                    thrown to Thread.interrupted()
                }
                assertTrue(failedOnce.await(10, TimeUnit.SECONDS))
                // Give the retry time to reach the wait for the hung tool
                Thread.sleep(300)
                caller.get().interrupt()
                val (thrown, interrupted) = call.get(10, TimeUnit.SECONDS)
                assertInstanceOf(IllegalStateException::class.java, thrown, "the wait's exception, not a retry's")
                assertEquals(2, modelCalls.get(), "no attempt after the interrupt")
                assertTrue(interrupted, "the interrupt flag is restored")
            } finally {
                release.countDown()
                executor.shutdownNow()
            }
        }

        @Test
        fun `interrupted wait throws and keeps the interrupt flag`() {
            val completedToolCalls = CompletedToolCalls()
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val hung = completedToolCalls.guard(TestTool("send_email", "Sends an email") {
                started.countDown()
                release.await()
                Tool.Result.text("""{"sent": true}""")
            })
            val executor = Executors.newFixedThreadPool(2)
            try {
                executor.submit { hung.call("{}", ToolCallContext.EMPTY) }
                assertTrue(started.await(10, TimeUnit.SECONDS))
                val outcome = executor.submit<Pair<Throwable?, Boolean>> {
                    Thread.currentThread().interrupt()
                    val thrown = runCatching { completedToolCalls.startAttempt(Duration.ofSeconds(30)) }.exceptionOrNull()
                    thrown to Thread.interrupted()
                }.get(10, TimeUnit.SECONDS)
                val (thrown, interrupted) = outcome
                assertInstanceOf(IllegalStateException::class.java, thrown)
                assertTrue(interrupted, "the interrupt flag is restored")
            } finally {
                release.countDown()
                executor.shutdownNow()
            }
        }
    }

    @Nested
    inner class ConcurrentCalls {

        @ParameterizedTest(name = "parallel tool loop: {0}")
        @ValueSource(booleans = [false, true])
        fun `concurrent calls sharing a tool keep their own results`(parallel: Boolean) {
            val sent = ConcurrentHashMap<String, AtomicInteger>()
            val sharedEmail = TestTool("send_email", "Sends an email") { args ->
                sent.computeIfAbsent(args) { AtomicInteger() }.incrementAndGet()
                Tool.Result.text("""{"sent": true}""")
            }
            val executor = Executors.newFixedThreadPool(4)
            try {
                val calls = (1..4).map { n ->
                    executor.submit {
                        val to = """{"to":"user$n@example.com"}"""
                        val sender = scriptedSender(
                            { toolCall("call_1", to) },
                            { throw TransientAiException("503 from provider") },
                            { toolCall("call_2", to) },
                            { text("done") },
                        )
                        createObject(sender, String::class.java, listOf(sharedEmail), parallel = parallel)
                    }
                }
                calls.forEach { it.get(30, TimeUnit.SECONDS) }
            } finally {
                executor.shutdown()
            }
            assertEquals(4, sent.size)
            assertTrue(sent.values.all { it.get() == 1 })
        }
    }


    @Nested
    inner class OtherCreateMethods {

        @ParameterizedTest(name = "{0}")
        @EnumSource(CreateMethod::class)
        fun `transient model error does not run the tool again`(method: CreateMethod) {
            var retried = false
            val sender = scriptedSender(
                { toolCall("call_1") },
                { throw TransientAiException("503 from provider") },
                { retried = true; toolCall("call_2") },
                { text("done") },
            )
            val operations = operations(sender, String::class.java)
            val messages = listOf(UserMessage("Email the customer once"))
            val interaction = interaction(listOf(sendEmail))
            val agentProcess = agentProcess()
            val output = when (method) {
                CreateMethod.IF_POSSIBLE -> operations.createObjectIfPossible(
                    messages, interaction, String::class.java, agentProcess, null,
                ).getOrThrow()
                CreateMethod.WITH_THINKING -> operations.createObjectWithThinking(
                    messages, interaction, String::class.java, agentProcess, null,
                ).result
            }
            assertEquals("done", output)
            assertTrue(retried, "the model call was retried")
            assertEquals(1, emailsSent.size)
        }
    }

    /**
     * Not createObjectIfPossibleWithThinking: it returns every exception as a failed result,
     * so a transient model error is not retried there.
     */
    enum class CreateMethod { IF_POSSIBLE, WITH_THINKING }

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
        val turn = AtomicInteger()
        return LlmMessageSender { messages, _ -> turns[turn.getAndIncrement()](messages) }
    }

    private fun toolCall(id: String, arguments: String = """{"to":"a@example.com"}""") = LlmMessageResponse(
        message = AssistantMessageWithToolCalls(
            content = " ",
            toolCalls = listOf(ToolCall(id, "send_email", arguments)),
        ),
        textContent = "",
    )

    private fun toolCalls(vararg toolNames: String) = LlmMessageResponse(
        message = AssistantMessageWithToolCalls(
            content = " ",
            toolCalls = toolNames.mapIndexed { i, name -> ToolCall("call_$i", name, """{"to":"a@example.com"}""") },
        ),
        textContent = "",
    )

    private fun text(content: String) = LlmMessageResponse(message = AssistantMessage(content), textContent = content)

    private fun <O> createObject(sender: LlmMessageSender, outputClass: Class<O>, tool: Tool): O =
        createObject(sender, outputClass, listOf(tool))

    private fun <O> createObject(
        sender: LlmMessageSender,
        outputClass: Class<O>,
        tools: List<Tool> = listOf(sendEmail),
        parallel: Boolean = false,
        perToolTimeout: Duration = Duration.ofSeconds(30),
        llmTimeout: Duration? = null,
    ): O = operations(sender, outputClass, parallel, perToolTimeout).createObject(
        messages = listOf(UserMessage("Email the customer once")),
        interaction = interaction(tools, llmTimeout),
        outputClass = outputClass,
        agentProcess = agentProcess(),
        action = null,
    )

    private fun interaction(tools: List<Tool>, llmTimeout: Duration? = null) = LlmInteraction(
        id = InteractionId("completed-tool-calls"),
        tools = tools,
        llm = LlmOptions(timeout = llmTimeout),
    )

    private fun operations(
        sender: LlmMessageSender,
        outputClass: Class<*>,
        parallel: Boolean = false,
        perToolTimeout: Duration = Duration.ofSeconds(30),
    ): TestableToolLoopLlmOperations {
        val modelProvider = mockk<ModelProvider>()
        every { modelProvider.getLlm(any()) } returns
            SpringAiLlmService("test", "provider", FakeChatModel("unused"), DefaultOptionsConverter)
        return TestableToolLoopLlmOperations(
            modelProvider = modelProvider,
            toolDecorator = DefaultToolDecorator(),
            objectMapper = objectMapper,
            messageSender = sender,
            outputConverter = if (outputClass == Reply::class.java) replyConverter() else null,
            maybeReturnConverter = textMaybeReturnConverter(),
            toolLoopFactory = toolLoopFactory(parallel, perToolTimeout),
        )
    }

    private fun toolLoopFactory(parallel: Boolean, perToolTimeout: Duration): ToolLoopFactory = ToolLoopFactory.create(
        ToolLoopConfiguration(
            type = if (parallel) ToolLoopConfiguration.ToolLoopType.PARALLEL else ToolLoopConfiguration.ToolLoopType.DEFAULT,
            parallel = ToolLoopConfiguration.ParallelModeProperties(perToolTimeout = perToolTimeout),
        ),
        ExecutorAsyncer(Executors.newCachedThreadPool()),
        AutoCorrectionPolicy(),
    )

    /** For the IfPossible methods: any text is a successful result. */
    @Suppress("UNCHECKED_CAST")
    private fun textMaybeReturnConverter(): OutputConverter<MaybeReturn<*>> =
        object : OutputConverter<MaybeReturn<String>> {
            override fun convert(source: String): MaybeReturn<String> = MaybeReturn(success = source)
            override fun getFormat(): String = "Return text"
        } as OutputConverter<MaybeReturn<*>>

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
