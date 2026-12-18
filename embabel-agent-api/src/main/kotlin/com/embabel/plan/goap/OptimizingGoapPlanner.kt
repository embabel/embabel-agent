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
        val actions = planningSystem.actions.toList()
        // Map each (condition name, expected value) to the indices of all actions that produce it.
        val actionIndicesByEffect = mutableMapOf<Pair<String, ConditionDetermination>, MutableList<Int>>()
        actions.forEachIndexed { actionIndex, action ->
            for ((condition, value) in action.effects) {
                actionIndicesByEffect.getOrPut(condition to value) { mutableListOf() }.add(actionIndex)
            }
        }

        // Start with all goal preconditions, then work backward through the actions that satisfy them.
        val pendingPreconditions = ArrayDeque<Pair<String, ConditionDetermination>>()
        planningSystem.goals.forEach { goal -> pendingPreconditions.addAll(goal.preconditions.toList()) }
        val isActionRetained = BooleanArray(actions.size)
        while (pendingPreconditions.isNotEmpty()) {
            val precondition = pendingPreconditions.removeFirst()
            // Remove the entry so shared preconditions are processed once. If no action
            // produces this value or we already processed it, continue with the next one.
            val matchingActionIndices = actionIndicesByEffect.remove(precondition) ?: continue
            for (actionIndex in matchingActionIndices) {
                // An action may satisfy several preconditions or belong to a cycle.
                if (isActionRetained[actionIndex]) continue
                isActionRetained[actionIndex] = true

                // An action with no preconditions ends this path. Other queued paths still need tracing.
                val action = actions[actionIndex]
                pendingPreconditions.addAll(action.preconditions.toList())
            }
        }

        // Preserve the original action order regardless of dependency traversal order.
        val retainedActions = actions.filterIndexedTo(mutableSetOf()) { index, _ -> isActionRetained[index] }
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
