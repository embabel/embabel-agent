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

import com.embabel.agent.api.dsl.Frog
import com.embabel.agent.api.dsl.agent
import com.embabel.agent.core.AgentProcessStatusCode
import com.embabel.agent.core.Budget
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.core.ReplanRequestedException
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.spi.support.DefaultPlannerFactory
import com.embabel.agent.test.integration.IntegrationTestUtils.dummyPlatformServices
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

/**
 * What happens when the only action that can reach the goal asks for a replan every time,
 * as an action whose output keeps failing validation would under the default policy.
 */
class RepeatedReplanTerminationTest {

    @Test
    fun `the only action always asking for a replan is stopped by the action budget`() {
        val attempts = AtomicInteger()
        val alwaysReplans = agent("AlwaysReplans", description = "only action always asks for a replan") {
            transformation<UserInput, LocalPerson>(name = "always_invalid") {
                attempts.incrementAndGet()
                throw ReplanRequestedException("output failed validation")
            }
            transformation<LocalPerson, Frog>(name = "to_frog") { Frog(it.input.name) }
            goal(name = "frog_goal", description = "Turn input into frog", satisfiedBy = Frog::class)
        }
        val blackboard = InMemoryBlackboard()
        blackboard += UserInput("x")
        val process = SimpleAgentProcess(
            id = "always-replans",
            agent = alwaysReplans,
            processOptions = ProcessOptions(),
            blackboard = blackboard,
            platformServices = dummyPlatformServices(),
            plannerFactory = DefaultPlannerFactory,
            parentId = null,
        )

        assertTimeoutPreemptively(Duration.ofSeconds(10)) { process.run() }

        assertEquals(AgentProcessStatusCode.TERMINATED, process.status)
        assertEquals(Budget.DEFAULT_ACTION_LIMIT, attempts.get(), "stopped by the default action budget")
        assertEquals(attempts.get(), process.history.size, "every replan attempt counts as an action")
    }
}
