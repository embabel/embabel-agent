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

import com.embabel.agent.core.support.BillingLedger
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.embabel.agent.api.common.PlatformServices
import com.embabel.agent.core.Agent
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.AgentProcessRepository
import com.embabel.agent.core.AgentProcessStatusCode
import com.embabel.agent.core.Budget
import com.embabel.agent.spi.persistence.AgentProcessCheckpointPolicy
import org.junit.jupiter.api.Assertions.assertTrue
import com.embabel.agent.core.EarlyTerminationPolicy
import com.embabel.agent.core.LlmInvocation
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.core.Usage
import com.embabel.agent.core.support.DslWaitingAgent
import com.embabel.agent.core.support.InMemoryBlackboard
import com.embabel.agent.core.support.SimpleAgentProcess
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.spi.support.DefaultPlannerFactory
import com.embabel.agent.spi.support.InMemoryAgentProcessRepository
import com.embabel.agent.test.integration.IntegrationTestUtils.dummyPlatformServices
import com.embabel.common.ai.model.LlmMetadata
import com.embabel.common.util.EmbabelObjectMapperHolder
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertDoesNotThrow
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant

/** Budget state across checkpoints of a parent and child through the persistent repository. */
class PersistentBudgetSnapshotTest {

    private val objectMapper = EmbabelObjectMapperHolder.createDefault().get()
    private val blackboardSnapshotter = InMemoryBlackboardSnapshotter(
        BlackboardEntrySerializerResolver(serializers = emptyList(), fallback = JacksonBlackboardEntrySerializer(objectMapper)),
    )
    private val store = InMemoryAgentProcessSnapshotStore()
    private val childAgent = DslWaitingAgent.copy(name = "ChildWaiter")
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

    /** A runtime: a fresh in-memory repository over the shared snapshot store, and services that use it. */
    private inner class Runtime(agents: List<Agent>, policy: AgentProcessCheckpointPolicy = LifecycleCheckpointPolicy) {
        lateinit var services: PlatformServices
        val repository = PersistentAgentProcessRepository(
            runtimeRepository = InMemoryAgentProcessRepository(),
            snapshotStore = store,
            checkpointPolicy = policy,
            snapshotFactory = AgentProcessSnapshotFactory(blackboardSnapshotter),
            snapshotSerializer = JacksonAgentProcessStateSerializer(objectMapper),
            snapshotRestorer = AgentProcessSnapshotRestorer(blackboardSnapshotter),
            agents = { agents },
            platformServices = { services },
        )

        init {
            val base = dummyPlatformServices()
            services = object : PlatformServices by base {
                override val agentProcessRepository: AgentProcessRepository = repository
                override val billingLedger: BillingLedger = BillingLedger.over(repository)
            }
        }

        fun waiting(id: String, parentId: String?, agent: Agent, options: ProcessOptions = ProcessOptions()) = SimpleAgentProcess(
            id = id,
            parentId = parentId,
            agent = agent,
            processOptions = options,
            blackboard = InMemoryBlackboard().apply { this += UserInput("Rod") },
            platformServices = services,
            plannerFactory = DefaultPlannerFactory,
        ).also {
            repository.save(it)
            assertEquals(AgentProcessStatusCode.WAITING, it.run().status)
            repository.update(it)
        }
    }

    private fun unpricedCall() = LlmInvocation(
        LlmMetadata("unpriced", "provider"), Usage(10, 5, null), timestamp = Instant.now(), runningTime = Duration.ZERO,
    )

    private fun check(process: AgentProcess) =
        process.processOptions.processControl.earlyTerminationPolicy.shouldTerminate(process)

    @Test
    fun `a restored parent warns once for itself about a model its child already warned about`() {
        val first = Runtime(listOf(DslWaitingAgent, childAgent))
        first.waiting("parent", null, DslWaitingAgent)
        val child = first.waiting("child", "parent", childAgent)
        child.recordLlmInvocation(unpricedCall())
        check(child)
        first.repository.update(child)

        val second = Runtime(listOf(DslWaitingAgent, childAgent))
        val parent = second.repository.findById("parent")!!
        check(parent)
        check(parent)

        assertEquals(
            listOf("child", "parent"),
            warnings.list.filter { it.level == Level.WARN && it.formattedMessage.contains("'unpriced'") }
                .map { it.formattedMessage.substringAfter("Process ").substringBefore(":") },
        )
    }

    @Test
    fun `saving a parent does not restore its stored children`() {
        val first = Runtime(listOf(DslWaitingAgent, childAgent))
        first.waiting("parent", null, DslWaitingAgent)
        first.waiting("child", "parent", childAgent)

        // The child's agent is gone from this runtime: restoring the child would fail.
        val second = Runtime(listOf(DslWaitingAgent))
        val parent = second.repository.findById("parent")!!

        assertDoesNotThrow { second.repository.update(parent) }
    }

    @Test
    fun `a restored parent with a set cap stops for an unpriced call made by a child that was never saved`() {
        val first = Runtime(listOf(DslWaitingAgent, childAgent), WaitForCheckpointPolicy)
        // The child is held in memory but never waits, so WAITING checkpoints never save it.
        val child = SimpleAgentProcess(
            id = "unsaved-child", parentId = "capped-parent", agent = childAgent, processOptions = ProcessOptions(),
            blackboard = InMemoryBlackboard(), platformServices = first.services, plannerFactory = DefaultPlannerFactory,
        )
        first.repository.save(child)
        child.recordLlmInvocation(unpricedCall())
        first.waiting("capped-parent", null, DslWaitingAgent, ProcessOptions(budget = Budget(cost = 1.0)))

        val second = Runtime(listOf(DslWaitingAgent, childAgent), WaitForCheckpointPolicy)
        val parent = second.repository.findById("capped-parent")!!

        val termination = check(parent)
        assertTrue(termination?.reason?.contains("unpriced") == true, "restored parent must stop: $termination")
    }

    @Test
    fun `a default-budget check walks the process tree once for unpriced models`() {
        val counting = CountingRepository()
        val base = dummyPlatformServices()
        val services = object : PlatformServices by base {
            override val agentProcessRepository: AgentProcessRepository = counting
            override val billingLedger: BillingLedger = BillingLedger.over(counting)
        }
        fun process(id: String, parentId: String?) = SimpleAgentProcess(
            id = id, parentId = parentId, agent = DslWaitingAgent, processOptions = ProcessOptions(),
            blackboard = InMemoryBlackboard(), platformServices = services, plannerFactory = DefaultPlannerFactory,
        ).also { counting.save(it) }
        val parent = process("counted-parent", null)
        process("counted-child", "counted-parent").recordLlmInvocation(unpricedCall())

        counting.findByParentIdCalls = 0
        check(parent)

        // Per process, the token limit reads children twice (LLM and embedding usage), the cost limit
        // twice, and one read finds unpriced models: 10 for two processes.
        assertTrue(counting.findByParentIdCalls <= 10, "findByParentId calls: ${counting.findByParentIdCalls}")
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
