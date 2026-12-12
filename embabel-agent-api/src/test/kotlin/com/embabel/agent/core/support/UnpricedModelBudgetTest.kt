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
package com.embabel.agent.core.support

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.Budget
import com.embabel.agent.core.EarlyTerminationPolicy
import com.embabel.agent.core.EmbeddingInvocation
import com.embabel.agent.core.LlmInvocation
import com.embabel.agent.core.ProcessControl
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.core.Usage
import com.embabel.agent.spi.support.DefaultPlannerFactory
import com.embabel.agent.spi.support.persistence.ProcessOptionsSnapshot
import com.embabel.agent.support.SimpleTestAgent
import com.embabel.agent.test.integration.IntegrationTestUtils.dummyPlatformServices
import com.embabel.common.ai.model.EmbeddingServiceMetadata
import com.embabel.common.ai.model.LlmMetadata
import com.embabel.common.ai.model.NativeUsage
import com.embabel.common.ai.model.PerTokenPricingModel
import com.embabel.common.ai.model.PricingModel
import com.embabel.common.util.EmbabelObjectMapperHolder
import com.embabel.agent.spi.support.InMemoryAgentProcessRepository
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import kotlin.jvm.internal.DefaultConstructorMarker

/**
 * A model without a price stops a run only under a cost limit the caller set; under the default
 * limit each process logs it once per model and the cost is reported as incomplete.
 */
class UnpricedModelBudgetTest {

    private val platformServices = dummyPlatformServices()
    private val logger = LoggerFactory.getLogger(EarlyTerminationPolicy::class.java) as Logger
    private val warnings = ListAppender<ILoggingEvent>()

    @BeforeEach
    fun captureWarnings() {
        warnings.start()
        logger.addAppender(warnings)
    }

    @AfterEach
    fun releaseWarnings() {
        logger.detachAppender(warnings)
    }

    private fun process(options: ProcessOptions = ProcessOptions(), id: String = "p", parentId: String? = null) =
        SimpleAgentProcess(
            id = id,
            parentId = parentId,
            agent = SimpleTestAgent,
            processOptions = options,
            blackboard = InMemoryBlackboard(),
            platformServices = platformServices,
            plannerFactory = DefaultPlannerFactory,
        ).also { platformServices.agentProcessRepository.save(it) }

    private fun call(model: String, pricing: PricingModel?, promptTokens: Int = 10) = LlmInvocation(
        LlmMetadata(model, "provider", pricingModel = pricing),
        Usage(promptTokens, 5, null),
        timestamp = Instant.now(),
        runningTime = Duration.ZERO,
    )

    private fun check(process: AgentProcess) =
        process.processOptions.processControl.earlyTerminationPolicy.shouldTerminate(process)

    private fun warningsAbout(model: String) =
        warnings.list.count { it.level == Level.WARN && it.formattedMessage.contains("'$model'") }

    private fun warningsFrom(processId: String) =
        warnings.list.count { it.level == Level.WARN && it.formattedMessage.startsWith("Process $processId:") }

    @Test
    fun `default budget warns once per unpriced model and keeps going`() {
        val process = process()
        process.recordLlmInvocation(call("unpriced-a", null))
        process.recordLlmInvocation(call("unpriced-a", null))
        process.recordLlmInvocation(call("unpriced-b", null))

        assertNull(check(process))
        assertNull(check(process))

        assertEquals(1, warningsAbout("unpriced-a"))
        assertEquals(1, warningsAbout("unpriced-b"))
        assertTrue(process.costInfoString(false).contains("incomplete"), process.costInfoString(false))
    }

    @Test
    fun `an explicit two-dollar limit stops on an unpriced model, however it was set`() {
        listOf(
            Budget(cost = 2.0),
            Budget().withCost(2.0),
            Budget().copy(cost = 2.0),
            Budget(2.0, Budget.DEFAULT_ACTION_LIMIT, Budget.DEFAULT_TOKEN_LIMIT),
        ).forEachIndexed { index, budget ->
            val process = process(ProcessOptions().withBudget(budget), id = "explicit-$index")
            process.recordLlmInvocation(call("unpriced", null))
            val termination = check(process)
            assertNotNull(termination, "$budget")
            assertTrue(termination!!.reason.contains("unpriced"), termination.reason)
        }
    }

