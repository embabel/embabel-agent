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
package com.embabel.agent.api.tool.agentic

import com.embabel.agent.api.event.observation.InternalObservabilityApi
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.agentic.playbook.PlaybookTool
import com.embabel.agent.api.tool.agentic.simple.SimpleAgenticTool
import com.embabel.agent.api.tool.agentic.state.StateMachineTool
import com.embabel.agent.api.tool.config.ToolLoopConfiguration
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.spi.loop.AutoCorrectionPolicy
import com.embabel.agent.spi.loop.MaxIterationsExceededException
import com.embabel.agent.spi.loop.ToolLoopFactory
import com.embabel.agent.spi.support.DefaultToolDecorator
import com.embabel.agent.spi.support.EndlessToolCallSender
import com.embabel.agent.spi.support.ExecutorAsyncer
import com.embabel.agent.spi.support.FakeChatModel
import com.embabel.agent.spi.support.LlmDataBindingProperties
import com.embabel.agent.spi.support.TestableToolLoopLlmOperations
import com.embabel.agent.spi.support.springai.SpringAiLlmService
import com.embabel.agent.support.SimpleTestAgent
import com.embabel.agent.test.integration.IntegrationTestUtils
import com.embabel.common.ai.model.DefaultOptionsConverter
import com.embabel.common.ai.model.LlmOptions
import com.embabel.common.ai.model.ModelProvider
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.concurrent.Executors

/**
 * An agentic tool's `withMaxIterations` decides where its own tool loop stops, over
 * `embabel.agent.platform.toolloop.max-iterations`; without it the setting applies.
 * The model is scripted to call the sub-tool forever, so only the cap ends the loop.
 */
@OptIn(InternalObservabilityApi::class)
class AgenticToolMaxIterationsTest {

    private enum class PollState { POLLING }

    private val maxIterationsSetting = 2

    private val sender = EndlessToolCallSender("poll")

    private val pollTool = Tool.create("poll", "Poll for completion") { Tool.Result.text("not done yet") }

    private fun runInAgentProcess(tool: Tool): MaxIterationsExceededException {
        val modelProvider = mockk<ModelProvider>()
        every { modelProvider.getLlm(any()) } returns
            SpringAiLlmService("test", "provider", FakeChatModel("unused"), DefaultOptionsConverter)
        val llmOperations = TestableToolLoopLlmOperations(
            modelProvider = modelProvider,
            toolDecorator = DefaultToolDecorator(),
            objectMapper = jacksonObjectMapper(),
            messageSender = sender,
            outputConverter = null,
            toolLoopFactory = ToolLoopFactory.create(
                ToolLoopConfiguration(maxIterations = maxIterationsSetting),
                ExecutorAsyncer(Executors.newCachedThreadPool()),
                AutoCorrectionPolicy(),
            ),
            // One attempt: the data-binding retry would rerun a loop that hit its cap.
            dataBindingProperties = LlmDataBindingProperties(maxAttempts = 1),
        )
        val platform = IntegrationTestUtils.dummyAgentPlatform(llmOperations = llmOperations)
        AgentProcess.set(platform.createAgentProcess(SimpleTestAgent, ProcessOptions(), emptyMap()))
        return assertThrows<MaxIterationsExceededException> { tool.call("{}") }
    }

    @AfterEach
    fun tearDown() {
        AgentProcess.remove()
    }

    @Test
    fun `SimpleAgenticTool stops at its own maxIterations`() {
        val tool = SimpleAgenticTool("poller", "Polls until done")
            .withTools(pollTool)
            .withMaxIterations(4)

        val exception = runInAgentProcess(tool)

        assertEquals(4, exception.maxIterations)
        assertEquals(4, sender.calls)
    }

    @Test
    fun `PlaybookTool stops at its own maxIterations`() {
        val tool = PlaybookTool("poller", "Polls until done")
            .withTools(pollTool)
            .withMaxIterations(4)

        val exception = runInAgentProcess(tool)

        assertEquals(4, exception.maxIterations)
        assertEquals(4, sender.calls)
    }

    @Test
    fun `StateMachineTool stops at its own maxIterations`() {
        val tool = StateMachineTool("poller", "Polls until done", PollState::class.java)
            .withInitialState(PollState.POLLING)
            .withGlobalTools(pollTool)
            .withMaxIterations(4)

        val exception = runInAgentProcess(tool)

        assertEquals(4, exception.maxIterations)
        assertEquals(4, sender.calls)
    }

    @Test
    fun `SimpleAgenticTool without its own cap stops at the max-iterations setting`() {
        val tool = SimpleAgenticTool("poller", "Polls until done")
            .withTools(pollTool)

        val exception = runInAgentProcess(tool)

        assertEquals(maxIterationsSetting, exception.maxIterations)
        assertEquals(maxIterationsSetting, sender.calls)
    }

    @Test
    fun `PlaybookTool without its own cap stops at the max-iterations setting`() {
        val tool = PlaybookTool("poller", "Polls until done")
            .withTools(pollTool)

        val exception = runInAgentProcess(tool)

        assertEquals(maxIterationsSetting, exception.maxIterations)
        assertEquals(maxIterationsSetting, sender.calls)
    }

    @Test
    fun `StateMachineTool without its own cap stops at the max-iterations setting`() {
        val tool = StateMachineTool("poller", "Polls until done", PollState::class.java)
            .withInitialState(PollState.POLLING)
            .withGlobalTools(pollTool)

        val exception = runInAgentProcess(tool)

        assertEquals(maxIterationsSetting, exception.maxIterations)
        assertEquals(maxIterationsSetting, sender.calls)
    }

    /**
     * Like `PromptRunner.withMaxToolIterations`, a cap of zero or less fails when it is set,
     * not later in a loop that ends before any model call.
     */
    @Test
    fun `a cap that is not positive is rejected when set`() {
        assertThrows<IllegalArgumentException> { SimpleAgenticTool("poller", "Polls until done").withMaxIterations(0) }
        assertThrows<IllegalArgumentException> { PlaybookTool("poller", "Polls until done").withMaxIterations(0) }
        assertThrows<IllegalArgumentException> {
            StateMachineTool("poller", "Polls until done", PollState::class.java).withMaxIterations(-1)
        }
        assertThrows<IllegalArgumentException> {
            AgenticExecutionConfig("poller", LlmOptions(), "Poll until done", emptyList(), maxIterations = 0)
        }
    }
}
