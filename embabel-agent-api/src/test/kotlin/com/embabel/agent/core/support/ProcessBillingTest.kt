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

import com.embabel.agent.api.common.billingLedger
import com.embabel.agent.api.common.PlatformServices
import com.embabel.agent.api.common.ToolsStats
import com.embabel.agent.api.event.ProcessKilledEvent
import com.embabel.agent.core.ActionInvocation
import com.embabel.agent.core.Agent
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.AgentProcessRepository
import com.embabel.agent.core.AgentProcessStatusCode
import com.embabel.agent.core.BillingState
import com.embabel.agent.core.BillingTotals
import com.embabel.agent.core.Blackboard
import com.embabel.agent.core.Budget
import com.embabel.agent.core.EmbeddingInvocation
import com.embabel.agent.core.LlmInvocation
import com.embabel.agent.core.ProcessBilling
import com.embabel.agent.core.ProcessContext
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.core.Usage
import com.embabel.agent.spi.support.SpringContextPlatformServices
import com.embabel.agent.spi.support.DefaultPlannerFactory
import com.embabel.agent.spi.support.InMemoryAgentProcessRepository
import com.embabel.agent.support.SimpleTestAgent
import com.embabel.agent.test.integration.IntegrationTestUtils.dummyPlatformServices
import com.embabel.common.ai.model.EmbeddingServiceMetadata
import com.embabel.common.ai.model.LlmMetadata
import com.embabel.common.ai.model.NativeUsage
import com.embabel.common.ai.model.PerTokenPricingModel
import com.embabel.common.ai.model.PricingModel
import com.embabel.common.util.EmbabelObjectMapperHolder
import com.embabel.plan.Goal
import com.embabel.plan.Planner
import com.embabel.plan.WorldState
import io.mockk.every
import io.mockk.mockk
import com.embabel.agent.spi.config.spring.ProcessRepositoryProperties
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Compares equal to every other instance, as a data-class repository would. */
private class AlwaysEqualRepository(delegate: AgentProcessRepository) : AgentProcessRepository by delegate {
    override fun equals(other: Any?) = other is AlwaysEqualRepository
    override fun hashCode() = 0
}

/**
 * Tests for [com.embabel.agent.core.ProcessBilling], [InvocationCostCollector], [BillingState],
 * [BillingTotals], and delegation from [AgentProcess] / [AbstractAgentProcess].
 *
 * Covers ownership (`platformServices.billingLedger`), invocation recording, single-pass roll-up totals,
 * unpriced and estimated flags, warned models, `state()` / `restore()`, and compatibility for
 * custom [AgentProcess] implementations.
 */
class ProcessBillingTest {

    private lateinit var countingRepository: CountingRepository
    private lateinit var platformServices: PlatformServices

    private val pricedLlm = LlmMetadata(
        name = "gpt-test",
        provider = "OpenAI",
        pricingModel = PricingModel.usdPer1MTokens(2.0, 10.0),
    )

    private val secondPricedLlm = LlmMetadata(
        name = "claude-test",
        provider = "Anthropic",
        pricingModel = PerTokenPricingModel(2.0, 10.0, null, 8.0, 4.0),
    )

    private val unpricedLlm = LlmMetadata(
        name = "local-llm",
        provider = "Local",
        pricingModel = null,
    )

    private val pricedEmbedding = EmbeddingServiceMetadata(
        name = "text-embedding-3-small",
        provider = "OpenAI",
        pricingModel = PricingModel.usdPer1MTokens(0.02, 0.0),
    )

    private val unpricedEmbedding = EmbeddingServiceMetadata(
        name = "local-embed",
        provider = "Local",
        pricingModel = null,
    )

    @BeforeEach
    fun setUp() {
        countingRepository = CountingRepository()
        val base = dummyPlatformServices()
        platformServices = object : PlatformServices by base {
            override val agentProcessRepository: AgentProcessRepository = countingRepository
        }
    }

    private val AgentProcess.billing: ProcessBilling
        get() = platformServices.billingLedger.collector(id)

    private fun newProcess(
        id: String,
        parentId: String? = null,
        options: ProcessOptions = ProcessOptions(),
    ): SimpleAgentProcess = SimpleAgentProcess(
        id = id,
        parentId = parentId,
        agent = SimpleTestAgent,
        processOptions = options,
        blackboard = InMemoryBlackboard(),
        platformServices = platformServices,
        plannerFactory = DefaultPlannerFactory,
    ).also { countingRepository.save(it) }

    private fun newConcurrentProcess(
        id: String,
        parentId: String? = null,
    ): ConcurrentAgentProcess = ConcurrentAgentProcess(
        id = id,
        parentId = parentId,
        agent = SimpleTestAgent,
        processOptions = ProcessOptions(),
        blackboard = InMemoryBlackboard(),
        platformServices = platformServices,
        plannerFactory = DefaultPlannerFactory,
    ).also { countingRepository.save(it) }

    private fun llmCall(
        metadata: LlmMetadata = pricedLlm,
        promptTokens: Int = 1_000,
        completionTokens: Int = 500,
        usage: Usage = Usage(promptTokens, completionTokens, null),
    ) = LlmInvocation(
        llmMetadata = metadata,
        usage = usage,
        agentName = SimpleTestAgent.name,
        timestamp = Instant.now(),
        runningTime = Duration.ofMillis(10),
    )

