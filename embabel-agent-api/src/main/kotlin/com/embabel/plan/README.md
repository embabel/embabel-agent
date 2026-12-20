# Planning module

## Lower level module for planning and scheduling. Used by Embabel Agent Platform.

## A* GOAP Planner Algorithm Overview

The A* GOAP (Goal-Oriented Action Planning) Planner is an implementation of the A* search algorithm specifically
designed for planning sequences of actions to achieve specified goals.
The algorithm efficiently finds the optimal path from an initial world state to a goal state by exploring potential
action sequences and minimizing overall cost.

### Core Algorithm Components

The A* GOAP Planner consists of several key components:

1. A Search*: Finds optimal action sequences by exploring the state space
2. Forward Planning: Simulates actions from the start state toward goals
3. Backward Planning: Optimizes plans by working backward from goals
4. Plan Simulation: Verifies that plans achieve intended goals
5. Pruning: Removes irrelevant actions to create efficient plans

### A* Search Algorithm

The A* search algorithm operates by maintaining:

- Open List: A priority queue of states to explore, ordered by f-score
- Closed Set: States already fully explored
- g-score: Cost accumulated so far to reach a state
- h-score: Heuristic estimate of remaining cost to goal
- f-score: Total estimated cost (g-score + h-score)

### Process Flow

1. Initialization:
    - Begin with the start state in the open list
    - Set its g-score to 0 and calculate its h-score
2. Main Loop:
    - While the Open List is not empty:
    - Select the state with the lowest f-score from the open list
    - If this state satisfies the goal, construct and return the plan
    - Otherwise, mark the state as processed (add to closed set)
    - For each applicable action, generate the next state and add to open list if it better than existing paths
3. Path Reconstruction:
   When a goal state is found, reconstruct the path by following predecessors
    - Create a plan consisting of the sequence of actions
      Reference: [AStarGoapPlanner](goap/astar/AStarGoapPlanner.kt):planToGoalFrom:

### Forward and Backward Planning Optimization

Once A* finds a plan, the backward and forward passes simplify that plan's action sequence.
Removing a step from one plan leaves the action available for future plans.

1. Backward Planning Optimization

This pass works backward from the goal conditions to identify only actions that contribute to achieving the goal

Reference: [AStarGoapPlanner](goap/astar/AStarGoapPlanner.kt):_backwardPlanningOptimization_

2. Forward Planning Optimization

This pass simulates the plan from the start state and removes actions that don't make progress toward the goal:

Reference: [AStarGoapPlanner](goap/astar/AStarGoapPlanner.kt):_forwardPlanningOptimization_

3. Plan Simulation

Plan simulation executes actions in sequence to verify the plan's correctness:

Reference: _function simulatePlan(startState, actions)_

### Pruning Planning Systems

Before planning, `OptimizingGoapPlanner.prune` removes actions that cannot contribute to any selected goal.
It keeps the goals and preserves the original order of the remaining actions.

A precondition specifies a condition and its required value (`TRUE`, `FALSE`, or `UNKNOWN`).
An effect describes a condition and the value an action is expected to produce.
Starting with the preconditions of all selected goals, the planner keeps every action that produces
a matching effect. It then traces the preconditions of those actions in the same way.
An action is removed if none of its effects matches a precondition encountered during this search.

For example, a goal may be reached directly or after asking the user for clarification.
Keeping only the actions in the cheapest initial plan would discard the clarification route.
The agent re-evaluates conditions after each action, so a route that was unavailable at the start
may become necessary. Pruning keeps both routes so that the planner can choose an executable
plan based on the current world state and action costs.

The planner indexes actions by effect once per pruning call. If two actions depend on each other's
outputs, following their preconditions could lead back to the first action. The planner expands
each retained action only once, so the search stops even in a dependency cycle.

#### Heuristic Function

The heuristic function estimates the cost to reach the goal from a given state:

### Complete Planning Process

1. Initialize with start state, actions, and goal conditions
2. Run A search* to find an initial action sequence
3. Apply backward planning optimization to eliminate unnecessary actions
4. Apply forward planning optimization to further refine the plan
5. Verify the plan through simulation
6. Return the optimized action sequence or null if no valid plan exists

### Agent Pruning Process

When pruning an agent for specific goals, the framework uses the retained actions to create
a new agent. It also keeps the conditions referenced by those actions.

### Progress Determination Logic in A* GOAP Planning

The progress determination logic in method **forwardPlanningOptimization** is a critical part of the forward planning
optimization in the A* GOAP algorithm. This logic ensures that only actions that meaningfully progress the
state toward the goal are included in the final plan.

#### Progress Determination Expression

      progressMade = nextState != currentState &&
      action.effects.any { (key, value) ->
            goal.preconditions.containsKey(key) &&
            currentState[key] != goal.preconditions[key] &&
            (value == goal.preconditions[key] || key not in nextState)
      }

#### Detailed Explanation

The expression evaluates to true only when an action makes meaningful progress toward achieving the goal state. Let's
break down each component:

1. nextState != currentState
    - Verifies that the action actually changes the world state
    - Prevents including actions that have no effect
2. action.effects.any { ... }
    - Examines each effect the action produces
    - Returns true if ANY effect satisfies the inner condition
3. goal.preconditions.containsKey(key)
    - Ensures we only consider effects that relate to conditions required by the goal
    - Ignores effects that modify conditions irrelevant to our goal
4. currentState[key] != goal.preconditions[key]
    - Checks that the current condition value differs from what the goal requires
    - Only counts progress if we're changing a condition that needs changing
5. (value == goal.preconditions[key] || key not in nextState)
    - This checks one of two possible ways an action can make progress:
    - value == goal.preconditions[key]
    - The action changes the condition to exactly match what the goal requires
    - Direct progress toward goal achievement
        - key not in nextState
            - The action removes the condition from the state entirely
    - This is considered progress if the condition was previously in an incorrect state
    - Allows for actions that clear obstacles or reset conditions
