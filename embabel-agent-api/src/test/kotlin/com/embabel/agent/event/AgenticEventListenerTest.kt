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
package com.embabel.agent.event

import com.embabel.agent.api.dsl.evenMoreEvilWizard
import com.embabel.agent.api.event.*
import com.embabel.agent.api.tool.TerminateAgentException
import com.embabel.agent.test.integration.IntegrationTestUtils.dummyAgentPlatform
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class AgenticEventListenerTest {

    @Nested
    inner class MulticastAgenticEventListenerTest {

        @Test
        fun `can recover from errors in platform event`() {
            val l1 = object : AgenticEventListener {
                override fun onPlatformEvent(event: AgentPlatformEvent) {
                    TODO()
                }
            }
            val ml = AgenticEventListener.of(l1)
            ml.onPlatformEvent(
                AgentDeploymentEvent(
                    agentPlatform = dummyAgentPlatform(),
                    agent = evenMoreEvilWizard(),
                )
            )
        }

        @Test
        fun `can recover from errors in process event`() {
            val l1 = object : AgenticEventListener {
                override fun onProcessEvent(event: AgentProcessEvent) {
                    TODO()
                }
            }
            val ml = AgenticEventListener.of(l1)
            ml.onProcessEvent(
                AgentProcessCreationEvent(
                    agentProcess = mockk(relaxed = true),
                )
            )
        }

        @Test
        fun `rethrows a plan veto after every listener received the event`() {
            val veto = TerminateAgentException("vetoed")
            val vetoer = object : AgenticEventListener {
                override fun onProcessEvent(event: AgentProcessEvent) {
                    throw veto
                }
            }
            val received = mutableListOf<AgentProcessEvent>()
            val recorder = object : AgenticEventListener {
                override fun onProcessEvent(event: AgentProcessEvent) {
                    received += event
                }
            }
            val event = AgentProcessPlanFormulatedEvent(
                agentProcess = mockk(relaxed = true),
                worldState = mockk(relaxed = true),
                plan = mockk(relaxed = true),
            )

            val thrown = assertThrows<TerminateAgentException> {
                AgenticEventListener.of(vetoer, recorder).onProcessEvent(event)
            }

            assertSame(veto, thrown)
            assertEquals(listOf(event), received)
        }

        @Test
        fun `logs TerminateAgentException from events other than the plan`() {
            val l1 = object : AgenticEventListener {
                override fun onProcessEvent(event: AgentProcessEvent) {
                    throw TerminateAgentException("not a plan")
                }
            }
            AgenticEventListener.of(l1).onProcessEvent(
                AgentProcessCreationEvent(
                    agentProcess = mockk(relaxed = true),
                )
            )
        }
    }

}