    private fun estimatedLlmCall(cacheWriteTokens: Int = 1_000) = LlmInvocation(
        llmMetadata = secondPricedLlm,
        usage = Usage(
            promptTokens = cacheWriteTokens,
            completionTokens = 0,
            nativeUsage = null,
            cacheWriteInputTokens = cacheWriteTokens,
            billableUsage = NativeUsage(inputTokens = 0, cacheWriteUnknownTtlInputTokens = cacheWriteTokens),
        ),
        agentName = SimpleTestAgent.name,
        timestamp = Instant.now(),
        runningTime = Duration.ofMillis(10),
    )

    private fun embeddingCall(
        metadata: EmbeddingServiceMetadata = pricedEmbedding,
        promptTokens: Int = 1_000_000,
    ) = EmbeddingInvocation(
        embeddingMetadata = metadata,
        usage = Usage(promptTokens = promptTokens, completionTokens = 0, nativeUsage = null),
        agentName = SimpleTestAgent.name,
        timestamp = Instant.now(),
        runningTime = Duration.ofMillis(5),
    )

    @Nested
    inner class OwnershipAndInvocations {

        @Test
        fun `the ledger holds one stable InvocationCostCollector per process`() {
            val simple = newProcess("simple")
            val concurrent = newConcurrentProcess("concurrent")

            assertTrue(simple.billing is InvocationCostCollector)
            assertTrue(concurrent.billing is InvocationCostCollector)
            assertSame(simple.billing, simple.billing)
            assertSame(concurrent.billing, concurrent.billing)
            assertNotSame(simple.billing, concurrent.billing)
        }

        @Test
        fun `recording through AgentProcess and ProcessBilling share the same invocation lists`() {
            val process = newProcess("shared")
            val firstLlm = llmCall(promptTokens = 1_000, completionTokens = 500)
            val secondLlm = llmCall(promptTokens = 2_000, completionTokens = 1_000)
            val firstEmb = embeddingCall(promptTokens = 500_000)
            val secondEmb = embeddingCall(promptTokens = 250_000)

            process.recordLlmInvocation(firstLlm)
            val snapshotBeforeSecond = process.billing.llmInvocations
            process.billing.recordLlmInvocation(secondLlm)

            process.recordEmbeddingInvocation(firstEmb)
            val embSnapshotBeforeSecond = process.billing.embeddingInvocations
            process.billing.recordEmbeddingInvocation(secondEmb)

            assertEquals(listOf(firstLlm), snapshotBeforeSecond, "earlier snapshot must not mutate")
            assertEquals(listOf(firstLlm, secondLlm), process.llmInvocations)
            assertEquals(listOf(firstLlm, secondLlm), process.billing.llmInvocations)

            assertEquals(listOf(firstEmb), embSnapshotBeforeSecond, "earlier snapshot must not mutate")
            assertEquals(listOf(firstEmb, secondEmb), process.embeddingInvocations)
            assertEquals(listOf(firstEmb, secondEmb), process.billing.embeddingInvocations)
        }

        @Test
        fun `concurrent invocation recording preserves all counts and totals`() {
            val process = newConcurrentProcess("concurrent-record")
            val threads = 16
            val perThread = 200
            val expectedCount = threads * perThread

            val pool = Executors.newFixedThreadPool(threads)
            val ready = CountDownLatch(threads)
            val start = CountDownLatch(1)
            val done = CountDownLatch(threads)

            try {
                repeat(threads) {
                    pool.submit {
                        ready.countDown()
                        start.await()
                        repeat(perThread) {
                            process.recordLlmInvocation(llmCall(promptTokens = 100, completionTokens = 50))
                            process.recordEmbeddingInvocation(embeddingCall(promptTokens = 1_000))
                        }
                        done.countDown()
                    }
                }
                assertTrue(ready.await(5, TimeUnit.SECONDS))
                start.countDown()
                assertTrue(done.await(15, TimeUnit.SECONDS))
            } finally {
                pool.shutdownNow()
            }

            val totals = process.billing.ownTotals()
            assertEquals(expectedCount, process.billing.llmInvocations.size)
            assertEquals(expectedCount, process.billing.embeddingInvocations.size)
            assertEquals(expectedCount, totals.llmInvocationCount)
            assertEquals(expectedCount, totals.embeddingInvocationCount)
            assertEquals(expectedCount * 100, totals.llmUsage.promptTokens)
            assertEquals(expectedCount * 50, totals.llmUsage.completionTokens)
            assertEquals(expectedCount * 1_000, totals.embeddingUsage.promptTokens)
            // 3,200 * (100 * $2/1M + 50 * $10/1M) = 3,200 * $0.0007 = $2.24
            assertEquals(2.24, totals.llmCost, 1e-9)
            // 3,200 * (1,000 * $0.02/1M) = 3,200 * $0.00002 = $0.064
            assertEquals(0.064, totals.embeddingCost, 1e-9)
        }
    }

