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
package com.embabel.agent.tools.process

import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.progressive.UnfoldingTool
import com.embabel.agent.core.AgentProcess.Companion.withCurrent
import com.embabel.agent.core.Budget
import com.embabel.agent.core.LlmInvocation
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.core.Usage
import com.embabel.agent.core.support.InMemoryBlackboard
import com.embabel.agent.core.support.SimpleAgentProcess
import com.embabel.agent.spi.support.DefaultPlannerFactory
import com.embabel.agent.support.SimpleTestAgent
import com.embabel.agent.test.integration.IntegrationTestUtils.dummyPlatformServices
import com.embabel.common.ai.model.LlmMetadata
import com.embabel.common.ai.model.NativeUsage
import com.embabel.common.ai.model.PerTokenPricingModel
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

class AgentProcessToolsTest {

    private fun createAgentProcess(processOptions: ProcessOptions = ProcessOptions()) = SimpleAgentProcess(
        id = "test",
        agent = SimpleTestAgent,
        processOptions = processOptions,
        blackboard = InMemoryBlackboard(),
        platformServices = dummyPlatformServices(),
        plannerFactory = DefaultPlannerFactory,
        parentId = null,
    )

    private fun SimpleAgentProcess.recordCall(model: LlmMetadata, usage: Usage) =
        recordLlmInvocation(LlmInvocation(model, usage, timestamp = Instant.now(), runningTime = Duration.ZERO))

    private fun reportOf(agentProcess: SimpleAgentProcess, toolName: String): String = agentProcess.withCurrent {
        val tool = (AgentProcessTools().create() as UnfoldingTool).innerTools.single { it.definition.name == toolName }
        (tool.call("{}") as Tool.Result.Text).content
    }

    private val unpricedModel = LlmMetadata("local-llm", "provider")

    @Nested
    inner class UnfoldingStructure {

        @Test
        fun `should create UnfoldingTool with inner tools`() {
            val tool = AgentProcessTools().create()

            assertThat(tool).isInstanceOf(UnfoldingTool::class.java)
            assertThat(tool.definition.name).isEqualTo("agent_process")

            val matryoshka = tool as UnfoldingTool
            assertThat(matryoshka.innerTools).isNotEmpty()

            val toolNames = matryoshka.innerTools.map { it.definition.name }
            assertThat(toolNames).contains(
                "process_status",
                "process_budget",
                "process_cost",
                "process_history",
            )
        }
    }

    @Nested
    inner class StatusOperation {

        @Test
        fun `should show process status and runtime`() {
            val agentProcess = createAgentProcess()

            agentProcess.withCurrent {
                val tools = AgentProcessTools().create() as UnfoldingTool
                val statusTool = tools.innerTools.find { it.definition.name == "process_status" }!!

                val result = statusTool.call("{}")

                assertThat(result).isInstanceOf(Tool.Result.Text::class.java)
                val text = (result as Tool.Result.Text).content
                assertThat(text).contains("Process ID:")
                assertThat(text).contains("Status:")
                assertThat(text).contains("Running time:")
            }
        }
    }

    @Nested
    inner class BudgetOperation {

        @Test
        fun `should show budget limits and usage`() {
            val agentProcess = createAgentProcess()

            agentProcess.withCurrent {
                val tools = AgentProcessTools().create() as UnfoldingTool
                val budgetTool = tools.innerTools.find { it.definition.name == "process_budget" }!!

                val result = budgetTool.call("{}")

                assertThat(result).isInstanceOf(Tool.Result.Text::class.java)
                val text = (result as Tool.Result.Text).content
                assertThat(text).contains("Budget")
                assertThat(text).contains("Cost limit:")
                assertThat(text).contains("Action limit:")
            }
        }

        // The cost of an unpriced call is unknown, so its $0 must not read as exact spend or headroom.
        @Test
        fun `qualifies used and remaining cost when a model has no price`() {
            val agentProcess = createAgentProcess()
            agentProcess.recordCall(unpricedModel, Usage(1_000, 100, null))

            val text = reportOf(agentProcess, "process_budget")

            assertThat(text).contains("Used: \$0.0000 (incomplete: no price for local-llm)")
            assertThat(text).contains("Remaining: \$2.0000 (unknown: no price for local-llm)")
        }

        // An infinite cost limit stays unlimited whatever was spent, so its headroom needs no caveat (PR #2324 review).
        @Test
        fun `leaves an unlimited remaining cost unqualified when a model has no price`() {
            val agentProcess = createAgentProcess(ProcessOptions(budget = Budget(cost = Double.POSITIVE_INFINITY)))
            agentProcess.recordCall(unpricedModel, Usage(1_000, 100, null))

            val text = reportOf(agentProcess, "process_budget")

            assertThat(text.lines().map { it.trim() }).contains("Remaining: \$Infinity")
        }
    }

    @Nested
    inner class CostOperation {

        @Test
        fun `should show cost and token usage`() {
            val agentProcess = createAgentProcess()

            agentProcess.withCurrent {
                val tools = AgentProcessTools().create() as UnfoldingTool
                val costTool = tools.innerTools.find { it.definition.name == "process_cost" }!!

                val result = costTool.call("{}")

                assertThat(result).isInstanceOf(Tool.Result.Text::class.java)
                val text = (result as Tool.Result.Text).content
                assertThat(text).contains("Cost")
                assertThat(text).contains("Total cost:")
                assertThat(text).contains("Tokens used:")
            }
        }

        // Anthropic streams report cache writes without their lifetime; such a total is an upper bound.
        @Test
        fun `marks an estimated total and keeps six decimals`() {
            val agentProcess = createAgentProcess()
            val pricing = PerTokenPricingModel(2.0, 10.0, null, 8.0, 4.0)
            val writes = NativeUsage(cacheWriteUnknownTtlInputTokens = 1_000)
            agentProcess.recordCall(
                LlmMetadata("model", "provider", pricingModel = pricing),
                Usage(1_000, 0, null, cacheWriteInputTokens = 1_000, billableUsage = writes),
            )

            val text = reportOf(agentProcess, "process_cost")

            // 1,000 writes at the higher of the two write rates, $8 per million.
            assertThat(text).contains("Total cost: \$0.008000 (estimate: cache write TTL unknown)")
        }
    }

    @Nested
    inner class HistoryOperation {

        @Test
        fun `should show action history`() {
            val agentProcess = createAgentProcess()

            agentProcess.withCurrent {
                val tools = AgentProcessTools().create() as UnfoldingTool
                val historyTool = tools.innerTools.find { it.definition.name == "process_history" }!!

                val result = historyTool.call("{}")

                assertThat(result).isInstanceOf(Tool.Result.Text::class.java)
                val text = (result as Tool.Result.Text).content
                // May be empty for a fresh process
                assertThat(text).containsAnyOf("Action history", "No actions")
            }
        }
    }

    @Nested
    inner class NoAgentProcessContext {

        @Test
        fun `should return error when no AgentProcess available`() {
            val tools = AgentProcessTools().create() as UnfoldingTool
            val statusTool = tools.innerTools.find { it.definition.name == "process_status" }!!

            val result = statusTool.call("{}")

            assertThat(result).isInstanceOf(Tool.Result.Text::class.java)
            val text = (result as Tool.Result.Text).content
            assertThat(text).contains("No agent process")
        }
    }
}
