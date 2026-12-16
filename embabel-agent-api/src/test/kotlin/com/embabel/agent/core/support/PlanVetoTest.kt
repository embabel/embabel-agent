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

import com.embabel.agent.api.dsl.evenMoreEvilWizard
import com.embabel.agent.api.event.ActionExecutionStartEvent
import com.embabel.agent.api.event.AgentProcessEvent
import com.embabel.agent.api.event.AgentProcessPlanFormulatedEvent
import com.embabel.agent.api.event.AgentProcessTerminatedEvent
import com.embabel.agent.api.event.AgenticEventListener
import com.embabel.agent.api.tool.TerminateAgentException
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.AgentProcessStatusCode
import com.embabel.agent.core.IoBinding
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.spi.support.DefaultPlannerFactory
import com.embabel.agent.test.common.EventSavingAgenticEventListener
import com.embabel.agent.test.integration.IntegrationTestUtils.dummyAgentPlatform
import com.embabel.agent.test.integration.IntegrationTestUtils.dummyPlatformServices
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * A listener can veto a plan by throwing [TerminateAgentException] from
 * [AgentProcessPlanFormulatedEvent]: the process terminates before the plan's next action runs.
 * See https://github.com/embabel/embabel-agent/issues/2039
 */
class PlanVetoTest {

    /**
     * Vetoes the plan formulated on the given planning cycle (1-based).
     */
    private class PlanVetoer(private val vetoOnPlan: Int = 1) : AgenticEventListener {
        var plansSeen = 0

        override fun onProcessEvent(event: AgentProcessEvent) {
            if (event is AgentProcessPlanFormulatedEvent && ++plansSeen == vetoOnPlan) {
                throw TerminateAgentException("Plan for goal ${event.plan.goal.name} not allowed")
            }
        }
    }

    private val events = EventSavingAgenticEventListener()

    private fun eventsOf(process: AgentProcess): List<AgentProcessEvent> =
        events.processEvents.filter { it.processId == process.id }

    private fun assertVetoedBeforeAnyAction(process: AgentProcess) {
        assertEquals(AgentProcessStatusCode.TERMINATED, process.status)
        assertTrue(process.history.isEmpty(), "No action should run, but ran ${process.history}")
        val received = eventsOf(process)
        assertTrue(received.none { it is ActionExecutionStartEvent }, "No action should start")
        assertEquals(1, received.count { it is AgentProcessTerminatedEvent })
    }

    @Nested
    inner class SimpleProcess {

        private fun run(processListener: AgenticEventListener, platformListener: AgenticEventListener): AgentProcess =
            dummyAgentPlatform(listener = platformListener)
                .createAgentProcess(
                    evenMoreEvilWizard(),
                    ProcessOptions(listeners = listOf(processListener)),
                    mapOf(IoBinding.DEFAULT_BINDING to UserInput("Rod")),
                )
                .run()

        @Test
        fun `process listener vetoes the plan before any action runs`() {
            val process = run(processListener = PlanVetoer(), platformListener = events)

            assertVetoedBeforeAnyAction(process)
            assertTrue(
                eventsOf(process).any { it is AgentProcessPlanFormulatedEvent },
                "Other listeners still receive the vetoed plan",
            )
        }

        @Test
        fun `platform listener vetoes the plan before any action runs`() {
            val process = run(processListener = events, platformListener = PlanVetoer())

            assertVetoedBeforeAnyAction(process)
        }

        @Test
        fun `veto of a later plan stops before its first action`() {
            val vetoer = PlanVetoer(vetoOnPlan = 2)
            val process = run(processListener = vetoer, platformListener = events)

            assertEquals(AgentProcessStatusCode.TERMINATED, process.status)
            assertEquals(2, vetoer.plansSeen)
            assertEquals(1, process.history.size, "Only the action of the first plan should run")
        }

        @Test
        fun `other listener exceptions do not stop the process`() {
            val failing = object : AgenticEventListener {
                override fun onProcessEvent(event: AgentProcessEvent) {
                    if (event is AgentProcessPlanFormulatedEvent) {
                        throw IllegalStateException("listener bug")
                    }
                }
            }
            val process = run(processListener = failing, platformListener = events)

            assertEquals(AgentProcessStatusCode.COMPLETED, process.status)
        }
    }

    @Nested
    inner class ConcurrentProcess {

        @Test
        fun `listener vetoes the plan before any action runs`() {
            val blackboard = InMemoryBlackboard()
            blackboard += (IoBinding.DEFAULT_BINDING to UserInput("Rod"))
            val process = ConcurrentAgentProcess(
                id = "plan-veto",
                agent = evenMoreEvilWizard(),
                processOptions = ProcessOptions(listeners = listOf(PlanVetoer())),
                blackboard = blackboard,
                platformServices = dummyPlatformServices(eventListener = events),
                parentId = null,
                plannerFactory = DefaultPlannerFactory,
            )

            process.run()

            assertVetoedBeforeAnyAction(process)
        }
    }
}