    @Nested
    inner class RollUpTotalsAndSubtree {

        @Test
        fun `empty process starts at BillingTotals ZERO`() {
            val process = newProcess("empty")
            assertEquals(BillingTotals.ZERO, process.billing.ownTotals())
            assertEquals(BillingTotals.ZERO, process.billing.totals())
            assertEquals(0.0, process.totalCost(), 1e-12)
            assertFalse(process.billing.hasUnpricedModels())
            assertFalse(process.billing.anyCostEstimated())
            assertTrue(process.billing.warnedModels.isEmpty())
        }

        @Test
        fun `multi-level tree rolls up own and subtree totals consistently with AgentProcess methods`() {
            val root = newProcess("root")
            val mid = newProcess("mid", parentId = "root")
            val leaf = newProcess("leaf", parentId = "mid")

            // root: 1,000 in ($0.002) + 500 out ($0.005) = $0.007 LLM; 1M emb = $0.02
            root.recordLlmInvocation(llmCall(pricedLlm, promptTokens = 1_000, completionTokens = 500))
            root.recordEmbeddingInvocation(embeddingCall(pricedEmbedding, promptTokens = 1_000_000))

            // mid: 2,000 in ($0.004) + 1,000 out ($0.010) = $0.014 LLM
            mid.recordLlmInvocation(llmCall(secondPricedLlm, promptTokens = 2_000, completionTokens = 1_000))

            // leaf: 500,000 emb = $0.01; 1 unpriced LLM
            leaf.recordEmbeddingInvocation(embeddingCall(pricedEmbedding, promptTokens = 500_000))
            leaf.recordLlmInvocation(llmCall(unpricedLlm, promptTokens = 100, completionTokens = 50))

            // Own totals exclude children.
            val rootOwn = root.billing.ownTotals()
            assertEquals(0.007, rootOwn.llmCost, 1e-12)
            assertEquals(0.02, rootOwn.embeddingCost, 1e-12)
            assertEquals(0.027, rootOwn.totalCost, 1e-12)
            assertEquals(1, rootOwn.llmInvocationCount)
            assertEquals(1, rootOwn.embeddingInvocationCount)
            assertEquals(emptySet<String>(), rootOwn.unpricedModels)
            assertEquals(rootOwn.llmCost, root.ownCost(), 1e-12)
            assertEquals(rootOwn.llmUsage, root.ownUsage())
            assertEquals(listOf("gpt-test"), root.ownModelsUsed().map { it.name })

            // Subtree roll-up totals walk findByParentId once per process (3 processes => 3 calls).
            countingRepository.findByParentIdCalls = 0
            val rolledUp = root.billing.totals()
            assertEquals(3, countingRepository.findByParentIdCalls)

            assertEquals(0.021, rolledUp.llmCost, 1e-12)
            assertEquals(0.03, rolledUp.embeddingCost, 1e-12)
            assertEquals(0.051, rolledUp.totalCost, 1e-12)
            assertEquals(3, rolledUp.llmInvocationCount)
            assertEquals(2, rolledUp.embeddingInvocationCount)
            assertEquals(3_100, rolledUp.llmUsage.promptTokens)
            assertEquals(1_550, rolledUp.llmUsage.completionTokens)
            assertEquals(1_500_000, rolledUp.embeddingUsage.promptTokens)
            assertEquals(1_503_100, rolledUp.totalUsage.promptTokens)
            assertEquals(1_550, rolledUp.totalUsage.completionTokens)
            assertEquals(setOf("local-llm"), rolledUp.unpricedLlmModels)
            assertEquals(emptySet<String>(), rolledUp.unpricedEmbeddingModels)
            assertTrue(rolledUp.hasUnpricedModels)

            // Existing AgentProcess methods agree with billing.
            assertEquals(rolledUp.llmCost, root.cost(), 1e-12)
            assertEquals(rolledUp.embeddingCost, root.embeddingCost(), 1e-12)
            assertEquals(rolledUp.totalCost, root.totalCost(), 1e-12)
            assertEquals(rolledUp.llmUsage, root.usage())
            assertEquals(rolledUp.embeddingUsage, root.embeddingUsage())
            assertEquals(rolledUp.totalUsage, root.totalUsage())
            assertEquals(rolledUp.llmInvocationCount, root.llmInvocationCount())
            assertEquals(rolledUp.embeddingInvocationCount, root.embeddingInvocationCount())
            assertEquals(rolledUp.unpricedLlmModels, root.unpricedLlmModels())
            assertEquals(rolledUp.unpricedEmbeddingModels, root.unpricedEmbeddingModels())
            assertEquals(rolledUp.unpricedModels, root.unpricedModels())
            assertEquals(
                listOf("claude-test", "gpt-test", "local-llm"),
                root.modelsUsed().map { it.name },
            )
            assertEquals(
                listOf("claude-test", "gpt-test", "local-llm"),
                root.billing.modelsUsed().map { it.name },
            )
            assertEquals(
                listOf("claude-test", "gpt-test", "local-llm", "text-embedding-3-small"),
                root.totalModelsUsed().map { it.name },
            )
            assertEquals(
                root.totalModelsUsed().map { it.name },
                root.billing.totalModelsUsed().map { it.name },
            )
        }

        @Test
        fun `a child lookup that reads the same totals again does not recurse`() {
            lateinit var ledger: BillingLedger
            ledger = BillingLedger { id ->
                if (id == "reentrant") ledger.totals("reentrant")
                emptyList()
            }
            ledger.record("reentrant", llmCall(pricedLlm, promptTokens = 1_000, completionTokens = 0))

            // 1,000 tokens at $2/1M = $0.002; the nested read returns zero instead of overflowing the stack.
            assertEquals(0.002, ledger.totals("reentrant").llmCost, 1e-12)
        }

        private fun lifecycleServices(
            repository: InMemoryAgentProcessRepository,
        ): PlatformServices =
            (dummyPlatformServices() as SpringContextPlatformServices).copy(agentProcessRepository = repository)

        private fun lifecycleProcess(
            id: String,
            services: PlatformServices,
            options: ProcessOptions = ProcessOptions(),
            parentId: String? = null,
        ) = object : SimpleAgentProcess(
            id = id,
            parentId = parentId,
            agent = SimpleTestAgent,
            processOptions = options,
            blackboard = InMemoryBlackboard(),
            platformServices = services,
            plannerFactory = DefaultPlannerFactory,
        ) {
            fun finish() = setStatus(AgentProcessStatusCode.COMPLETED)
        }

        @Test
        fun `deleting a process retires its ledger entry while the process keeps its own spend`() {
            val repository = InMemoryAgentProcessRepository()
            val services = lifecycleServices(repository)
            val process = lifecycleProcess("to-delete", services)
            repository.save(process)
            process.recordLlmInvocation(llmCall(pricedLlm, promptTokens = 1_000, completionTokens = 0))
            assertEquals(1, services.billingLedger.totals("to-delete").llmInvocationCount)

            repository.delete(process)

            assertEquals(0, services.billingLedger.totals("to-delete").llmInvocationCount)
            assertEquals(0, services.billingLedger.size)
            assertEquals(1, process.llmInvocationCount())
        }

        @Test
        fun `evicting a hierarchy retires every ledger entry in it`() {
            val repository = InMemoryAgentProcessRepository(ProcessRepositoryProperties(windowSize = 1))
            val services = lifecycleServices(repository)
            val first = object : SimpleAgentProcess(
                id = "evicted",
                parentId = null,
                agent = SimpleTestAgent,
                processOptions = ProcessOptions(),
                blackboard = InMemoryBlackboard(),
                platformServices = services,
                plannerFactory = DefaultPlannerFactory,
            ) {
                fun finish() = setStatus(AgentProcessStatusCode.COMPLETED)
            }
            repository.save(first)
            val child = lifecycleProcess("evicted-child", services, parentId = "evicted")
            repository.save(child)
            child.recordLlmInvocation(llmCall(pricedLlm))
            first.recordLlmInvocation(llmCall(pricedLlm))
            first.finish()
            child.finish()
            repository.save(lifecycleProcess("kept", services))

            assertNull(repository.findById("evicted"))
            assertEquals(BillingTotals.ZERO, services.billingLedger.totals("evicted"))
            assertEquals(BillingTotals.ZERO, services.billingLedger.totals("evicted-child"))
            assertEquals(1, services.billingLedger.size)
            assertEquals(1, first.llmInvocationCount())
        }

        @Test
        fun `clearing the repository retires every ledger entry`() {
            val repository = InMemoryAgentProcessRepository()
            val services = lifecycleServices(repository)
            repository.save(lifecycleProcess("cleared", services))

            repository.clear()

            assertEquals(0, services.billingLedger.size)
        }

        @Test
        fun `an ephemeral process is never retained by the ledger yet reports its own spend`() {
            val repository = InMemoryAgentProcessRepository()
            val services = lifecycleServices(repository)
            val process = lifecycleProcess("ephemeral", services, ProcessOptions(ephemeral = true))
            repository.save(process)
            process.recordLlmInvocation(llmCall(pricedLlm, promptTokens = 1_000, completionTokens = 0))

            assertEquals(0, services.billingLedger.size)
            assertEquals(1, process.llmInvocationCount())
            assertEquals(0.002, process.cost(), 1e-12)
        }

        @Test
        fun `reading an unknown id returns empty figures without creating an entry`() {
            val ledger = BillingLedger()

            assertEquals(BillingTotals.ZERO, ledger.totals("nobody"))
            assertEquals(BillingTotals.ZERO, ledger.ownTotals("nobody"))
            assertEquals(BillingState.EMPTY, ledger.state("nobody"))
            assertEquals(emptySet<String>(), ledger.warnedModels("nobody"))
            assertEquals(0, ledger.size)
        }

        @Test
        fun `two repositories get separate ledgers even when they compare equal`() {
            val one = AlwaysEqualRepository(InMemoryAgentProcessRepository())
            val two = AlwaysEqualRepository(InMemoryAgentProcessRepository())
            assertEquals(one, two)

            assertSame(BillingLedger.of(one), BillingLedger.of(one))
            assertNotSame(BillingLedger.of(one), BillingLedger.of(two))
        }

        @Test
        fun `a write through the ledger and one through the process reach the same collector`() {
            val repository = InMemoryAgentProcessRepository()
            val services = lifecycleServices(repository)
            services.billingLedger.record("shared", llmCall(pricedLlm, promptTokens = 1_000, completionTokens = 0))
            val process = lifecycleProcess("shared", services)
            repository.save(process)
            process.recordLlmInvocation(llmCall(pricedLlm, promptTokens = 1_000, completionTokens = 0))

            assertEquals(2, services.billingLedger.totals("shared").llmInvocationCount)
            assertEquals(2, process.llmInvocationCount())
        }

        @Test
        fun `a staged ledger write survives the process being saved and is not counted twice`() {
            val repository = InMemoryAgentProcessRepository()
            val services = lifecycleServices(repository)
            services.billingLedger.record("staged", llmCall(pricedLlm, promptTokens = 1_000, completionTokens = 0))
            val process = lifecycleProcess("staged", services)

            repository.save(process)

            assertEquals(1, services.billingLedger.totals("staged").llmInvocationCount)
            assertEquals(1, process.llmInvocationCount())
        }

        @Test
        fun `reading the cost of a process nothing saved or wrote to leaves the ledger empty`() {
            val services = lifecycleServices(InMemoryAgentProcessRepository())
            val process = lifecycleProcess("read-only", services)

            assertEquals(0.0, process.cost())
            assertEquals(0, process.llmInvocationCount())
            assertEquals(0, services.billingLedger.size)
        }

        @Test
        fun `totals of an unregistered parent still sum its registered children without creating an entry`() {
            val repository = InMemoryAgentProcessRepository()
            val services = lifecycleServices(repository)
            val child = lifecycleProcess("child-of-unseen", services, parentId = "unseen-parent")
            repository.save(child)
            child.recordLlmInvocation(llmCall(pricedLlm, promptTokens = 1_000, completionTokens = 0))

            assertEquals(1, services.billingLedger.totals("unseen-parent").llmInvocationCount)
            assertEquals(1, services.billingLedger.size)
        }

        @Test
        fun `a services wrapper that swaps the repository reads the ledger its processes write to`() {
            val inner = InMemoryAgentProcessRepository()
            val swapped = InMemoryAgentProcessRepository()
            val base = lifecycleServices(inner)
            val wrapper = object : PlatformServices by base {
                override val agentProcessRepository: AgentProcessRepository = swapped
            }
            val process = lifecycleProcess("swapped", wrapper)
            swapped.save(process)
            process.recordLlmInvocation(llmCall(pricedLlm))

            assertEquals(1, wrapper.billingLedger.totals("swapped").llmInvocationCount)
            assertEquals(0, base.billingLedger.size)
        }

        @Test
        fun `deleting through a persistent wrapper retires the entry the process recorded into`() {
            val runtime = InMemoryAgentProcessRepository()
            val outer = object : AgentProcessRepository by runtime {}
            val services = (dummyPlatformServices() as SpringContextPlatformServices).copy(agentProcessRepository = outer)
            val process = lifecycleProcess("wrapped", services)
            runtime.save(process)
            process.recordLlmInvocation(llmCall(pricedLlm))
            assertEquals(1, services.billingLedger.size)

            outer.delete(process)

            assertEquals(0, services.billingLedger.size)
            assertEquals(1, process.llmInvocationCount())
        }

        @Test
        fun `deleting a custom process retires the entry a budget warning wrote into the wrapping ledger`() {
            val runtime = InMemoryAgentProcessRepository()
            val outer = object : AgentProcessRepository by runtime {}
            val services = (dummyPlatformServices() as SpringContextPlatformServices).copy(agentProcessRepository = outer)
            val custom = mockk<AgentProcess>(relaxed = true)
            every { custom.id } returns "custom"
            every { custom.processContext.platformServices } returns services
            services.billingLedger.markModelWarned("custom", "local-llm")
            assertEquals(1, services.billingLedger.size)

            runtime.delete(custom)

            assertEquals(0, services.billingLedger.size)
        }

        @Test
        fun `deleting a process retires the entry for its id even when the process was never saved`() {
            val repository = InMemoryAgentProcessRepository()
            val services = lifecycleServices(repository)
            val unsaved = lifecycleProcess("unsaved", services)
            services.billingLedger.record("unsaved", llmCall(pricedLlm))

            repository.delete(unsaved)

            assertEquals(0, services.billingLedger.size)
        }

        @Test
        fun `parent cycle in repository terminates safely without stack overflow`() {
            val a = newProcess("cycle-a", parentId = "cycle-b")
            val b = newProcess("cycle-b", parentId = "cycle-a")
            a.recordLlmInvocation(llmCall(pricedLlm, promptTokens = 1_000, completionTokens = 0))
            b.recordLlmInvocation(llmCall(pricedLlm, promptTokens = 2_000, completionTokens = 0))

            // 1,000 + 2,000 = 3,000 tokens at $2/1M = $0.006, each process counted once.
            val totals = a.billing.totals()
            assertEquals(0.006, totals.llmCost, 1e-12)
            assertEquals(2, totals.llmInvocationCount)
            assertEquals(0.006, a.cost(), 1e-12)
            assertEquals(2, a.llmInvocationCount())
        }

        @Test
        fun `a child subclass overriding its cost methods still reaches the parent's totals and budget flags`() {
            val parent = newProcess("legacy-parent")
            val child = object : SimpleAgentProcess(
                id = "legacy-child",
                parentId = "legacy-parent",
                agent = SimpleTestAgent,
                processOptions = ProcessOptions(),
                blackboard = InMemoryBlackboard(),
                platformServices = platformServices,
                plannerFactory = DefaultPlannerFactory,
            ) {
                override fun cost() = 0.5
                override fun usage() = Usage(700, 300, null)
                override fun modelsUsed() = listOf(unpricedLlm)
                override fun llmInvocationCount() = 4
                override fun anyCostEstimated() = true
                override fun unpricedLlmModels() = setOf(unpricedLlm.name)
            }
            countingRepository.save(child)
            parent.recordLlmInvocation(llmCall(pricedLlm, promptTokens = 1_000, completionTokens = 0))

            assertEquals(0.502, parent.cost(), 1e-12)
            assertEquals(1_700, parent.usage().promptTokens)
            assertEquals(listOf("gpt-test", "local-llm"), parent.modelsUsed().map { it.name })
            assertEquals(5, parent.llmInvocationCount())
            assertTrue(parent.anyCostEstimated())
            assertEquals(setOf("local-llm"), parent.unpricedLlmModels())
            assertEquals(0.502, platformServices.billingLedger.totals("legacy-parent").llmCost, 1e-12)
        }

        @Test
        fun `a chain of custom children is read once per level for one figure`() {
            val calls = java.util.concurrent.ConcurrentHashMap<String, Int>()
            fun custom(id: String, parentId: String) = object : SimpleAgentProcess(
                id = id,
                parentId = parentId,
                agent = SimpleTestAgent,
                processOptions = ProcessOptions(),
                blackboard = InMemoryBlackboard(),
                platformServices = platformServices,
                plannerFactory = DefaultPlannerFactory,
            ) {
                override fun cost(): Double {
                    calls.merge(id, 1, Int::plus)
                    return super.cost()
                }

                override fun usage(): Usage {
                    calls.merge("$id-usage", 1, Int::plus)
                    return super.usage()
                }
            }

            val root = newProcess("chain-root")
            custom("chain-middle", "chain-root").also { countingRepository.save(it) }
            val leaf = custom("chain-leaf", "chain-middle").also { countingRepository.save(it) }
            leaf.recordLlmInvocation(llmCall(pricedLlm, promptTokens = 1_000, completionTokens = 0))

            assertEquals(0.002, root.cost(), 1e-12)
            assertEquals(mapOf("chain-middle" to 1, "chain-leaf" to 1), calls)
            assertEquals(1_000, root.usage().promptTokens)
            assertEquals(1, calls["chain-middle-usage"])
            assertEquals(1, calls["chain-leaf-usage"])
        }

        @Test
        fun `parent cycle containing a SimpleAgentProcess subclass terminates safely`() {
            val a = newProcess("sub-cycle-a", parentId = "sub-cycle-b")
            val b = object : SimpleAgentProcess(
                id = "sub-cycle-b",
                parentId = "sub-cycle-a",
                agent = SimpleTestAgent,
                processOptions = ProcessOptions(),
                blackboard = InMemoryBlackboard(),
                platformServices = platformServices,
                plannerFactory = DefaultPlannerFactory,
            ) {}
            countingRepository.save(b)
            a.recordLlmInvocation(llmCall(pricedLlm, promptTokens = 1_000, completionTokens = 0))
            b.recordLlmInvocation(llmCall(pricedLlm, promptTokens = 2_000, completionTokens = 0))
            b.recordEmbeddingInvocation(embeddingCall(pricedEmbedding, promptTokens = 1_000_000))

            val totals = a.billing.totals()
            assertEquals(0.006, totals.llmCost, 1e-12)
            assertEquals(0.02, totals.embeddingCost, 1e-12)
            assertEquals(2, totals.llmInvocationCount)
            assertEquals(1, totals.embeddingInvocationCount)
            assertEquals(0.006, a.cost(), 1e-12)
            assertEquals(0.02, a.embeddingCost(), 1e-12)
        }
    }

