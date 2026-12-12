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
import com.embabel.agent.api.common.PlatformServices
import com.embabel.agent.api.dsl.Frog
import com.embabel.agent.api.dsl.agent
import com.embabel.agent.api.event.ActionExecutionStartEvent
import com.embabel.agent.api.event.AgentProcessEvent
import com.embabel.agent.api.event.AgentProcessTerminatedEvent
import com.embabel.agent.api.event.AgenticEventListener
import com.embabel.agent.core.Action
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.AgentProcessCallback
import com.embabel.agent.core.AgentProcessRepository
import com.embabel.agent.core.AgentProcessStatusCode
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.core.persistence.AgentProcessPersistenceException
import com.embabel.agent.core.support.ConcurrentAgentProcess
import com.embabel.agent.core.support.DslWaitingAgent
import com.embabel.agent.core.support.InMemoryBlackboard
import com.embabel.agent.core.support.InternalAgentStateApi
import com.embabel.agent.core.support.SimpleAgentProcess
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.spi.DelayedActionExecutionSchedule
import com.embabel.agent.spi.OperationScheduler
import com.embabel.agent.spi.persistence.AgentProcessCheckpointPolicy
import com.embabel.agent.spi.persistence.AgentProcessSnapshotStore
import com.embabel.agent.spi.persistence.SerializedAgentProcessSnapshot
import com.embabel.agent.spi.persistence.StoredSnapshotMetadata
import com.embabel.agent.spi.support.DefaultPlannerFactory
import com.embabel.agent.spi.support.ExecutorAsyncer
import com.embabel.agent.spi.support.InMemoryAgentProcessRepository
import com.embabel.agent.test.integration.IntegrationTestUtils.dummyPlatformServices
import com.embabel.common.util.EmbabelObjectMapperHolder
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

@OptIn(InternalAgentStateApi::class)
class PersistentAgentProcessRepositoryTest {

    private val objectMapper = EmbabelObjectMapperHolder.createDefault().get()
    private val blackboardSnapshotter = InMemoryBlackboardSnapshotter(
        BlackboardEntrySerializerResolver(
            serializers = emptyList(),
            fallback = JacksonBlackboardEntrySerializer(objectMapper),
        )
    )
    private val snapshotFactory = AgentProcessSnapshotFactory(blackboardSnapshotter)
    private val snapshotSerializer = JacksonAgentProcessStateSerializer(objectMapper)
    private val snapshotRestorer = AgentProcessSnapshotRestorer(blackboardSnapshotter)

