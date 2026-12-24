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

import com.embabel.agent.api.common.PlatformServices
import com.embabel.agent.api.event.AgentProcessEvent
import com.embabel.agent.api.event.AgentProcessTerminatedEvent
import com.embabel.agent.api.event.AgenticEventListener
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.AgentProcessRepository
import com.embabel.agent.core.AgentProcessStatusCode
import com.embabel.agent.core.EarlyTermination
import com.embabel.agent.core.EarlyTerminationPolicy
import com.embabel.agent.core.ProcessControl
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.spi.support.DefaultPlannerFactory
import com.embabel.agent.support.SimpleTestAgent
import com.embabel.agent.test.common.EventSavingAgenticEventListener
import com.embabel.agent.test.integration.IntegrationTestUtils.dummyPlatformServices
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify

/**
 * The termination event delivered from [AbstractAgentProcess.identifyEarlyTermination] must observe
 * a process whose status is already `TERMINATED`, consistent with every other lifecycle transition
 * (COMPLETED, FAILED, WAITING, PAUSED, STUCK, KILLED) where the status is set before the event is
 * published. A listener reacting to the event must never see a stale, contradictory status.
 */
class AbstractAgentProcessTerminationStatusOrderingTest {

    /** Captures the process status as observed by a listener at event-delivery time. */
    private class StatusCapturingListener : AgenticEventListener {
        var statusAtDelivery: AgentProcessStatusCode? = null
        override fun onProcessEvent(event: AgentProcessEvent) {
            if (event is EarlyTermination) {
                statusAtDelivery = event.agentProcess.status
            }
        }
    }

    /** Exposes the protected hooks needed to drive the termination path directly. */
    private class TestProcess(
        processOptions: ProcessOptions,
        platformServices: PlatformServices,
    ) : ConcurrentAgentProcess(
        id = "term-status-ordering",
        parentId = null,
        agent = SimpleTestAgent,
        processOptions = processOptions,
        blackboard = InMemoryBlackboard(),
        platformServices = platformServices,
        plannerFactory = DefaultPlannerFactory,
    ) {
        fun forceStatus(status: AgentProcessStatusCode) = setStatus(status)
        fun terminationSignal() = terminationRequest
        fun runIdentifyEarlyTermination(): EarlyTermination? = identifyEarlyTermination()

        /** Invoked inside the status transition, to interleave another transition deterministically. */
        var onStatusTransition: (() -> Unit)? = null

        override fun compareAndSetStatus(
            expected: AgentProcessStatusCode,
            status: AgentProcessStatusCode,
        ): Boolean {
            onStatusTransition?.invoke()
            return super.compareAndSetStatus(expected, status)
        }
    }

    @Test
    fun `signal-driven termination event observes TERMINATED status`() {
        val listener = StatusCapturingListener()
        val process = TestProcess(ProcessOptions(), dummyPlatformServices(eventListener = listener))
        process.forceStatus(AgentProcessStatusCode.RUNNING)

        // AGENT-scope signal drives the signal-termination branch.
        process.terminateAgent("stop now")
        process.runIdentifyEarlyTermination()

        assertEquals(
            AgentProcessStatusCode.TERMINATED,
            listener.statusAtDelivery,
            "Listener must observe TERMINATED status when the signal-termination event is delivered",
        )
    }

    @Test
    fun `policy-driven termination event observes TERMINATED status`() {
        val listener = StatusCapturingListener()
        val alwaysTerminate = object : EarlyTerminationPolicy {
            override fun shouldTerminate(agentProcess: AgentProcess) =
                EarlyTermination(agentProcess, error = false, reason = "policy", policy = this)
        }
        val processOptions = ProcessOptions(
            processControl = ProcessControl(earlyTerminationPolicy = alwaysTerminate),
        )
        val process = TestProcess(processOptions, dummyPlatformServices(eventListener = listener))
        process.forceStatus(AgentProcessStatusCode.RUNNING)

        process.runIdentifyEarlyTermination()

        assertEquals(
            AgentProcessStatusCode.TERMINATED,
            listener.statusAtDelivery,
            "Listener must observe TERMINATED status when the policy-termination event is delivered",
        )
    }

