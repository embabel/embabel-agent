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

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.embabel.plan.common.condition.ConditionAction
import com.embabel.plan.common.condition.ConditionDetermination
import com.embabel.plan.common.condition.ConditionGoal
import com.embabel.plan.common.condition.WorldStateDeterminer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.slf4j.LoggerFactory

class AStarGoapPlannerFanInTest {

    @ParameterizedTest
    @ValueSource(ints = [13, 14, 20])
    fun `fan-in of k unit-cost inputs finds optimal plan`(k: Int) {
        val gathers = (1..k).map { i ->
            ConditionAction(
                name = "gather$i",
                preconditions = mapOf("start" to ConditionDetermination.TRUE, "g$i" to ConditionDetermination.FALSE),
                effects = mapOf("g$i" to ConditionDetermination.TRUE),
                cost = { 1.0 },
            )
        }
        val report = ConditionAction(
            name = "report",
            preconditions = (1..k).associate { "g$it" to ConditionDetermination.TRUE },
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { 1.0 },
        )
        val goal = ConditionGoal(name = "report", preconditions = mapOf("goal" to ConditionDetermination.TRUE))
        val state = mutableMapOf("start" to ConditionDetermination.TRUE, "goal" to ConditionDetermination.FALSE)
        (1..k).forEach { state["g$it"] = ConditionDetermination.FALSE }

        val plan = AStarGoapPlanner(WorldStateDeterminer.fromMap(state)).planToGoal(gathers + report, goal)

        assertNotNull(plan, "no plan for k=$k")
        assertEquals(k + 1, plan!!.actions.size)
        assertEquals("report", plan.actions.last().name)
    }

    @ParameterizedTest
    @ValueSource(ints = [14, 20])
    fun `fan-in of k zero-cost inputs finds plan without exhaustive subset search`(k: Int) {
        val gathers = (1..k).map { i ->
            ConditionAction(
                name = "gather$i",
                preconditions = mapOf("start" to ConditionDetermination.TRUE, "g$i" to ConditionDetermination.FALSE),
                effects = mapOf("g$i" to ConditionDetermination.TRUE),
                cost = { 0.0 },
            )
        }
        val report = ConditionAction(
            name = "report",
            preconditions = (1..k).associate { "g$it" to ConditionDetermination.TRUE },
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { 0.0 },
        )
        val goal = ConditionGoal(name = "report", preconditions = mapOf("goal" to ConditionDetermination.TRUE))
        val state = mutableMapOf("start" to ConditionDetermination.TRUE, "goal" to ConditionDetermination.FALSE)
        (1..k).forEach { state["g$it"] = ConditionDetermination.FALSE }

        val plan = AStarGoapPlanner(WorldStateDeterminer.fromMap(state)).planToGoal(gathers + report, goal)

        assertNotNull(plan, "no plan for zero-cost fan-in k=$k")
        assertEquals(k + 1, plan!!.actions.size)
    }

    @Test
    fun `fan-in of 14 inputs plus 25 runnable distractors plans quickly`() {
        val k = 14
        val gathers = (1..k).map { i ->
            ConditionAction(
                name = "gather$i",
                preconditions = mapOf("start" to ConditionDetermination.TRUE, "g$i" to ConditionDetermination.FALSE),
                effects = mapOf("g$i" to ConditionDetermination.TRUE),
                cost = { 1.0 },
            )
        }
        val report = ConditionAction(
            name = "report",
            preconditions = (1..k).associate { "g$it" to ConditionDetermination.TRUE },
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { 1.0 },
        )
        val distractors = (1..25).map { i ->
            ConditionAction(
                name = "distractor$i",
                preconditions = mapOf("start" to ConditionDetermination.TRUE, "d$i" to ConditionDetermination.FALSE),
                effects = mapOf("d$i" to ConditionDetermination.TRUE),
                cost = { 1.0 },
            )
        }
        // Expensive alternative branch that touches the goal condition so backward relevance retains it
        val expensiveShortcut = ConditionAction(
            name = "expensiveShortcut",
            preconditions = mapOf("d1" to ConditionDetermination.TRUE, "d2" to ConditionDetermination.TRUE),
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { 50.0 },
        )

        val goal = ConditionGoal(name = "report", preconditions = mapOf("goal" to ConditionDetermination.TRUE))
        val state = mutableMapOf("start" to ConditionDetermination.TRUE, "goal" to ConditionDetermination.FALSE)
        (1..k).forEach { state["g$it"] = ConditionDetermination.FALSE }
        (1..25).forEach { state["d$it"] = ConditionDetermination.FALSE }

        val started = System.nanoTime()
        val plan = AStarGoapPlanner(WorldStateDeterminer.fromMap(state))
            .planToGoal(gathers + distractors + expensiveShortcut + report, goal)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertNotNull(plan)
        assertEquals(k + 1, plan!!.actions.size)
        assertEquals("report", plan.actions.last().name)
        assertTrue(elapsedMs < 2_000, "Expected fast planning, took ${elapsedMs}ms")
    }

