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
package com.embabel.plan.goap.astar

import com.embabel.plan.common.condition.*
import com.embabel.plan.goap.OptimizingGoapPlanner
import java.util.*

/**
 * Implements a Goal-Oriented Action Planning system using the A* algorithm.
 * A* works by finding the optimal sequence of actions to transform an initial state into a goal state
 * while minimizing total cost.
 * See https://en.wikipedia.org/wiki/A*_search_algorithm
 *
 * Uses an admissible Landmark-Cut (LM-cut) delete-relaxation heuristic over `(condition, determination)`
 * facts so fan-in dependencies and distractor actions do not degrade into blind subset enumeration,
 * while guaranteeing optimal (lowest-cost) plans for arbitrary action graphs with shared prerequisites.
 */
internal class AStarGoapPlanner @JvmOverloads constructor(
    worldStateDeterminer: WorldStateDeterminer,
    private val maxIterations: Int = DEFAULT_MAX_ITERATIONS,
) : OptimizingGoapPlanner(worldStateDeterminer) {

    init {
        require(maxIterations > 0) { "maxIterations must be positive, got $maxIterations" }
    }

    companion object {
        internal const val DEFAULT_MAX_ITERATIONS = 10_000
    }

    override fun planToGoalFrom(
        startState: ConditionWorldState,
        actions: Collection<ConditionAction>,
        goal: ConditionGoal,
    ): ConditionPlan? {
        // Quick check: if goal is already satisfied, return empty plan
        if (goal.isAchievable(startState)) {
            return ConditionPlan(emptyList(), goal, worldState = startState)
        }

        // Filter to actions that can directly or transitively contribute to goal preconditions
        val relevantActions = retainActionsRelevantToGoal(actions, goal)

        // Early reachability check to avoid expensive A* search for unreachable goals
        if (!isGoalReachable(startState, relevantActions, goal)) {
            logger.error(
                """Some of the conditions {} of goal '{}' are not satisfied. Make sure to add them as the output/post condition of any one of the action that leads to the goal.""",
                goal.preconditions.keys,
                goal.name,
            )
            return null
        }

        // Sort actions by number of preconditions (descending) to prefer more specific actions
        val sortedActions = relevantActions.sortedByDescending { it.preconditions.size }
        val actionCosts = DoubleArray(sortedActions.size) { idx -> sortedActions[idx].cost(startState) }
        val allActionCostsNonNegative = actionCosts.all { it >= 0.0 }
        val lmCutHeuristic = LmCutHeuristic(sortedActions, actionCosts, goal)

        val initialEstimate = lmCutHeuristic.estimate(startState) ?: return null

        // Open list - states to be evaluated
        val openList = PriorityQueue<SearchNode>()
        var nextSequence = 0L

        // Maps each state to its best known cost
        val gScores = mutableMapOf<ConditionWorldState, Double>().withDefault { Double.MAX_VALUE }

        // Maps each state to its best predecessor state and action
        val cameFrom = mutableMapOf<ConditionWorldState, Pair<ConditionWorldState, ConditionAction?>>()

        // Set to track states that have been fully evaluated
        val closedSet = mutableSetOf<ConditionWorldState>()

        // Initialize with start node
        gScores[startState] = 0.0
        openList.add(
            SearchNode(
                state = startState,
                gScore = 0.0,
                hScore = initialEstimate.costLowerBound,
                estimatedSteps = initialEstimate.stepLowerBound,
                sequence = nextSequence++,
            )
        )

        // Track the best goal state found so far
        var bestGoalNode: SearchNode? = null
        var bestGoalScore = Double.MAX_VALUE

        // Track number of iterations to prevent potential infinite loops
        var iterationCount = 0

        while (openList.isNotEmpty() && iterationCount < maxIterations) {
            iterationCount++
            val current = openList.poll()

            // With an admissible non-negative heuristic and non-negative action costs, openList is
            // ordered by fScore ascending, so once current.fScore >= bestGoalScore no remaining node
            // in openList can ever reach a strictly cheaper goal state.
            if (bestGoalNode != null && allActionCostsNonNegative && current.fScore >= bestGoalScore) {
                break
            }

            // Skip if we've already processed this state at an equal or better cost
            if (current.state in closedSet) continue

            // Mark as processed
            closedSet.add(current.state)

            // Check if this is a goal state
            if (goal.isAchievable(current.state)) {
                if (bestGoalNode == null || current.gScore < bestGoalScore) {
                    bestGoalNode = current
                    bestGoalScore = current.gScore
                }
                continue
            }

            // Try each possible action from the current state
            for (actionIndex in sortedActions.indices) {
                val action = sortedActions[actionIndex]
                if (!action.isAchievable(current.state)) continue

                // Calculate the new state after applying this action
                val nextState = current.state + action

                // Skip if this action doesn't actually change the state (prevents self-loops)
                if (nextState == current.state) continue

                // Calculate total cost to reach nextState via this path
                val tentativeGScore = gScores.getValue(current.state) + actionCosts[actionIndex]

                // Skip if this path would already be more expensive than our best goal so far
                if (bestGoalNode != null && allActionCostsNonNegative && tentativeGScore >= bestGoalScore) {
                    continue
                }

                // If we found a better path to nextState
                if (tentativeGScore < gScores.getValue(nextState)) {
                    val estimate = lmCutHeuristic.estimate(nextState) ?: continue
                    if (
                        bestGoalNode != null &&
                        allActionCostsNonNegative &&
                        tentativeGScore + estimate.costLowerBound >= bestGoalScore
                    ) {
                        continue
                    }

                    cameFrom[nextState] = Pair(current.state, action)
                    gScores[nextState] = tentativeGScore
                    closedSet.remove(nextState)
                    openList.add(
                        SearchNode(
                            state = nextState,
                            gScore = tentativeGScore,
                            hScore = estimate.costLowerBound,
                            estimatedSteps = estimate.stepLowerBound,
                            sequence = nextSequence++,
                        )
                    )
                }
            }
        }

        // If we found a goal state, reconstruct and optimize the plan
        if (bestGoalNode != null) {
            val plan = reconstructPath(cameFrom, bestGoalNode.state)

            // First pass: apply aggressive backward planning optimization
            val optimizedPlan = backwardPlanningOptimization(plan, startState, goal)

            // Second pass: remove any actions that don't contribute to the goal
            val finalPlan = canonicalizeResourceConsumptionOrder(
                forwardPlanningOptimization(optimizedPlan, startState, goal),
                startState,
            )

            return ConditionPlan(finalPlan, goal, worldState = startState)
        }

        if (iterationCount >= maxIterations && openList.isNotEmpty()) {
            logger.warn(
                "GOAP A* planner reached maxIterations ({}) before finding a plan to goal '{}' (expanded={}, open={})",
                maxIterations,
                goal.name,
                closedSet.size,
                openList.size,
            )
        }

        return null
    }

    /**
     * Retains only actions whose effects can directly or transitively satisfy at least one
     * precondition of [goal], preserving input encounter order.
     */
    private fun retainActionsRelevantToGoal(
        actions: Collection<ConditionAction>,
        goal: ConditionGoal,
    ): List<ConditionAction> {
        val actionList = actions.toList()
        if (actionList.isEmpty()) return emptyList()

        val indicesByEffect = mutableMapOf<Pair<String, ConditionDetermination>, MutableList<Int>>()
        actionList.forEachIndexed { index, action ->
            for ((key, value) in action.effects) {
                indicesByEffect.getOrPut(key to value) { mutableListOf() }.add(index)
            }
        }

        val pending = ArrayDeque<Pair<String, ConditionDetermination>>()
        pending.addAll(goal.preconditions.toList())
        val retained = BooleanArray(actionList.size)
        while (pending.isNotEmpty()) {
            val needed = pending.removeFirst()
            val producers = indicesByEffect.remove(needed) ?: continue
            for (idx in producers) {
                if (retained[idx]) continue
                retained[idx] = true
                pending.addAll(actionList[idx].preconditions.toList())
            }
        }

        return actionList.filterIndexed { index, _ -> retained[index] }
    }

    /**
     * Backward planning optimization - works backward from the goal,
     * including only actions that contribute to achieving the goal.
     */
    private fun backwardPlanningOptimization(
        plan: List<ConditionAction>,
        startState: ConditionWorldState,
        goal: ConditionGoal,
    ): List<ConditionAction> {
        if (plan.isEmpty()) return plan

        val targetConditions = goal.preconditions.toMutableMap()
        val keptActions = mutableListOf<ConditionAction>()

        for (action in plan.reversed()) {
            var isNecessary = false
            for ((key, value) in action.effects) {
                if (targetConditions[key] == value) {
                    isNecessary = true
                    targetConditions.remove(key)
                    action.preconditions.forEach { (precKey, precValue) ->
                        targetConditions[precKey] = precValue
                    }
                }
            }
            if (isNecessary) {
                keptActions.add(action)
            }
        }

        return keptActions.reversed()
    }

    /**
     * Forward planning optimization - simulates the plan and removes any actions
     * that don't contribute to achieving the goal.
     */
    private fun forwardPlanningOptimization(
        plan: List<ConditionAction>,
        startState: ConditionWorldState,
        goal: ConditionGoal,
    ): List<ConditionAction> {
        if (plan.isEmpty()) return plan

        val optimizedPlan = mutableListOf<ConditionAction>()
        var currentState = startState

        for (action in plan) {
            if (!action.isAchievable(currentState)) continue
            val nextState = currentState + action
            val progressMade = nextState != currentState &&
                action.effects.any { (key, value) ->
                    goal.preconditions.containsKey(key) &&
                        currentState.state[key] != goal.preconditions[key] &&
                        (value == goal.preconditions[key] || key !in nextState.state)
                }

            if (progressMade) {
                optimizedPlan.add(action)
                currentState = nextState
            }
        }

        val finalState = simulatePlan(startState, optimizedPlan)
        if (!goal.isAchievable(finalState) && plan.isNotEmpty()) {
            return plan
        }

        return optimizedPlan
    }

    /**
     * Simulates applying a sequence of actions to a starting state and returns the final state.
     */
    private fun simulatePlan(
        startState: ConditionWorldState,
        actions: List<ConditionAction>,
    ): ConditionWorldState {
        var currentState = startState
        for (action in actions) {
            if (action.isAchievable(currentState)) {
                currentState += action
            }
        }
        return currentState
    }

    /**
     * Delete-relaxation heuristics naturally defer actions that consume a precondition
     * (e.g. `hasMoney: TRUE -> FALSE`) behind independent lower-specificity actions because
     * keeping the resource true lowers the relaxed estimate by one step. When two adjacent
     * actions commute to the exact same [ConditionWorldState] and the second action consumes
     * one of its own preconditions while having higher specificity (or lower cost at equal
     * specificity), execute the ready resource-consuming action first.
     */
    private fun canonicalizeResourceConsumptionOrder(
        plan: List<ConditionAction>,
        startState: ConditionWorldState,
    ): List<ConditionAction> {
        if (plan.size < 2) return plan
        val result = plan.toMutableList()
        var changed = true
        while (changed) {
            changed = false
            var state = startState
            for (i in 0 until result.size - 1) {
                val first = result[i]
                val second = result[i + 1]
                val secondConsumesPrecondition = second.preconditions.any { (k, v) ->
                    k in second.effects && second.effects[k] != v
                }
                val shouldRunSecondFirst =
                    (secondConsumesPrecondition && second.preconditions.size > first.preconditions.size) ||
                        (second.preconditions.size == first.preconditions.size &&
                            second.cost(startState) < first.cost(startState))
                if (shouldRunSecondFirst && second.isAchievable(state)) {
                    val afterSecond = state + second
                    if (first.isAchievable(afterSecond) && (afterSecond + first) == (state + first) + second) {
                        result[i] = second
                        result[i + 1] = first
                        changed = true
                        break
                    }
                }
                state += first
            }
        }
        return result
    }

    /**
     * Performs a fast backward reachability analysis to determine if a goal is theoretically reachable.
     */
    private fun isGoalReachable(
        startState: ConditionWorldState,
        actions: Collection<ConditionAction>,
        goal: ConditionGoal,
    ): Boolean {
        val producibleEffects = mutableSetOf<Pair<String, ConditionDetermination>>()
        for (action in actions) {
            for ((key, value) in action.effects) {
                producibleEffects.add(key to value)
            }
        }

        for ((key, value) in goal.preconditions) {
            if (startState.state[key] == value) {
                continue
            }
            if ((key to value) !in producibleEffects) {
                return false
            }
        }

        return true
    }

    /**
     * Reconstruct the path from the start state to the goal state using the recorded actions.
     */
    private fun reconstructPath(
        cameFrom: Map<ConditionWorldState, Pair<ConditionWorldState, ConditionAction?>>,
        goalState: ConditionWorldState,
    ): List<ConditionAction> {
        val actions = mutableListOf<ConditionAction>()
        var currentState = goalState

        while (currentState in cameFrom) {
            val (previousState, action) = cameFrom[currentState]!!
            if (action != null) {
                actions.add(action)
            }
            currentState = previousState
        }

        return actions.reversed()
    }
}

