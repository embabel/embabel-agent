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
package com.embabel.agent.spi.support.persistence

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.AgentProcessStatusCode
import com.embabel.agent.core.Budget
import com.embabel.agent.core.EarlyTerminationPolicy
import com.embabel.agent.core.EmbeddingInvocation
import com.embabel.agent.core.LlmInvocation
import com.embabel.agent.core.ProcessControl
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.core.Usage
import com.embabel.agent.core.support.DslWaitingAgent
import com.embabel.agent.core.support.InMemoryBlackboard
import com.embabel.agent.core.support.SimpleAgentProcess
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.spi.support.DefaultPlannerFactory
import com.embabel.agent.test.integration.IntegrationTestUtils.dummyPlatformServices
import com.embabel.common.ai.model.EmbeddingServiceMetadata
import com.embabel.common.ai.model.LlmMetadata
import com.embabel.common.ai.model.NativeUsage
import com.embabel.common.ai.model.PricingModel
import com.embabel.common.util.EmbabelObjectMapperHolder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import java.time.Instant

/** What a saved process remembers about its budget, unpriced models and warnings. */
class BudgetSnapshotTest {

    private val objectMapper = EmbabelObjectMapperHolder.createDefault().get()
    private val blackboardSnapshotter = InMemoryBlackboardSnapshotter(
        BlackboardEntrySerializerResolver(serializers = emptyList(), fallback = JacksonBlackboardEntrySerializer(objectMapper)),
    )
    private val factory = AgentProcessSnapshotFactory(blackboardSnapshotter)
    private val restorer = AgentProcessSnapshotRestorer(blackboardSnapshotter)
    private val serializer = JacksonAgentProcessStateSerializer(objectMapper)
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

    private fun waitingProcess(options: ProcessOptions, id: String) = SimpleAgentProcess(
        id = id,
        parentId = null,
        agent = DslWaitingAgent,
        processOptions = options,
        blackboard = InMemoryBlackboard().apply { this += UserInput("Rod") },
        platformServices = dummyPlatformServices(),
        plannerFactory = DefaultPlannerFactory,
    ).also { assertEquals(AgentProcessStatusCode.WAITING, it.run().status) }

    private fun saveAndRestore(process: AgentProcess): AgentProcess {
        val serialized = serializer.serialize(factory.snapshot(process, version = 1))
        return restorer.restore(serializer.deserialize(serialized), listOf(DslWaitingAgent), dummyPlatformServices())
    }

    private fun unpricedCall(usage: Usage = Usage(10, 5, null)) = LlmInvocation(
        LlmMetadata("unpriced", "provider"), usage, timestamp = Instant.now(), runningTime = Duration.ZERO,
    )

    private fun check(process: AgentProcess) =
        process.processOptions.processControl.earlyTerminationPolicy.shouldTerminate(process)

    private fun warningsAboutUnpriced() =
        warnings.list.count { it.level == Level.WARN && it.formattedMessage.contains("'unpriced'") }

    @Test
    fun `a snapshot saves the configured budget unchanged, whatever cost policy the process control adds`() {
        val added = ProcessOptions().let {
            it.copy(processControl = it.processControl.withAdditionalEarlyTerminationPolicy(EarlyTerminationPolicy.hardBudgetLimit(10.0)))
        }
        assertEquals(Budget(), ProcessOptionsSnapshot.from(added).budget, "an added $10 policy must not raise the $2 cap")

        val replaced = ProcessOptions(
            budget = Budget(cost = 5.0),
            processControl = ProcessControl(earlyTerminationPolicy = EarlyTerminationPolicy.hardBudgetLimit(1.0)),
        )
        assertEquals(Budget(cost = 5.0), ProcessOptionsSnapshot.from(replaced).budget, "a replacing policy must not lower the cap")
    }

    @Test
    fun `an explicit cap still stops after restore when an unpriced call came before the save`() {
        val process = waitingProcess(ProcessOptions(budget = Budget(cost = 1.0)), id = "explicit-cap")
        process.recordLlmInvocation(unpricedCall())

        val restored = saveAndRestore(process)

        val termination = check(restored)
        assertNotNull(termination, "the restored run forgot the unpriced call")
        assertTrue(termination!!.reason.contains("unpriced"), termination.reason)
    }

    @Test
    fun `a resumed run does not warn again about a model it already warned about`() {
        val process = waitingProcess(ProcessOptions(), id = "resumed")
        process.recordLlmInvocation(unpricedCall())
        check(process)

        val restored = saveAndRestore(process)
        restored.recordLlmInvocation(unpricedCall())
        check(restored)

        assertEquals(1, warningsAboutUnpriced())
    }

    @Test
    fun `snapshots saved before the unpriced-model fields still load`() {
        val process = waitingProcess(ProcessOptions(budget = Budget(cost = 1.0)), id = "older")
        val serialized = serializer.serialize(factory.snapshot(process, version = 1))
        val tree = objectMapper.readTree(serialized.payload) as ObjectNode
        tree.remove(listOf("unpricedLlmModels", "unpricedEmbeddingModels", "warnedUnpricedModels"))
        val older = serialized.copy(payload = objectMapper.writeValueAsBytes(tree))

        val restored = restorer.restore(serializer.deserialize(older), listOf(DslWaitingAgent), dummyPlatformServices())

        assertEquals(Budget(cost = 1.0), restored.processOptions.budget)
        assertEquals(emptySet<String>(), restored.unpricedModels())
    }

    @Test
    fun `a restored unpriced embedding stays out of the LLM summary`() {
        val process = waitingProcess(ProcessOptions(), id = "restored-embedding")
        process.recordEmbeddingInvocation(
            EmbeddingInvocation(
                EmbeddingServiceMetadata("unpriced-embedding", "provider"),
                Usage(100, 0, null),
                timestamp = Instant.now(),
                runningTime = Duration.ZERO,
            )
        )

        val restored = saveAndRestore(process)

        assertEquals(setOf("unpriced-embedding"), restored.unpricedModels())
        assertEquals(emptySet<String>(), restored.unpricedLlmModels())
        assertFalse(restored.costInfoString(false).contains("incomplete"), restored.costInfoString(false))
        assertTrue(restored.embeddingCostInfoString(false).contains("incomplete"), restored.embeddingCostInfoString(false))
    }

    @Test
    fun `the cost summary of a restored process still says incomplete`() {
        val process = waitingProcess(ProcessOptions(), id = "restored-summary")
        process.recordLlmInvocation(unpricedCall())

        val restored = saveAndRestore(process)

        assertEquals(setOf("unpriced"), restored.unpricedModels())
        val summary = restored.costInfoString(false)
        assertTrue(summary.contains("incomplete"), summary)
    }

    @Test
    fun `an unpriced call makes the summary incomplete, not an estimate`() {
        val process = waitingProcess(ProcessOptions(), id = "summary")
        val unknownTtl = Usage(50, 0, null, cacheWriteInputTokens = 50,
            billableUsage = NativeUsage(inputTokens = 0, cacheWriteUnknownTtlInputTokens = 50))
        process.recordLlmInvocation(unpricedCall(unknownTtl))

        val summary = process.costInfoString(false)
        assertTrue(summary.contains("incomplete"), summary)
        assertFalse(summary.contains("estimate"), summary)

        val priced = LlmInvocation(LlmMetadata("priced", "provider", pricingModel = PricingModel.usdPer1MTokens(1.0, 1.0)),
            unknownTtl, timestamp = Instant.now(), runningTime = Duration.ZERO)
        process.recordLlmInvocation(priced)
        assertTrue(process.costInfoString(false).contains("estimate"), process.costInfoString(false))
    }
}