    @Test
    fun `immediate termination of ephemeral process skips repository update`() {
        val repository = mock(AgentProcessRepository::class.java)
        val listener = EventSavingAgenticEventListener()
        val services = object : PlatformServices by dummyPlatformServices(eventListener = listener) {
            override val agentProcessRepository = repository
        }
        val process = TestProcess(ProcessOptions(ephemeral = true), services)
        process.forceStatus(AgentProcessStatusCode.WAITING)

        process.terminateAgent("stop now")

        verify(repository, never()).update(process)
        assertEquals(1, listener.processEvents.filterIsInstance<AgentProcessTerminatedEvent>().size)
    }

    @Test
    fun `termination from paused (no next tick) transitions publishes and persists`() {
        val repository = mock(AgentProcessRepository::class.java)
        val listener = EventSavingAgenticEventListener()
        val services = object : PlatformServices by dummyPlatformServices(eventListener = listener) {
            override val agentProcessRepository = repository
        }
        val process = TestProcess(ProcessOptions(), services)
        process.forceStatus(AgentProcessStatusCode.PAUSED)

        process.terminateAgent("stop now")

        assertEquals(AgentProcessStatusCode.TERMINATED, process.status)
        verify(repository).update(process)
        assertEquals(1, listener.processEvents.filterIsInstance<AgentProcessTerminatedEvent>().size)
    }

    @Test
    fun `status changed during termination is not overwritten and no terminated event is published`() {
        val repository = mock(AgentProcessRepository::class.java)
        val listener = EventSavingAgenticEventListener()
        val services = object : PlatformServices by dummyPlatformServices(eventListener = listener) {
            override val agentProcessRepository = repository
        }
        val process = TestProcess(ProcessOptions(), services)
        process.forceStatus(AgentProcessStatusCode.PAUSED)
        // Deterministic interleaving, not threads: the hook runs kill() after
        // terminateAgent has read PAUSED but before its compare-and-set, so
        // the CAS must fail and leave KILLED (and no event/update) in place.
        process.onStatusTransition = { process.kill() }

        process.terminateAgent("stop now")

        assertEquals(AgentProcessStatusCode.KILLED, process.status)
        verify(repository, never()).update(process)
        assertEquals(0, listener.processEvents.filterIsInstance<AgentProcessTerminatedEvent>().size)
    }

    @Test
    fun `paused to running during termination sets signal and emits no terminated event`() {
        val repository = mock(AgentProcessRepository::class.java)
        val listener = EventSavingAgenticEventListener()
        val services = object : PlatformServices by dummyPlatformServices(eventListener = listener) {
            override val agentProcessRepository = repository
        }
        val process = TestProcess(ProcessOptions(), services)
        process.forceStatus(AgentProcessStatusCode.PAUSED)
        // Resumed concurrently before the CAS: the request must be
        // re-dispatched to the RUNNING branch (signal), not dropped.
        process.onStatusTransition = {
            process.onStatusTransition = null
            process.forceStatus(AgentProcessStatusCode.RUNNING)
        }

        process.terminateAgent("stop now")

        assertEquals(AgentProcessStatusCode.RUNNING, process.status)
        assertNotNull(process.terminationSignal(), "Termination signal must be set for the resumed process")
        verify(repository, never()).update(process)
        assertEquals(0, listener.processEvents.filterIsInstance<AgentProcessTerminatedEvent>().size)
    }

    @Test
    fun `waiting to paused during termination retries and terminates once`() {
        val repository = mock(AgentProcessRepository::class.java)
        val listener = EventSavingAgenticEventListener()
        val services = object : PlatformServices by dummyPlatformServices(eventListener = listener) {
            override val agentProcessRepository = repository
        }
        val process = TestProcess(ProcessOptions(), services)
        process.forceStatus(AgentProcessStatusCode.WAITING)
        // Moved to another no-next-tick state before the CAS: retry must
        // still finish TERMINATED with exactly one update and one event.
        process.onStatusTransition = {
            process.onStatusTransition = null
            process.forceStatus(AgentProcessStatusCode.PAUSED)
        }

        process.terminateAgent("stop now")

        assertEquals(AgentProcessStatusCode.TERMINATED, process.status)
        verify(repository).update(process)
        assertEquals(1, listener.processEvents.filterIsInstance<AgentProcessTerminatedEvent>().size)
    }
}