private data class HeuristicEstimate(
    val costLowerBound: Double,
    val stepLowerBound: Int,
)

/**
 * Admissible Landmark-Cut (LM-cut) delete-relaxation heuristic (Helmert & Domshlak, ICAPS 2009).
 *
 * Models each `(conditionName, ConditionDetermination)` pair as a propositional fact and iteratively
 * extracts disjunctive action landmarks along justification-graph s-t cuts, partitioning operator
 * costs so shared prerequisites (diamond DAGs) and multi-effect actions are never double-counted.
 * Also computes a unit-cost step bound used strictly for tie-breaking among equal f-score states
 * (such as zero-cost actions).
 */
private class LmCutHeuristic(
    actions: List<ConditionAction>,
    rawActionCosts: DoubleArray,
    private val goal: ConditionGoal,
) {
    private val startFact = 0
    private val factKeys: Array<String>
    private val factValues: Array<ConditionDetermination>
    private val goalFact: Int
    private val totalFacts: Int

    private val opPre: Array<IntArray>
    private val opEff: Array<IntArray>
    private val baseOpCosts: DoubleArray
    private val unitOpCosts: DoubleArray
    private val goalOpIndex: Int
    private val totalOps: Int
    private val consumersByFact: Array<IntArray>
    private val producersOfFact: Array<IntArray>
    private val allUnitCosts: Boolean
    private val allZeroCosts: Boolean
    private val maxHeapCapacity: Int

    init {
        val factIndexMap = LinkedHashMap<Pair<String, ConditionDetermination>, Int>()
        fun internFact(key: String, value: ConditionDetermination): Int =
            factIndexMap.getOrPut(key to value) { factIndexMap.size + 1 }

        for (action in actions) {
            for ((k, v) in action.preconditions) internFact(k, v)
            for ((k, v) in action.effects) internFact(k, v)
        }
        for ((k, v) in goal.preconditions) internFact(k, v)

        val domainFactCount = factIndexMap.size
        factKeys = Array(domainFactCount + 1) { "" }
        factValues = Array(domainFactCount + 1) { ConditionDetermination.FALSE }
        for ((pair, idx) in factIndexMap) {
            factKeys[idx] = pair.first
            factValues[idx] = pair.second
        }
        goalFact = domainFactCount + 1
        totalFacts = domainFactCount + 2

        val preList = ArrayList<IntArray>(actions.size + 1)
        val effList = ArrayList<IntArray>(actions.size + 1)
        val costList = ArrayList<Double>(actions.size + 1)
        val unitList = ArrayList<Double>(actions.size + 1)

        for (i in actions.indices) {
            val action = actions[i]
            if (action.effects.isEmpty()) continue
            val preIds = if (action.preconditions.isEmpty()) {
                intArrayOf(startFact)
            } else {
                IntArray(action.preconditions.size).also { arr ->
                    var pos = 0
                    for ((k, v) in action.preconditions) {
                        arr[pos++] = factIndexMap.getValue(k to v)
                    }
                }
            }
            val effIds = IntArray(action.effects.size).also { arr ->
                var pos = 0
                for ((k, v) in action.effects) {
                    arr[pos++] = factIndexMap.getValue(k to v)
                }
            }
            preList.add(preIds)
            effList.add(effIds)
            costList.add(maxOf(0.0, rawActionCosts[i]))
            unitList.add(1.0)
        }

        goalOpIndex = preList.size
        val goalPreIds = if (goal.preconditions.isEmpty()) {
            intArrayOf(startFact)
        } else {
            IntArray(goal.preconditions.size).also { arr ->
                var pos = 0
                for ((k, v) in goal.preconditions) {
                    arr[pos++] = factIndexMap.getValue(k to v)
                }
            }
        }
        preList.add(goalPreIds)
        effList.add(intArrayOf(goalFact))
        costList.add(0.0)
        unitList.add(0.0)

        totalOps = preList.size
        opPre = preList.toTypedArray()
        opEff = effList.toTypedArray()
        baseOpCosts = costList.toDoubleArray()
        unitOpCosts = unitList.toDoubleArray()

        val tempConsumers = Array(totalFacts) { ArrayList<Int>() }
        val tempProducers = Array(totalFacts) { ArrayList<Int>() }
        for (op in 0 until totalOps) {
            for (f in opPre[op]) {
                tempConsumers[f].add(op)
            }
            for (e in opEff[op]) {
                tempProducers[e].add(op)
            }
        }
        consumersByFact = Array(totalFacts) { f -> tempConsumers[f].toIntArray() }
        producersOfFact = Array(totalFacts) { f -> tempProducers[f].toIntArray() }
        allUnitCosts = (0 until goalOpIndex).all { baseOpCosts[it] == 1.0 }
        allZeroCosts = (0 until goalOpIndex).all { baseOpCosts[it] == 0.0 }
        var edgeCount = 0
        for (op in 0 until totalOps) {
            edgeCount += opEff[op].size
        }
        maxHeapCapacity = totalFacts + edgeCount + 1
    }

    /**
     * Returns an admissible `(costLowerBound, stepLowerBound)` pair for [state],
     * or `null` if [goal] is unreachable from [state] even under delete relaxation.
     */
    fun estimate(state: ConditionWorldState): HeuristicEstimate? {
        if (goal.isAchievable(state)) {
            return HeuristicEstimate(0.0, 0)
        }

        val initialFacts = BooleanArray(totalFacts)
        initialFacts[startFact] = true
        val stateMap = state.state
        for (idx in 1 until goalFact) {
            if (stateMap[factKeys[idx]] == factValues[idx]) {
                initialFacts[idx] = true
            }
        }

        val stepBoundDouble = runLmCut(initialFacts, unitOpCosts)
        if (stepBoundDouble.isInfinite()) {
            return null
        }
        val stepBound = (stepBoundDouble + 0.5).toInt()
        val costBound = when {
            allUnitCosts -> stepBoundDouble
            allZeroCosts -> 0.0
            else -> {
                val c = runLmCut(initialFacts, baseOpCosts)
                if (c.isInfinite()) {
                    return null
                }
                c
            }
        }
        return HeuristicEstimate(costBound, stepBound)
    }

    private fun runLmCut(initialFacts: BooleanArray, initialCosts: DoubleArray): Double {
        val opCosts = initialCosts.clone()
        val hMax = DoubleArray(totalFacts)
        val remPre = IntArray(totalOps)
        val pcf = IntArray(totalOps)
        val inGoalZone = BooleanArray(totalFacts)
        val inBeforeZone = BooleanArray(totalFacts)
        val queue = IntArray(totalFacts)
        val heapFacts = IntArray(maxHeapCapacity)
        val heapDists = DoubleArray(maxHeapCapacity)

        var totalLowerBound = 0.0

        while (true) {
            // 1. Compute h_max and precondition-choice-function (pcf) via zero-allocation Dijkstra
            hMax.fill(Double.POSITIVE_INFINITY)
            for (op in 0 until totalOps) {
                remPre[op] = opPre[op].size
                pcf[op] = -1
            }

            var heapSize = 0
            fun pushHeap(fact: Int, dist: Double) {
                var idx = heapSize++
                while (idx > 0) {
                    val parent = (idx - 1) ushr 1
                    if (heapDists[parent] <= dist) break
                    heapFacts[idx] = heapFacts[parent]
                    heapDists[idx] = heapDists[parent]
                    idx = parent
                }
                heapFacts[idx] = fact
                heapDists[idx] = dist
            }

            for (f in 0 until goalFact) {
                if (initialFacts[f]) {
                    hMax[f] = 0.0
                    pushHeap(f, 0.0)
                }
            }

            while (heapSize > 0) {
                val topFact = heapFacts[0]
                val topDist = heapDists[0]
                heapSize--
                if (heapSize > 0) {
                    val lastFact = heapFacts[heapSize]
                    val lastDist = heapDists[heapSize]
                    var idx = 0
                    val half = heapSize ushr 1
                    while (idx < half) {
                        var child = (idx shl 1) + 1
                        val right = child + 1
                        if (right < heapSize && heapDists[right] < heapDists[child]) {
                            child = right
                        }
                        if (lastDist <= heapDists[child]) break
                        heapFacts[idx] = heapFacts[child]
                        heapDists[idx] = heapDists[child]
                        idx = child
                    }
                    heapFacts[idx] = lastFact
                    heapDists[idx] = lastDist
                }

                if (topDist > hMax[topFact]) continue

                for (op in consumersByFact[topFact]) {
                    val left = remPre[op] - 1
                    remPre[op] = left
                    if (left == 0) {
                        var bestPre = opPre[op][0]
                        var bestPreCost = hMax[bestPre]
                        for (i in 1 until opPre[op].size) {
                            val candidate = opPre[op][i]
                            val candidateCost = hMax[candidate]
                            if (candidateCost > bestPreCost) {
                                bestPreCost = candidateCost
                                bestPre = candidate
                            }
                        }
                        pcf[op] = bestPre
                        val targetCost = bestPreCost + opCosts[op]
                        for (e in opEff[op]) {
                            if (targetCost < hMax[e]) {
                                hMax[e] = targetCost
                                pushHeap(e, targetCost)
                            }
                        }
                    }
                }
            }

            val goalHMax = hMax[goalFact]
            if (goalHMax.isInfinite()) {
                return Double.POSITIVE_INFINITY
            }
            if (goalHMax <= ZERO_EPS) {
                return totalLowerBound
            }

            // 2. Build goal zone N*: facts reaching goalFact via zero-cost pcf edges
            inGoalZone.fill(false)
            var head = 0
            var tail = 0
            inGoalZone[goalFact] = true
            queue[tail++] = goalFact
            while (head < tail) {
                val fact = queue[head++]
                for (op in producersOfFact[fact]) {
                    if (remPre[op] == 0 && opCosts[op] == 0.0) {
                        val preFact = pcf[op]
                        if (preFact >= 0 && !inGoalZone[preFact]) {
                            inGoalZone[preFact] = true
                            queue[tail++] = preFact
                        }
                    }
                }
            }

            // 3. Build before-goal zone N^0: facts reachable from initialFacts in G_pcf without entering N*
            inBeforeZone.fill(false)
            head = 0
            tail = 0
            for (f in 0 until goalFact) {
                if (initialFacts[f] && !inGoalZone[f]) {
                    inBeforeZone[f] = true
                    queue[tail++] = f
                }
            }
            while (head < tail) {
                val fact = queue[head++]
                for (op in consumersByFact[fact]) {
                    if (remPre[op] == 0 && pcf[op] == fact) {
                        for (e in opEff[op]) {
                            if (!inGoalZone[e] && !inBeforeZone[e]) {
                                inBeforeZone[e] = true
                                queue[tail++] = e
                            }
                        }
                    }
                }
            }

            // 4. Extract landmark cut L: operators with pcf[op] in N^0 and at least one effect in N*
            val cutOps = ArrayList<Int>()
            var minCutCost = Double.POSITIVE_INFINITY
            for (op in 0 until goalOpIndex) {
                if (remPre[op] == 0 && inBeforeZone[pcf[op]]) {
                    var entersGoalZone = false
                    for (e in opEff[op]) {
                        if (inGoalZone[e]) {
                            entersGoalZone = true
                            break
                        }
                    }
                    if (entersGoalZone) {
                        cutOps.add(op)
                        if (opCosts[op] < minCutCost) {
                            minCutCost = opCosts[op]
                        }
                    }
                }
            }

            if (cutOps.isEmpty() || minCutCost <= ZERO_EPS || minCutCost.isInfinite()) {
                return totalLowerBound
            }

            totalLowerBound += minCutCost
            for (op in cutOps) {
                val updated = opCosts[op] - minCutCost
                opCosts[op] = if (updated <= ZERO_EPS) 0.0 else updated
            }
        }
    }

    companion object {
        private const val ZERO_EPS = 1e-12
    }
}

/**
 * Represents a node in the A* search algorithm.
 * Prioritized by `fScore = gScore + hScore`, breaking ties toward lower `hScore`
 * (closer to goal), fewer remaining delete-relaxed steps, and finally FIFO insertion order
 * (which preserves the specificity ordering of actions).
 */
private class SearchNode(
    val state: ConditionWorldState,
    val gScore: Double,
    val hScore: Double,
    private val estimatedSteps: Int,
    private val sequence: Long,
) : Comparable<SearchNode> {
    val fScore: Double = gScore + hScore

    override fun compareTo(other: SearchNode): Int {
        val fCmp = fScore.compareTo(other.fScore)
        if (fCmp != 0) return fCmp
        val hCmp = hScore.compareTo(other.hScore)
        if (hCmp != 0) return hCmp
        val stepCmp = estimatedSteps.compareTo(other.estimatedSteps)
        if (stepCmp != 0) return stepCmp
        return sequence.compareTo(other.sequence)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SearchNode) return false
        return state == other.state
    }

    override fun hashCode(): Int = state.hashCode()
}