    @Nested
    inner class UnpricedEstimatedAndWarned {

        @Test
        fun `estimated and unpriced flags propagate from child to parent without conflating each other`() {
            val parent = newProcess("flag-parent")
            val child = newProcess("flag-child", parentId = "flag-parent")

            // Unpriced call with unknown-TTL cache write is incomplete, NOT estimated.
            child.recordLlmInvocation(
                LlmInvocation(
                    llmMetadata = unpricedLlm,
                    usage = Usage(
                        promptTokens = 50,
                        completionTokens = 0,
                        nativeUsage = null,
                        cacheWriteInputTokens = 50,
                        billableUsage = NativeUsage(inputTokens = 0, cacheWriteUnknownTtlInputTokens = 50),
                    ),
                    timestamp = Instant.now(),
                    runningTime = Duration.ZERO,
                ),
            )
            child.recordEmbeddingInvocation(embeddingCall(unpricedEmbedding, promptTokens = 100))

            assertTrue(parent.billing.hasUnpricedModels())
            assertEquals(setOf("local-llm"), parent.billing.unpricedLlmModels())
            assertEquals(setOf("local-embed"), parent.billing.unpricedEmbeddingModels())
            assertEquals(setOf("local-llm", "local-embed"), parent.billing.unpricedModels())
            assertFalse(parent.billing.anyCostEstimated())
            assertFalse(parent.anyCostEstimated())

            // Adding a priced estimated call flips costEstimated on both child and parent.
            child.recordLlmInvocation(estimatedLlmCall(1_000))
            assertTrue(child.billing.anyCostEstimated())
            assertTrue(parent.billing.anyCostEstimated())
            assertTrue(parent.anyCostEstimated())
            assertTrue(parent.billing.totals().costEstimated)
        }

        @Test
        fun `markModelWarned is atomic, per-process, and shared with EarlyTerminationPolicy`() {
            val parent = newProcess("warn-parent")
            val child = newProcess("warn-child", parentId = "warn-parent")

            // Under concurrency, only one caller wins the first-warning return value.
            val threads = 12
            val pool = Executors.newFixedThreadPool(threads)
            val start = CountDownLatch(1)
            val done = CountDownLatch(threads)
            val winners = AtomicInteger(0)
            try {
                repeat(threads) {
                    pool.submit {
                        start.await()
                        if (child.billing.markModelWarned("local-llm")) {
                            winners.incrementAndGet()
                        }
                        done.countDown()
                    }
                }
                start.countDown()
                assertTrue(done.await(5, TimeUnit.SECONDS))
            } finally {
                pool.shutdownNow()
            }

            assertEquals(1, winners.get())
            assertEquals(setOf("local-llm"), child.billing.warnedModels)
            assertEquals(emptySet<String>(), parent.billing.warnedModels)

            // Policy check on parent records warning on parent's collector too.
            child.recordLlmInvocation(llmCall(unpricedLlm))
            val termination = Budget().earlyTerminationPolicy().shouldTerminate(parent)
            assertEquals(null, termination)
            assertEquals(setOf("local-llm"), parent.billing.warnedModels)
            assertFalse(parent.billing.markModelWarned("local-llm"))
        }
    }

