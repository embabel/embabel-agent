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
import com.embabel.agent.api.dsl.evenMoreEvilWizard
import com.embabel.agent.api.event.ActionExecutionStartEvent
import com.embabel.agent.api.event.AgentProcessEvent
import com.embabel.agent.api.event.AgentProcessPlanFormulatedEvent
import com.embabel.agent.api.event.AgentProcessTerminatedEvent
import com.embabel.agent.api.event.PlanVetoedEvent
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.AgentProcessStatusCode
import com.embabel.agent.core.IoBinding
import com.embabel.agent.core.PlanChecker
import com.embabel.agent.core.PlanVerdict
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.spi.support.DefaultPlannerFactory
import com.embabel.agent.test.common.EventSavingAgenticEventListener
import com.embabel.agent.test.integration.IntegrationTestUtils.dummyPlatformServices
import com.embabel.plan.Plan
import com.embabel.plan.WorldState
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * A [PlanChecker] can veto a plan: the process terminates before the plan's next action runs.
 * See https://github.com/embabel/embabel-agent/issues/2039
 */
class PlanCheckerTest {

    private class RecordingPlanChecker(private val verdict: PlanVerdict) : PlanChecker {
        val checked = mutableListOf<Pair<AgentProcess, WorldState>>()

        override fun check(process: AgentProcess, plan: Plan, worldState: WorldState): PlanVerdict {
            checked += process to worldState
            return verdict
        }
    }

    /**
     * Vetoes the plan formulated on the given planning cycle (1-based).
     */
    private class VetoNthPlan(private val vetoOnPlan: Int = 1) : PlanChecker {
        var plansSeen = 0

        override fun check(process: AgentProcess, plan: Plan, worldState: WorldState): PlanVerdict =
            if (++plansSeen == vetoOnPlan) PlanVerdict.veto("Plan for goal ${plan.goal.name} not allowed")
            else PlanVerdict.allow()
    }

    private val events = EventSavingAgenticEventListener()

    private fun platformServices(checkers: List<PlanChecker>): PlatformServices =
        object : PlatformServices by dummyPlatformServices(eventListener = events) {
            override fun planCheckers(): List<PlanChecker> = checkers
        }

    private fun blackboard() = InMemoryBlackboard().apply {
        this += (IoBinding.DEFAULT_BINDING to UserInput("Rod"))
    }

    private fun eventsOf(process: AgentProcess): List<AgentProcessEvent> =
        events.processEvents.filter { it.processId == process.id }

    private fun assertVetoedBeforeAnyAction(process: AgentProcess, reason: String) {
        assertEquals(AgentProcessStatusCode.TERMINATED, process.status)
        assertTrue(process.history.isEmpty(), "No action should run, but ran ${process.history}")
        val received = eventsOf(process)
        assertTrue(received.none { it is ActionExecutionStartEvent }, "No action should start")
        assertTrue(received.none { it is AgentProcessPlanFormulatedEvent }, "A vetoed plan is not published as formulated")
        val terminated = received.filterIsInstance<AgentProcessTerminatedEvent>().single()
        assertEquals(reason, terminated.reason, "The termination event carries the veto reason")
        val vetoed = received.filterIsInstance<PlanVetoedEvent>().single()
        assertEquals(reason, vetoed.reason)
        assertSame(vetoed, process.failureInfo)
    }

    @Nested
    inner class SimpleProcess {

        private fun run(vararg checkers: PlanChecker): AgentProcess =
            SimpleAgentProcess(
                id = "plan-checker-simple",
                parentId = null,
                agent = evenMoreEvilWizard(),
                processOptions = ProcessOptions(),
                blackboard = blackboard(),
                platformServices = platformServices(checkers.toList()),
                plannerFactory = DefaultPlannerFactory,
            ).run()

        @Test
        fun `vetoed plan terminates the process before any action runs`() {
            val process = run(VetoNthPlan())

            assertVetoedBeforeAnyAction(process, "Plan for goal done not allowed")
        }

        @Test
        fun `veto of a later plan stops before its next action`() {
            val vetoer = VetoNthPlan(vetoOnPlan = 2)
            val process = run(vetoer)

            assertEquals(AgentProcessStatusCode.TERMINATED, process.status)
            assertEquals(2, vetoer.plansSeen)
            assertEquals(1, process.history.size, "Only the action of the first plan should run")
        }

        @Test
        fun `approved plans run to completion`() {
            val checker = RecordingPlanChecker(PlanVerdict.allow())
            val process = run(checker)

            assertEquals(AgentProcessStatusCode.COMPLETED, process.status)
            assertEquals(process.history.size, checker.checked.size, "Each plan is checked before its next action")
            assertTrue(checker.checked.all { (checkedProcess, _) -> checkedProcess === process })
        }

        @Test
        fun `first veto wins and later checkers are not called`() {
            val before = RecordingPlanChecker(PlanVerdict.allow())
            val after = RecordingPlanChecker(PlanVerdict.allow())
            val process = run(before, VetoNthPlan(), after)

            assertVetoedBeforeAnyAction(process, "Plan for goal done not allowed")
            assertEquals(1, before.checked.size)
            assertTrue(after.checked.isEmpty(), "Checkers after the veto should not run")
        }
    }

    @Nested
    inner class ConcurrentProcess {

        @Test
        fun `vetoed plan terminates the process before any action runs`() {
            val process = ConcurrentAgentProcess(
                id = "plan-checker-concurrent",
                agent = evenMoreEvilWizard(),
                processOptions = ProcessOptions(),
                blackboard = blackboard(),
                platformServices = platformServices(listOf(VetoNthPlan())),
                parentId = null,
                plannerFactory = DefaultPlannerFactory,
            )

            process.run()

            assertVetoedBeforeAnyAction(process, "Plan for goal done not allowed")
        }
    }
}
