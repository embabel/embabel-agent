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
package com.embabel.agent.core

import com.embabel.plan.Plan
import com.embabel.plan.WorldState

/**
 * Checks each plan an [AgentProcess] formulates, before the plan's next action runs.
 * A [PlanVerdict.Veto] terminates the process: no action of the plan runs.
 *
 * Checkers are plain classes with a no-arg constructor, found on the classpath
 * in the packages listed in `embabel.agent.plan-checkers.packages`.
 * Implementations should be stateless and thread-safe.
 */
fun interface PlanChecker {

    fun check(
        process: AgentProcess,
        plan: Plan,
        worldState: WorldState,
    ): PlanVerdict
}

sealed interface PlanVerdict {

    data object Allow : PlanVerdict

    data class Veto(val reason: String) : PlanVerdict

    companion object {

        @JvmStatic
        fun allow(): PlanVerdict = Allow

        @JvmStatic
        fun veto(reason: String): PlanVerdict = Veto(reason)
    }
}
