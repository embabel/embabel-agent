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
package com.embabel.agent.spi.support.planchecks

import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.PlanChecker
import com.embabel.agent.core.PlanVerdict
import com.embabel.plan.Plan
import com.embabel.plan.WorldState
import org.springframework.core.annotation.Order

class NoRefundPlanChecker : PlanChecker {

    override fun check(process: AgentProcess, plan: Plan, worldState: WorldState): PlanVerdict =
        if (plan.actions.any { it.name == "issueRefund" }) PlanVerdict.veto("Refunds need a human")
        else PlanVerdict.allow()
}

@Order(1)
class FirstPlanChecker : PlanChecker {

    override fun check(process: AgentProcess, plan: Plan, worldState: WorldState): PlanVerdict = PlanVerdict.allow()
}

abstract class AbstractPlanChecker : PlanChecker

interface MarkerPlanChecker : PlanChecker