    @Test
    fun `diamond DAG with shared prerequisite preserves admissibility and picks cheapest plan`() {
        // Diamond branch total cost = 4 + 1 + 1 + 1 = 7.0 (sharedSetup runs once).
        // An inadmissible heuristic that sums prerequisite trees independently would estimate 4+1 + 4+1 + 1 = 11.0
        // and risk preferring the 9.0 monolith path.
        val sharedSetup = ConditionAction(
            name = "sharedSetup",
            preconditions = mapOf("start" to ConditionDetermination.TRUE),
            effects = mapOf("shared" to ConditionDetermination.TRUE),
            cost = { 4.0 },
        )
        val leftBranch = ConditionAction(
            name = "leftBranch",
            preconditions = mapOf("shared" to ConditionDetermination.TRUE),
            effects = mapOf("left" to ConditionDetermination.TRUE),
            cost = { 1.0 },
        )
        val rightBranch = ConditionAction(
            name = "rightBranch",
            preconditions = mapOf("shared" to ConditionDetermination.TRUE),
            effects = mapOf("right" to ConditionDetermination.TRUE),
            cost = { 1.0 },
        )
        val combine = ConditionAction(
            name = "combine",
            preconditions = mapOf(
                "left" to ConditionDetermination.TRUE,
                "right" to ConditionDetermination.TRUE,
            ),
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { 1.0 },
        )
        val monolith = ConditionAction(
            name = "monolith",
            preconditions = mapOf("start" to ConditionDetermination.TRUE),
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { 9.0 },
        )

        val goal = ConditionGoal(name = "goal", preconditions = mapOf("goal" to ConditionDetermination.TRUE))
        val state = mapOf(
            "start" to ConditionDetermination.TRUE,
            "shared" to ConditionDetermination.FALSE,
            "left" to ConditionDetermination.FALSE,
            "right" to ConditionDetermination.FALSE,
            "goal" to ConditionDetermination.FALSE,
        )

        val plan = AStarGoapPlanner(WorldStateDeterminer.fromMap(state))
            .planToGoal(listOf(monolith, sharedSetup, leftBranch, rightBranch, combine), goal)

        assertNotNull(plan)
        assertEquals(4, plan!!.actions.size)
        assertEquals("sharedSetup", plan.actions.first().name)
        assertEquals("combine", plan.actions.last().name)
    }

