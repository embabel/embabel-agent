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
package com.embabel.plan.goap

import com.embabel.common.util.loggerFor
import com.embabel.plan.Action
import com.embabel.plan.Goal
import com.embabel.plan.common.condition.*

/**
 * Abstract class for a Goap planner with common optimization.
 */
abstract class OptimizingGoapPlanner(
    worldStateDeterminer: WorldStateDeterminer,
) : AbstractConditionPlanner(worldStateDeterminer) {

    final override fun planToGoal(
        actions: Collection<Action>,
        goal: Goal,
    ): ConditionPlan? {
        goal as ConditionGoal
        val startState = worldState()
        val directPlan = planToGoalFrom(startState, actions.filterIsInstance<ConditionAction>(), goal)

        val goapActions = actions.filterIsInstance<ConditionAction>()

        // See if changing any unknown conditions could change the result
        val unknownConditions = startState.unknownConditions()
        if (unknownConditions.isNotEmpty()) {
            if (unknownConditions.size > 1) {
                TODO("Handle more than one unknown condition: Have $unknownConditions")
            }
            val condition = unknownConditions.single()
            val variants = startState.variants(condition)
            val allPossiblePlans = variants.map {
                planToGoalFrom(it, goapActions, goal)
            } + directPlan
            if (allPossiblePlans.filterNotNull().distinctBy { it.actions.joinToString { a -> a.name } }.size > 1) {
                // We need to evaluate the condition
                val fullyEvaluatedState = startState + (condition to worldStateDeterminer.determineCondition(condition))
                return planToGoalFrom(fullyEvaluatedState, goapActions, goal)
            }
        }

        // Just use direct plan
        return directPlan
    }

    /**
     * Trace dependencies backward from all goals before planning. Keep alternative routes
     * because conditions are re-evaluated after each action and the chosen route may change.
     * This traversal is independent of the forward and backward optimization of a single plan.
     */
    override fun prune(planningSystem: ConditionPlanningSystem): ConditionPlanningSystem {
        // Each effect is an expected output. Index all producers by both condition and value.
        val actions = planningSystem.actions.toList()
        val producersByEffect = mutableMapOf<Pair<String, ConditionDetermination>, MutableList<Int>>()
        actions.forEachIndexed { index, action ->
            for ((condition, value) in action.effects) {
                producersByEffect.getOrPut(condition to value) { mutableListOf() }.add(index)
            }
        }

        // A precondition can come from any goal or any action retained along any route.
        val pendingPreconditions = ArrayDeque<Pair<String, ConditionDetermination>>()
        planningSystem.goals.forEach { pendingPreconditions.addAll(it.preconditions.toList()) }
        val retained = BooleanArray(actions.size)
        while (pendingPreconditions.isNotEmpty()) {
            // Consume each producer list once, even if multiple routes share a precondition.
            val producers = producersByEffect.remove(pendingPreconditions.removeFirst()) ?: continue
            for (index in producers) {
                // An action may supply several effects. Expand it once, including in cycles.
                if (!retained[index]) {
                    retained[index] = true
                    pendingPreconditions.addAll(actions[index].preconditions.toList())
                }
            }
        }

        // Preserve the original action order regardless of dependency traversal order.
        val retainedActions = actions.filterIndexedTo(mutableSetOf()) { index, _ -> retained[index] }
        loggerFor<OptimizingGoapPlanner>().info(
            "Pruning retained {} of {} actions relevant to goals",
            retainedActions.size,
            actions.size,
        )
        return planningSystem.copy(actions = retainedActions)
    }

    protected abstract fun planToGoalFrom(
        startState: ConditionWorldState,
        actions: Collection<ConditionAction>,
        goal: ConditionGoal,
    ): ConditionPlan?
}