    @Test
    fun `the stop reason names unpriced models in alphabetical order`() {
        val process = process(ProcessOptions(budget = Budget(cost = 2.0)))
        process.recordLlmInvocation(call("zeta", null))
        process.recordLlmInvocation(call("alpha", null))

        assertEquals("Cannot enforce monetary budget: no price for alpha, zeta", check(process)?.reason)
    }

    @Test
    fun `an infinite limit disables the monetary check`() {
        val process = process(ProcessOptions(budget = Budget(cost = Double.POSITIVE_INFINITY)))
        process.recordLlmInvocation(call("unpriced", null))
        process.recordLlmInvocation(call("priced", PricingModel.usdPer1MTokens(1_000_000.0, 0.0)))

        assertNull(check(process))
        assertEquals(0, warningsAbout("unpriced"))
    }

    @Test
    fun `an explicit zero price continues under an explicit limit`() {
        val process = process(ProcessOptions(budget = Budget(cost = 1.0)))
        process.recordLlmInvocation(call("local", PricingModel.ALL_YOU_CAN_EAT))

        assertNull(check(process))
    }

    @Test
    fun `an unpriced embedding in a child process warns under the default and stops under a set limit`() {
        val embedding = EmbeddingInvocation(
            EmbeddingServiceMetadata("unpriced-embedding", "provider"),
            Usage(100, 0, null),
            timestamp = Instant.now(),
            runningTime = Duration.ZERO,
        )
        val defaultParent = process(id = "default-parent")
        process(id = "default-child", parentId = "default-parent").recordEmbeddingInvocation(embedding)
        assertNull(check(defaultParent))
        assertEquals(1, warningsAbout("unpriced-embedding"))

        val strictParent = process(ProcessOptions(budget = Budget(cost = 5.0)), id = "strict-parent")
        process(id = "strict-child", parentId = "strict-parent").recordEmbeddingInvocation(embedding)
        assertTrue(check(strictParent)!!.reason.contains("unpriced-embedding"))
    }

    @Test
    fun `known spend, token and action limits still apply alongside an unpriced model`() {
        val overSpent = process()
        overSpent.recordLlmInvocation(call("unpriced", null))
        overSpent.recordLlmInvocation(call("priced", PricingModel.usdPer1MTokens(1_000_000.0, 0.0)))
        val spend = check(overSpent)
        assertTrue(spend!!.reason.contains("Exceeded budget"), spend.reason)

        val overTokens = process(ProcessOptions(budget = Budget(tokens = 10)), id = "tokens")
        overTokens.recordLlmInvocation(call("unpriced", null, promptTokens = 20))
        assertTrue(check(overTokens)!!.reason.contains("Max tokens"))

        val busy = mockk<AgentProcess> { every { history.size } returns 3 }
        assertNotNull(Budget(actions = 2).earlyTerminationPolicy().shouldTerminate(busy))
    }

    @Test
    fun `a budget stop marks an incomplete or estimated cost`() {
        val incomplete = process(id = "incomplete")
        incomplete.recordLlmInvocation(call("unpriced", null))
        incomplete.recordLlmInvocation(call("priced", PricingModel.usdPer1MTokens(1_000_000.0, 0.0)))
        assertEquals(
            "Exceeded budget of \$2.0000: cost=\$10.0000 (incomplete: no price for unpriced)",
            check(incomplete)?.reason,
        )

        val estimated = process(ProcessOptions(budget = Budget(cost = 0.001)), id = "estimated")
        val writes = NativeUsage(cacheWriteUnknownTtlInputTokens = 1_000)
        estimated.recordLlmInvocation(
            call("anthropic", PerTokenPricingModel(2.0, 10.0, null, 8.0, 4.0)).copy(
                usage = Usage(1_000, 0, null, cacheWriteInputTokens = 1_000, billableUsage = writes),
            ),
        )
        // 1,000 writes at the higher of the two write rates, $8 per million.
        assertEquals(
            "Exceeded budget of \$0.0010: cost=\$0.0080 (estimate: cache write TTL unknown)",
            check(estimated)?.reason,
        )
    }