    @Test
    fun `sub-unit multi-effect action is chosen over multiple single-effect actions`() {
        // Old heuristic returned unsatisfiedGoalConditions (= 3.0), overestimating true cost 0.2.
        val bundle = ConditionAction(
            name = "bundle",
            preconditions = mapOf("start" to ConditionDetermination.TRUE),
            effects = mapOf(
                "g1" to ConditionDetermination.TRUE,
                "g2" to ConditionDetermination.TRUE,
                "g3" to ConditionDetermination.TRUE,
            ),
            cost = { 0.2 },
        )
        val singles = (1..3).map { i ->
            ConditionAction(
                name = "single$i",
                preconditions = mapOf("start" to ConditionDetermination.TRUE),
                effects = mapOf("g$i" to ConditionDetermination.TRUE),
                cost = { 0.1 },
            )
        }
        val goal = ConditionGoal(
            name = "allThree",
            preconditions = mapOf(
                "g1" to ConditionDetermination.TRUE,
                "g2" to ConditionDetermination.TRUE,
                "g3" to ConditionDetermination.TRUE,
            ),
        )
        val state = mapOf(
            "start" to ConditionDetermination.TRUE,
            "g1" to ConditionDetermination.FALSE,
            "g2" to ConditionDetermination.FALSE,
            "g3" to ConditionDetermination.FALSE,
        )

        val plan = AStarGoapPlanner(WorldStateDeterminer.fromMap(state))
            .planToGoal(singles + bundle, goal)

        assertNotNull(plan)
        assertEquals(listOf("bundle"), plan!!.actions.map { it.name })
    }

    @Test
    fun `zero-cost fan-in of 16 inputs with higher-specificity distractors still finds plan`() {
        val k = 16
        val gathers = (1..k).map { i ->
            ConditionAction(
                name = "gather$i",
                preconditions = mapOf("start" to ConditionDetermination.TRUE, "g$i" to ConditionDetermination.FALSE),
                effects = mapOf("g$i" to ConditionDetermination.TRUE),
                cost = { 0.0 },
            )
        }
        // More preconditions (3 > 2) so sortedActions tries distractors first if not pruned/guided
        val distractors = (1..20).map { i ->
            ConditionAction(
                name = "distractor$i",
                preconditions = mapOf(
                    "start" to ConditionDetermination.TRUE,
                    "extra" to ConditionDetermination.TRUE,
                    "d$i" to ConditionDetermination.FALSE,
                ),
                effects = mapOf("d$i" to ConditionDetermination.TRUE),
                cost = { 0.0 },
            )
        }
        val report = ConditionAction(
            name = "report",
            preconditions = (1..k).associate { "g$it" to ConditionDetermination.TRUE },
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { 0.0 },
        )
        val goal = ConditionGoal(name = "report", preconditions = mapOf("goal" to ConditionDetermination.TRUE))
        val state = mutableMapOf(
            "start" to ConditionDetermination.TRUE,
            "extra" to ConditionDetermination.TRUE,
            "goal" to ConditionDetermination.FALSE,
        )
        (1..k).forEach { state["g$it"] = ConditionDetermination.FALSE }
        (1..20).forEach { state["d$it"] = ConditionDetermination.FALSE }

        val plan = AStarGoapPlanner(WorldStateDeterminer.fromMap(state))
            .planToGoal(distractors + gathers + report, goal)

        assertNotNull(plan)
        assertEquals(k + 1, plan!!.actions.size)
    }

