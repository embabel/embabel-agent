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
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.AgentProcessStatusCode
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.core.support.InMemoryBlackboard
import com.embabel.agent.core.support.SimpleAgentProcess
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.spi.loop.support.DefaultToolLoop
import com.embabel.agent.spi.support.DefaultPlannerFactory
import com.embabel.agent.test.integration.IntegrationTestUtils.dummyPlatformServices
import com.embabel.chat.AssistantMessageWithToolCalls
import com.embabel.chat.ToolCall
import com.embabel.chat.UserMessage
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertNull

data class SequenceTestReply(val text: String)

/**
 * Stopping a running tool loop with `terminateAction` plus `kill`, as it works today.
 * The counterpart to the kill test proposed in #2363.
 */
class ToolLoopTerminationSequenceTest {

    private val objectMapper = jacksonObjectMapper()

    @AfterEach
    fun cleanup() {
        AgentProcess.remove()
    }

    /**
     * A real [SimpleAgentProcess] whose single action runs a [DefaultToolLoop].
     * The model asks for two tools, `first` then `second`, and would then reply.
     * Tool `first` calls `terminateAction` and `kill`, the way a stop request arriving during the loop would.
     */
    @Test
    fun `terminateAction plus kill during a tool loop starts no further tool or model call`() {
        val toolsCalled = CopyOnWriteArrayList<String>()
        val sender = MockLlmMessageSender(
            listOf(
                LlmMessageResponse(
                    message = AssistantMessageWithToolCalls(
                        content = " ",
                        toolCalls = listOf(ToolCall("1", "first", "{}"), ToolCall("2", "second", "{}")),
                    ),
                    textContent = "",
                ),
                MockLlmMessageSender.textResponse("reply"),
            )
        )
        lateinit var process: SimpleAgentProcess
        val first = MockTool("first", "Stops the action and kills the process") {
            toolsCalled += "first"
            process.terminateAction("stop requested")
            process.kill()
            Tool.Result.text("done")
        }
        val second = MockTool("second", "Must not run") {
            toolsCalled += "second"
            Tool.Result.text("done")
        }
        process = processRunning { runLoop(sender, first, second) }

        process.run()

        // The loop checks the action signal before the next tool call: `second` never runs
        assertEquals(listOf("first"), toolsCalled)
        assertEquals(1, sender.historiesSent.size, "No model call may start after the stop")
        assertNull(process.lastResult() as? SequenceTestReply, "A stopped action produces no result")
        assertEquals(1, process.history.size, "The stopped action must not run again")
        // KILLED does not survive: the end of the action sets RUNNING again,
        // and with no other action to reach the goal the process ends stuck
        assertEquals(AgentProcessStatusCode.STUCK, process.status)
    }

    private fun processRunning(chatTurn: () -> String): SimpleAgentProcess {
        val chatAgent = agent("SequenceTest", description = "Runs a tool loop in one action") {
            transformation<UserInput, SequenceTestReply>(name = "chat_turn") {
                SequenceTestReply(chatTurn())
            }
            goal(name = "reply", description = "Reply to the user", satisfiedBy = SequenceTestReply::class)
        }
        val blackboard = InMemoryBlackboard()
        blackboard += UserInput("hello")
        return SimpleAgentProcess(
            id = "termination-sequence-test",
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
}