    @Test
    fun `withBudget applies the new limits unless the process control was customised`() {
        val tight = process(ProcessOptions().withBudget(Budget(cost = 0.10)), id = "tight")
        tight.recordLlmInvocation(call("priced", PricingModel.usdPer1MTokens(50_000.0, 0.0)))
        assertTrue(check(tight)?.reason?.contains("Exceeded budget") == true, "${check(tight)}")

        val custom = EarlyTerminationPolicy.maxActions(7)
        val options = ProcessOptions(processControl = ProcessControl(earlyTerminationPolicy = custom))
        assertEquals(custom, options.withBudget(Budget(cost = 0.10)).processControl.earlyTerminationPolicy)
    }

    @Test
    fun `Budget calls compiled against 1_5 keep whether the cost was left out`() {
        val type = Budget::class.java
        val d = Double::class.javaPrimitiveType!!
        val i = Int::class.javaPrimitiveType!!
        // Budget(actions = 5, tokens = 1000): bit 0 set means the cost was omitted.
        val synthetic = type.getDeclaredConstructor(d, i, i, i, DefaultConstructorMarker::class.java)
        val omitted = synthetic.newInstance(0.0, 5, 1000, 0b001, null) as Budget
        val given = synthetic.newInstance(2.0, 5, 1000, 0b110, null) as Budget
        val copyDefault = type.getMethod("copy\$default", type, d, i, i, i, Any::class.java)
        val copiedKeepingCost = copyDefault.invoke(null, Budget(), 0.0, 9, 0, 0b101, null) as Budget
        val copiedWithCost = copyDefault.invoke(null, Budget(), 2.0, 0, 0, 0b110, null) as Budget
        type.getMethod("copy", d, i, i)

        assertEquals(5, omitted.actions)
        assertEquals(Budget.DEFAULT_COST_LIMIT, omitted.cost)
        assertEquals(9, copiedKeepingCost.actions)
        listOf(omitted to false, given to true, copiedKeepingCost to false, copiedWithCost to true)
            .forEachIndexed { index, (budget, stops) ->
                val process = process(ProcessOptions(budget = budget), id = "compat-$index")
                process.recordLlmInvocation(call("unpriced", null))
                assertEquals(stops, check(process) != null, "$budget")
            }
    }

    @Test
    fun `snapshot JSON keeps whether the cost limit was set, and older JSON restores as the default`() {
        val mapper = EmbabelObjectMapperHolder.createDefault().get()
        listOf(Budget(), Budget(cost = 2.0)).forEach {
            assertEquals(it, mapper.readValue(mapper.writeValueAsString(it), Budget::class.java))
        }
        val older = mapper.readValue("""{"cost":2.0,"actions":50,"tokens":1000000}""", Budget::class.java)
        assertEquals(Budget(), older)
    }

    @Test
    fun `an invocation reports whether its cost is known and whether it is an estimate`() {
        val unknownTtl = Usage(50, 0, null, cacheWriteInputTokens = 50,
            billableUsage = NativeUsage(inputTokens = 0, cacheWriteUnknownTtlInputTokens = 50))
        val estimated = call("priced", PricingModel.usdPer1MTokens(1.0, 1.0)).copy(usage = unknownTtl)
        assertTrue(estimated.costEstimated && estimated.costKnown)
        val unpriced = call("unpriced", null)
        assertTrue(!unpriced.costEstimated && !unpriced.costKnown)
    }