    @Test
    fun `logs warning when maxIterations cap is reached before finding a plan`() {
        val chain = (1..5).map { step ->
            val prev = if (step == 1) "start" else "s${step - 1}"
            val next = if (step == 5) "goal" else "s$step"
            ConditionAction(
                name = "step$step",
                preconditions = mapOf(prev to ConditionDetermination.TRUE),
                effects = mapOf(next to ConditionDetermination.TRUE),
                cost = { 1.0 },
            )
        }
        val goal = ConditionGoal(name = "chainedGoal", preconditions = mapOf("goal" to ConditionDetermination.TRUE))
        val state = mapOf(
            "start" to ConditionDetermination.TRUE,
            "s1" to ConditionDetermination.FALSE,
            "s2" to ConditionDetermination.FALSE,
            "s3" to ConditionDetermination.FALSE,
            "s4" to ConditionDetermination.FALSE,
            "goal" to ConditionDetermination.FALSE,
        )

        val logger = LoggerFactory.getLogger(AStarGoapPlanner::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        val plan = try {
            AStarGoapPlanner(WorldStateDeterminer.fromMap(state), maxIterations = 2)
                .planToGoal(chain, goal)
        } finally {
            logger.detachAppender(appender)
        }

        assertNull(plan)
        val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
        assertTrue(
            warnings.any { it.contains("maxIterations (2)") && it.contains("chainedGoal") },
            "Expected WARN log when maxIterations is hit, got: $warnings",
        )
    }

    @Test
    fun `fan-in of 100 unit-cost inputs stops once optimal goal is popped without draining equal-fScore open nodes`() {
        val k = 100
        val gathers = (1..k).map { i ->
            ConditionAction(
                name = "gather$i",
                preconditions = mapOf("start" to ConditionDetermination.TRUE, "g$i" to ConditionDetermination.FALSE),
                effects = mapOf("g$i" to ConditionDetermination.TRUE),
                cost = { 1.0 },
            )
        }
        val report = ConditionAction(
            name = "report",
            preconditions = (1..k).associate { "g$it" to ConditionDetermination.TRUE },
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { 1.0 },
        )
        val goal = ConditionGoal(name = "report", preconditions = mapOf("goal" to ConditionDetermination.TRUE))
        val state = mutableMapOf("start" to ConditionDetermination.TRUE, "goal" to ConditionDetermination.FALSE)
        (1..k).forEach { state["g$it"] = ConditionDetermination.FALSE }

        // Optimal path is popped on iteration k + 2 (= 102), while 99 * 100 / 2 = 4,950 equal-fScore
        // nodes remain in openList. With fScore >= bestGoalScore early exit, maxIterations = 120 suffices
        // without hitting the iteration cap or logging a false WARN.
        val logger = LoggerFactory.getLogger(AStarGoapPlanner::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        val started = System.nanoTime()
        val plan = try {
            AStarGoapPlanner(WorldStateDeterminer.fromMap(state), maxIterations = 120)
                .planToGoal(gathers + report, goal)
        } finally {
            logger.detachAppender(appender)
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000

        assertNotNull(plan)
        assertEquals(k + 1, plan!!.actions.size)
        val warnings = appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
        assertTrue(warnings.isEmpty(), "Should terminate cleanly before maxIterations=120 without WARN, got: $warnings")
        assertTrue(elapsedMs < 2_000, "Expected fast termination on k=100 fan-in, took ${elapsedMs}ms")
    }

    @Test
    fun `negative dynamic action cost is not pruned prematurely by intermediate gScore exceeding direct goal cost`() {
        val direct = ConditionAction(
            name = "direct",
            preconditions = mapOf("start" to ConditionDetermination.TRUE),
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { 1.0 },
        )
        val step1 = ConditionAction(
            name = "step1",
            preconditions = mapOf("start" to ConditionDetermination.TRUE),
            effects = mapOf("mid1" to ConditionDetermination.TRUE),
            cost = { 0.7 },
        )
        val step2 = ConditionAction(
            name = "step2",
            preconditions = mapOf("mid1" to ConditionDetermination.TRUE),
            effects = mapOf("mid2" to ConditionDetermination.TRUE),
            cost = { 0.5 },
        )
        val rebate = ConditionAction(
            name = "rebate",
            preconditions = mapOf("mid2" to ConditionDetermination.TRUE),
            effects = mapOf("goal" to ConditionDetermination.TRUE),
            cost = { -0.6 },
        )
        val goal = ConditionGoal(name = "goal", preconditions = mapOf("goal" to ConditionDetermination.TRUE))
        val state = mapOf(
            "start" to ConditionDetermination.TRUE,
            "mid1" to ConditionDetermination.FALSE,
            "mid2" to ConditionDetermination.FALSE,
            "goal" to ConditionDetermination.FALSE,
        )

        val plan = AStarGoapPlanner(WorldStateDeterminer.fromMap(state))
            .planToGoal(listOf(direct, step1, step2, rebate), goal)

        assertNotNull(plan)
        assertEquals(listOf("step1", "step2", "rebate"), plan!!.actions.map { it.name })
    }
}