    @Nested
    inner class StateAndRestore {

        @Test
        fun `state captures own billing without loading children and round-trips through JSON and restore`() {
            val parent = newProcess("state-parent")
            val child = newProcess("state-child", parentId = "state-parent")

            parent.recordLlmInvocation(llmCall(pricedLlm, promptTokens = 1_000, completionTokens = 500)) // $0.007
            parent.recordLlmInvocation(estimatedLlmCall(1_000)) // $0.008, estimated
            parent.recordLlmInvocation(llmCall(unpricedLlm))
            parent.recordEmbeddingInvocation(embeddingCall(pricedEmbedding, promptTokens = 1_000_000)) // $0.02
            parent.recordEmbeddingInvocation(embeddingCall(unpricedEmbedding, promptTokens = 100))
            parent.billing.markModelWarned("local-llm")

            // Child has its own spend that must NOT leak into parent.billing.state().
            child.recordLlmInvocation(llmCall(pricedLlm, promptTokens = 5_000, completionTokens = 5_000))
            child.recordLlmInvocation(llmCall(LlmMetadata("child-unpriced", "Local")))

            countingRepository.findByParentIdCalls = 0
            val captured = parent.billing.state()
            assertEquals(0, countingRepository.findByParentIdCalls, "state() must not walk child processes")

            assertEquals(BillingState.CURRENT_VERSION, captured.version)
            assertEquals(0.015, captured.llmCost, 1e-12)
            assertEquals(0.02, captured.embeddingCost, 1e-12)
            assertEquals(0.035, captured.totalCost, 1e-12)
            assertTrue(captured.costEstimated)
            assertEquals(setOf("local-llm"), captured.unpricedLlmModels)
            assertEquals(setOf("local-embed"), captured.unpricedEmbeddingModels)
            assertEquals(setOf("local-llm"), captured.warnedModels)

            // Jackson JSON round-trip (computed properties must not leak into JSON).
            val mapper = EmbabelObjectMapperHolder.createDefault().get()
            val json = mapper.writeValueAsString(captured)
            assertFalse(json.contains("totalCost"), "computed totalCost should be JsonIgnore: $json")
            assertFalse(json.contains("hasUnpricedModels"), "computed hasUnpricedModels should be JsonIgnore: $json")
            val deserialized = mapper.readValue(json, BillingState::class.java)
            assertEquals(captured, deserialized)
            assertEquals(BillingState.EMPTY, mapper.readValue("{}", BillingState::class.java))

            // Restore onto a fresh process and verify spend, flags, and idempotency.
            val restored = newProcess("state-restored")
            restored.billing.restore(deserialized)
            restored.billing.restore(deserialized) // idempotent: must not double-count

            assertEquals(captured, restored.billing.state())
            assertEquals(0.015, restored.ownCost(), 1e-12)
            assertEquals(0.015, restored.cost(), 1e-12)
            assertEquals(0.02, restored.embeddingCost(), 1e-12)
            assertEquals(0.035, restored.totalCost(), 1e-12)
            assertTrue(restored.anyCostEstimated())
            assertEquals(setOf("local-llm"), restored.unpricedLlmModels())
            assertEquals(setOf("local-embed"), restored.unpricedEmbeddingModels())
            assertEquals(setOf("local-llm", "local-embed"), restored.unpricedModels())
            assertTrue(restored.billing.hasUnpricedModels())
            assertEquals(setOf("local-llm"), restored.billing.warnedModels)
            assertFalse(restored.billing.markModelWarned("local-llm"))

            // Post-restore invocations accumulate on top of the restored baseline.
            restored.recordLlmInvocation(llmCall(pricedLlm, promptTokens = 1_000, completionTokens = 500)) // +$0.007
            restored.recordEmbeddingInvocation(embeddingCall(pricedEmbedding, promptTokens = 500_000)) // +$0.01
            assertEquals(0.022, restored.cost(), 1e-12)
            assertEquals(0.03, restored.embeddingCost(), 1e-12)
            assertEquals(0.052, restored.totalCost(), 1e-12)
            assertEquals(0.022, restored.billing.state().llmCost, 1e-12)
            assertEquals(0.03, restored.billing.state().embeddingCost, 1e-12)
        }

        @Test
        fun `restore fails fast when invocations have already been recorded`() {
            val withLlm = newProcess("non-fresh-llm")
            withLlm.recordLlmInvocation(llmCall(pricedLlm, promptTokens = 1_000, completionTokens = 500))
            assertThrows(IllegalStateException::class.java) {
                withLlm.billing.restore(withLlm.billing.state())
            }
            // Failed restore must not double-count or mutate existing spend.
            assertEquals(0.007, withLlm.cost(), 1e-12)

            val withEmbedding = newProcess("non-fresh-embedding")
            withEmbedding.recordEmbeddingInvocation(embeddingCall(pricedEmbedding, promptTokens = 1_000_000))
            assertThrows(IllegalStateException::class.java) {
                withEmbedding.billing.restore(withEmbedding.billing.state())
            }
            assertEquals(0.02, withEmbedding.embeddingCost(), 1e-12)
        }

        @Test
        fun `restore after a recorded invocation throws without clearing warnings`() {
            val process = newProcess("restore-preserves-warnings")
            process.recordLlmInvocation(llmCall(unpricedLlm))
            assertTrue(process.billing.markModelWarned("local-llm"))

            assertThrows(IllegalStateException::class.java) {
                process.billing.restore(
                    BillingState(llmCost = 0.10, warnedModels = setOf("restored-model")),
                )
            }

            assertEquals(setOf("local-llm"), process.billing.warnedModels)
            assertFalse(process.billing.markModelWarned("local-llm"))
            assertTrue(process.billing.markModelWarned("second-unpriced"))
            assertEquals(setOf("local-llm", "second-unpriced"), process.billing.warnedModels)
        }

        @Test
        @Suppress("UNCHECKED_CAST")
        fun `warnedModels and state snapshots are unmodifiable and isolated from caller mutations`() {
            val callerUnpricedLlm = mutableSetOf("restored-llm")
            val callerUnpricedEmbed = mutableSetOf("restored-embed")
            val callerWarned = mutableSetOf("restored-warned")

            val process = newProcess("defensive-copy")
            process.billing.restore(
                BillingState(
                    llmCost = 0.05,
                    unpricedLlmModels = callerUnpricedLlm,
                    unpricedEmbeddingModels = callerUnpricedEmbed,
                    warnedModels = callerWarned,
                ),
            )

            // Mutating caller-owned sets after restore must not change internal collector state.
            callerUnpricedLlm += "tampered-llm"
            callerUnpricedEmbed += "tampered-embed"
            callerWarned += "tampered-warned"

            assertEquals(setOf("restored-llm"), process.billing.unpricedLlmModels())
            assertEquals(setOf("restored-embed"), process.billing.unpricedEmbeddingModels())
            assertEquals(setOf("restored-warned"), process.billing.warnedModels)

            // Subsequent markModelWarned and state() must also return unmodifiable sets.
            assertTrue(process.billing.markModelWarned("added-warned"))
            val snapshot = process.billing.state()
            assertEquals(setOf("restored-warned", "added-warned"), process.billing.warnedModels)
            assertEquals(setOf("restored-warned", "added-warned"), snapshot.warnedModels)

            assertThrows(UnsupportedOperationException::class.java) {
                (process.billing.warnedModels as MutableSet<String>).add("injected")
            }
            assertThrows(UnsupportedOperationException::class.java) {
                (snapshot.warnedModels as MutableSet<String>).add("injected")
            }
            assertThrows(UnsupportedOperationException::class.java) {
                (snapshot.unpricedLlmModels as MutableSet<String>).add("injected")
            }
            assertThrows(UnsupportedOperationException::class.java) {
                (snapshot.unpricedEmbeddingModels as MutableSet<String>).add("injected")
            }
            assertEquals(setOf("restored-warned", "added-warned"), process.billing.warnedModels)

            // UnpricedModelTracker.restore must also defensively copy caller sets.
            val legacyProcess = newProcess("defensive-copy-legacy")
            val legacyLlm = mutableSetOf("legacy-llm")
            val legacyEmbed = mutableSetOf("legacy-embed")
            val legacyWarned = mutableSetOf("legacy-warned")
            legacyProcess.unpricedModelTracker.restore(legacyLlm, legacyEmbed, legacyWarned)
            legacyLlm += "tampered"
            legacyEmbed += "tampered"
            legacyWarned += "tampered"

            assertEquals(setOf("legacy-llm"), legacyProcess.unpricedLlmModels())
            assertEquals(setOf("legacy-embed"), legacyProcess.unpricedEmbeddingModels())
            assertEquals(setOf("legacy-warned"), legacyProcess.billing.warnedModels)
            assertThrows(UnsupportedOperationException::class.java) {
                (legacyProcess.billing.warnedModels as MutableSet<String>).add("injected")
            }
        }

        @Test
        fun `BillingState rejects invalid versions and negative or non-finite costs`() {
            assertThrows(IllegalArgumentException::class.java) { BillingState(version = 0) }
            assertThrows(IllegalArgumentException::class.java) { BillingState(version = BillingState.CURRENT_VERSION + 1) }
            assertThrows(IllegalArgumentException::class.java) { BillingState(llmCost = -0.01) }
            assertThrows(IllegalArgumentException::class.java) { BillingState(llmCost = Double.NaN) }
            assertThrows(IllegalArgumentException::class.java) { BillingState(llmCost = Double.POSITIVE_INFINITY) }
            assertThrows(IllegalArgumentException::class.java) { BillingState(embeddingCost = -1.0) }
            assertThrows(IllegalArgumentException::class.java) { BillingState(embeddingCost = Double.NaN) }
        }
    }

    private class CountingRepository(
        private val delegate: InMemoryAgentProcessRepository = InMemoryAgentProcessRepository(),
    ) : AgentProcessRepository by delegate {
        var findByParentIdCalls = 0
        override fun findByParentId(parentId: String): List<AgentProcess> {
            findByParentIdCalls++
            return delegate.findByParentId(parentId)
        }
    }
}