    @Test
    fun `copying options with a budget applies that budget's limits`() {
        val strict = process(ProcessOptions().copy(budget = Budget(cost = 2.0)), id = "copy-strict")
        strict.recordLlmInvocation(call("unpriced", null))
        assertNotNull(check(strict), "an explicit budget passed to copy must stop on an unpriced model")

        val tight = process(ProcessOptions().copy(budget = Budget(cost = 0.10)), id = "copy-tight")
        tight.recordLlmInvocation(call("priced", PricingModel.usdPer1MTokens(50_000.0, 0.0)))
        assertTrue(check(tight)?.reason?.contains("Exceeded budget") == true, "${check(tight)}")
    }

    @Test
    fun `budget JSON from 1_5 without cost or the set flag restores the default limit`() {
        val mapper = EmbabelObjectMapperHolder.createDefault().get()
        assertEquals(Budget(actions = 10), mapper.readValue("""{"actions":10}""", Budget::class.java))
        // Legacy JSON carries no set flag, so it restores as the default (warning) limit.
        val legacy = mapper.readValue("""{"cost":1.0,"actions":50,"tokens":1000000}""", Budget::class.java)
        val process = process(ProcessOptions(budget = legacy), id = "legacy")
        process.recordLlmInvocation(call("unpriced", null))
        assertNull(check(process))
    }

    @Test
    fun `Budget equality and hash follow data-class rules for doubles`() {
        assertEquals(Budget(cost = Double.NaN), Budget(cost = Double.NaN))
        assertNotEquals(Budget(cost = 0.0), Budget(cost = -0.0))
        assertEquals(Budget(cost = 1.0).hashCode(), Budget(cost = 1.0).hashCode())
    }

    @Test
    fun `a child and its parent each warn once about the child's unpriced model`() {
        val parent = process(id = "warn-parent")
        val child = process(id = "warn-child", parentId = "warn-parent")
        child.recordLlmInvocation(call("unpriced-child", null))
        repeat(2) {
            assertNull(check(child))
            assertNull(check(parent))
        }
        assertEquals(1, warningsFrom("warn-child"))
        assertEquals(1, warningsFrom("warn-parent"))
    }

    @Test
    fun `a process outside AbstractAgentProcess is warned once, not on every check`() {
        val other = mockk<AgentProcess>(relaxed = true) {
            every { id } returns "other"
            every { parentId } returns null
            every { unpricedModels() } returns setOf("unpriced-other")
            every { totalCost() } returns 0.0
            every { processContext.platformServices.agentProcessRepository } returns InMemoryAgentProcessRepository()
        }
        val policy = Budget().earlyTerminationPolicy()
        assertNull(policy.shouldTerminate(other))
        assertNull(policy.shouldTerminate(other))
        assertEquals(1, warningsAbout("unpriced-other"))
    }

    @Test
    fun `the summary is incomplete when an unpriced call shares a priced model's name`() {
        val parent = process(id = "same-name-parent")
        parent.recordLlmInvocation(call("shared", PricingModel.ALL_YOU_CAN_EAT))
        process(id = "same-name-child", parentId = "same-name-parent").recordLlmInvocation(call("shared", null))
        assertTrue(parent.costInfoString(false).contains("incomplete"), parent.costInfoString(false))

        val embeddings = process(id = "embedding-same-name")
        fun embedding(pricing: PricingModel?) = EmbeddingInvocation(
            EmbeddingServiceMetadata("shared-embedding", "provider", pricingModel = pricing),
            Usage(100, 0, null),
            timestamp = Instant.now(),
            runningTime = Duration.ZERO,
        )
        embeddings.recordEmbeddingInvocation(embedding(PricingModel.ALL_YOU_CAN_EAT))
        embeddings.recordEmbeddingInvocation(embedding(null))
        assertTrue(embeddings.embeddingCostInfoString(false).contains("incomplete"), embeddings.embeddingCostInfoString(false))
    }

    @Test
    fun `an unpriced call is never called an estimate`() {
        val unknownTtl = Usage(50, 0, null, cacheWriteInputTokens = 50,
            billableUsage = NativeUsage(inputTokens = 0, cacheWriteUnknownTtlInputTokens = 50))
        assertFalse(call("unpriced", null).copy(usage = unknownTtl).costEstimated)
    }
}