    @Nested
    inner class ConcurrentProcessTest {

        @Test
        fun `interrupted concurrent action persists termination before publishing one event`() {
            val snapshotStore = InMemoryAgentProcessSnapshotStore()
            val repository = repository(snapshotStore = snapshotStore)
            val persistedStatusesAtEvent = mutableListOf<AgentProcessStatusCode?>()
            val listener = object : AgenticEventListener {
                override fun onProcessEvent(event: AgentProcessEvent) {
                    if (event is AgentProcessTerminatedEvent) {
                        persistedStatusesAtEvent += snapshotStore.findLatestByProcessId(event.processId)?.status
                    }
                }
            }
            val workerInterrupted = AtomicBoolean()
            val executor = Executors.newSingleThreadExecutor()
            try {
                val services = object : PlatformServices by dummyPlatformServices(eventListener = listener) {
                    override val agentProcessRepository: AgentProcessRepository = repository
                    override val billingLedger: BillingLedger = BillingLedger.over(repository)
                    override val asyncer = ExecutorAsyncer(executor)
                    override val operationScheduler = object : OperationScheduler by OperationScheduler.PRONTO {
                        override fun scheduleAction(event: ActionExecutionStartEvent): DelayedActionExecutionSchedule {
                            assertEquals(AgentProcessStatusCode.RUNNING, event.agentProcess.status)
                            // Interrupt the worker, not the thread awaiting the concurrent action result.
                            Thread.currentThread().interrupt()
                            return DelayedActionExecutionSchedule(Duration.ofMillis(1))
                        }
                    }
                }
                val process = ConcurrentAgentProcess(
                    id = "interrupted-concurrent",
                    parentId = null,
                    agent = DslWaitingAgent,
                    processOptions = ProcessOptions(),
                    blackboard = InMemoryBlackboard().also { it += UserInput("Rod") },
                    platformServices = services,
                    plannerFactory = DefaultPlannerFactory,
                    callbacks = listOf(object : AgentProcessCallback {
                        override fun beforeActionLaunched(process: AgentProcess) {}
                        override fun onActionLaunched(process: AgentProcess, action: Action) {}
                        override fun onActionCompleted(process: AgentProcess, action: Action) {
                            workerInterrupted.set(Thread.currentThread().isInterrupted)
                        }
                    }),
                )
                repository.save(process)

                assertEquals(AgentProcessStatusCode.TERMINATED, process.run().status)
                assertTrue(workerInterrupted.get(), "the interrupted worker must preserve its interrupt flag")
                assertEquals(listOf(AgentProcessStatusCode.TERMINATED), persistedStatusesAtEvent)
                assertEquals(1, snapshotStore.findLatestByProcessId(process.id)!!.version)
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @ParameterizedTest
    @EnumSource(AgentProcessStatusCode::class, names = ["WAITING", "PAUSED", "STUCK"])
    fun `supervisor terminates target and target restores as terminated after runtime loss`(status: AgentProcessStatusCode) {
        val snapshotStore = InMemoryAgentProcessSnapshotStore()
        val runtimeRepository = InMemoryAgentProcessRepository()
        val repository = repository(runtimeRepository = runtimeRepository, snapshotStore = snapshotStore)
        val terminationEvents = mutableListOf<AgentProcessTerminatedEvent>()
        var persistedStatusAtEvent: AgentProcessStatusCode? = null
        val listener = object : AgenticEventListener {
            override fun onProcessEvent(event: AgentProcessEvent) {
                if (event is AgentProcessTerminatedEvent) {
                    terminationEvents += event
                    persistedStatusAtEvent = snapshotStore.findLatestByProcessId(event.processId)?.status
                }
            }
        }
        val services = object : PlatformServices by dummyPlatformServices(eventListener = listener) {
            override val agentProcessRepository: AgentProcessRepository = repository
            override val billingLedger: BillingLedger = BillingLedger.over(repository)
        }
        // The target is an independent process, not a child of the supervisor.
        val targetProcess = newProcess("p1", services)
        repository.save(targetProcess)
        // Exercise a real HITL wait before simulating the other immediate-termination states.
        assertEquals(AgentProcessStatusCode.WAITING, targetProcess.run().status)
        targetProcess.replaceRuntimeState(status = status, history = targetProcess.history)
        repository.update(targetProcess)
        val previousVersion = snapshotStore.findLatestByProcessId("p1")!!.version

        val supervisorAgent = agent("supervisor", description = "Terminates another process by id") {
            transformation<UserInput, Frog>(name = "terminate-target") {
                val target = services.agentProcessRepository.findById(it.input.content)!!
                target.terminateAgent("shutdown requested by supervisor")
                Frog("supervisor completed")
            }
            goal(name = "done", description = "done", satisfiedBy = Frog::class)
        }
        val supervisor = SimpleAgentProcess(
            id = "supervisor",
            parentId = null,
            agent = supervisorAgent,
            processOptions = ProcessOptions(),
            blackboard = InMemoryBlackboard().also { it += UserInput(targetProcess.id) },
            platformServices = services,
            plannerFactory = DefaultPlannerFactory,
        )
        repository.save(supervisor)

        assertEquals(AgentProcessStatusCode.COMPLETED, supervisor.run().status)

        val snapshot = snapshotStore.findLatestByProcessId("p1")!!
        assertEquals(AgentProcessStatusCode.TERMINATED, snapshot.status)
        assertEquals(previousVersion + 1, snapshot.version)
        assertEquals(1, terminationEvents.size)
        assertEquals(targetProcess.id, terminationEvents.single().processId)
        assertEquals(AgentProcessStatusCode.TERMINATED, persistedStatusAtEvent)
        assertEquals(AgentProcessStatusCode.COMPLETED, snapshotStore.findLatestByProcessId(supervisor.id)!!.status)
        targetProcess.terminateAgent("repeat shutdown")
        assertEquals(snapshot.version, snapshotStore.findLatestByProcessId("p1")!!.version)
        assertEquals(1, terminationEvents.size)

        // Simulate loss of the target runtime entry after the supervisor has completed.
        // Restore the target directly from its snapshot, outside the supervisor execution.
        runtimeRepository.delete(targetProcess)
        val restored = repository.findById("p1")!!
        assertEquals(AgentProcessStatusCode.TERMINATED, restored.status)
        assertEquals(targetProcess.history, restored.history)
        assertEquals(AgentProcessStatusCode.TERMINATED, restored.run().status)
    }

    @Test
    fun `terminating parent preserves completed child snapshot and result`() {
        val snapshotStore = InMemoryAgentProcessSnapshotStore()
        val runtimeRepository = InMemoryAgentProcessRepository()
        val repository = repository(runtimeRepository = runtimeRepository, snapshotStore = snapshotStore)
        val terminatedIds = mutableListOf<String>()
        val services = object : PlatformServices by dummyPlatformServices(eventListener = object : AgenticEventListener {
            override fun onProcessEvent(event: AgentProcessEvent) {
                if (event is AgentProcessTerminatedEvent) terminatedIds += event.processId
            }
        }) {
            override val agentProcessRepository: AgentProcessRepository = repository
            override val billingLedger: BillingLedger = BillingLedger.over(repository)
        }
        val parent = newProcess("parent", services)
        repository.save(parent)
        assertEquals(AgentProcessStatusCode.WAITING, parent.run().status)
        val child = newProcess("child", services, parentId = parent.id)
        child.addObject(Frog("completed result"))
        child.replaceRuntimeState(status = AgentProcessStatusCode.COMPLETED, history = emptyList())
        repository.save(child)
        val version = snapshotStore.findLatestByProcessId(child.id)!!.version

        // The cascade reaches the child, but its successful result must remain available.
        parent.terminateAgent("stop parent")
        assertEquals(listOf(parent.id), terminatedIds)
        assertEquals(AgentProcessStatusCode.COMPLETED, child.status)
        assertEquals(version, snapshotStore.findLatestByProcessId(child.id)!!.version)
        runtimeRepository.delete(child)
        val restored = repository.findById(child.id)!!
        assertEquals(AgentProcessStatusCode.COMPLETED, restored.status)
        assertEquals("completed result", restored.resultOfType(Frog::class.java).name)
    }

    @Test
    fun `checkpoints waiting process on save`() {
        val snapshotStore = InMemoryAgentProcessSnapshotStore()
        val repository = repository(snapshotStore = snapshotStore)
        val process = waitingProcess("p1")

        repository.save(process)

        val snapshot = snapshotStore.findLatestByProcessId("p1")
        assertNotNull(snapshot)
        assertEquals(1, snapshot?.version)
        assertEquals(AgentProcessStatusCode.WAITING, snapshot?.status)
    }

    @Test
    fun `wait policy does not checkpoint non waiting process`() {
        val snapshotStore = InMemoryAgentProcessSnapshotStore()
        val repository = repository(
            snapshotStore = snapshotStore,
            checkpointPolicy = WaitForCheckpointPolicy,
        )
        val process = newProcess("p1")

        repository.save(process)

        assertNull(snapshotStore.findLatestByProcessId("p1"))
    }

    @Test
    fun `checkpoints completed process on save`() {
        val snapshotStore = InMemoryAgentProcessSnapshotStore()
        val repository = repository(snapshotStore = snapshotStore)
        val process = newProcess("p1")
        process.replaceRuntimeState(
            status = AgentProcessStatusCode.COMPLETED,
            history = emptyList(),
        )

        repository.save(process)

        val snapshot = snapshotStore.findLatestByProcessId("p1")
        assertNotNull(snapshot)
        assertEquals(1, snapshot?.version)
        assertEquals(AgentProcessStatusCode.COMPLETED, snapshot?.status)
    }

    @Test
    fun `advances snapshot version on update`() {
        val snapshotStore = InMemoryAgentProcessSnapshotStore()
        val repository = repository(snapshotStore = snapshotStore)
        val process = waitingProcess("p1")

        repository.save(process)
        repository.update(process)

        assertEquals(2, snapshotStore.findLatestByProcessId("p1")?.version)
    }

    @Test
    fun `snapshot save failure on initial save does not register process in runtime repository`() {
        val runtimeRepository = InMemoryAgentProcessRepository()
        val repository = PersistentAgentProcessRepository(
            runtimeRepository = runtimeRepository,
            snapshotStore = FailingAgentProcessSnapshotStore(),
            checkpointPolicy = LifecycleCheckpointPolicy,
            snapshotFactory = snapshotFactory,
            snapshotSerializer = snapshotSerializer,
            snapshotRestorer = snapshotRestorer,
            agents = { listOf(DslWaitingAgent) },
            platformServices = { dummyPlatformServices() },
        )

        assertThrows<AgentProcessPersistenceException> { repository.save(waitingProcess("p1")) }

        assertNull(runtimeRepository.findById("p1"), "process must not be registered when checkpoint fails")
    }

    @Test
    fun `restores process from snapshot when runtime repository misses`() {
        val snapshotStore = InMemoryAgentProcessSnapshotStore()
        val originalRepository = repository(
            runtimeRepository = InMemoryAgentProcessRepository(),
            snapshotStore = snapshotStore,
        )
        val process = waitingProcess("p1")
        originalRepository.save(process)

        val restoringRepository = repository(
            runtimeRepository = InMemoryAgentProcessRepository(),
            snapshotStore = snapshotStore,
        )

        val restored = restoringRepository.findById("p1")

        assertNotNull(restored)
        assertEquals("p1", restored?.id)
        assertEquals(AgentProcessStatusCode.WAITING, restored?.status)
        assertEquals(process.history, restored?.history)
    }

    @Test
    fun `delete removes both the snapshot and the runtime entry`() {
        val snapshotStore = InMemoryAgentProcessSnapshotStore()
        val runtimeRepository = InMemoryAgentProcessRepository()
        val repository = repository(runtimeRepository = runtimeRepository, snapshotStore = snapshotStore)
        val process = waitingProcess("p1")
        repository.save(process)

        repository.delete(process)

        assertNull(snapshotStore.findLatestByProcessId("p1"))
        assertNull(runtimeRepository.findById("p1"))
    }

    @Test
    fun `delete removes the snapshot before the runtime entry`() {
        // Removing the runtime entry first leaves a durable snapshot behind when the
        // snapshot delete then fails, and findById restores from it: a deleted process
        // comes back to life. Snapshot-first mirrors doSave, which checkpoints before
        // registering, so a failure can never leave durable state the runtime denies.
        val snapshotStore = InMemoryAgentProcessSnapshotStore()
        val repository = repository(
            runtimeRepository = FailingDeleteAgentProcessRepository(),
            snapshotStore = snapshotStore,
        )
        val process = waitingProcess("p1")
        repository.save(process)

        assertThrows(IllegalStateException::class.java) { repository.delete(process) }

        assertNull(
            snapshotStore.findLatestByProcessId("p1"),
            "the snapshot must already be gone when the runtime delete fails",
        )
    }

    private fun repository(
        runtimeRepository: AgentProcessRepository = InMemoryAgentProcessRepository(),
        snapshotStore: InMemoryAgentProcessSnapshotStore = InMemoryAgentProcessSnapshotStore(),
        checkpointPolicy: AgentProcessCheckpointPolicy = LifecycleCheckpointPolicy,
    ): PersistentAgentProcessRepository =
        PersistentAgentProcessRepository(
            runtimeRepository = runtimeRepository,
            snapshotStore = snapshotStore,
            checkpointPolicy = checkpointPolicy,
            snapshotFactory = snapshotFactory,
            snapshotSerializer = snapshotSerializer,
            snapshotRestorer = snapshotRestorer,
            agents = { listOf(DslWaitingAgent) },
            platformServices = { dummyPlatformServices() },
        )

    /**
     * Runtime repository that fails only on delete, so the ordering of the two
     * deletes is observable.
     */
    private class FailingDeleteAgentProcessRepository : AgentProcessRepository {
        private val delegate = InMemoryAgentProcessRepository()
        override fun findById(id: String): AgentProcess? = delegate.findById(id)
        override fun findByParentId(parentId: String): List<AgentProcess> = delegate.findByParentId(parentId)
        override fun save(agentProcess: AgentProcess): AgentProcess = delegate.save(agentProcess)
        override fun update(agentProcess: AgentProcess) = delegate.update(agentProcess)
        override fun delete(agentProcess: AgentProcess): Unit =
            throw IllegalStateException("runtime repository unavailable")
    }

    private class FailingAgentProcessSnapshotStore : AgentProcessSnapshotStore {
        override fun save(snapshot: SerializedAgentProcessSnapshot, expectedVersion: Long?): StoredSnapshotMetadata =
            throw AgentProcessPersistenceException("store unavailable")
        override fun findLatestByProcessId(processId: String): SerializedAgentProcessSnapshot? = null
        override fun findByParentId(parentId: String): List<SerializedAgentProcessSnapshot> = emptyList()
        override fun delete(processId: String) {}
    }

    private fun waitingProcess(id: String): SimpleAgentProcess =
        newProcess(id).also {
            assertEquals(AgentProcessStatusCode.WAITING, it.run().status)
        }

    private fun newProcess(
        id: String,
        platformServices: PlatformServices = dummyPlatformServices(),
        parentId: String? = null,
    ): SimpleAgentProcess {
        val blackboard = InMemoryBlackboard()
        blackboard += UserInput("Rod")
        return SimpleAgentProcess(
            id = id,
            parentId = parentId,
            agent = DslWaitingAgent,
            processOptions = ProcessOptions(),
            blackboard = blackboard,
            platformServices = platformServices,
            plannerFactory = DefaultPlannerFactory,
        )
    }
}
