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

import com.embabel.agent.api.event.AbstractAgentProcessEvent
import com.embabel.agent.core.EarlyTerminationPolicy.Companion.maxActions
import com.embabel.agent.core.support.AbstractAgentProcess
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * Event triggered when an agent process is terminated early by a policy.
 *
 * @param agentProcess The agent process that is being terminated
 * @param error Whether the termination is considered an error
 * @param reason A human-readable explanation of why the process is being terminated
 * @param policy The policy that triggered the termination
 */
class EarlyTermination(
    agentProcess: AgentProcess,
    val error: Boolean,
    val reason: String,
    val policy: EarlyTerminationPolicy,
) : AbstractAgentProcessEvent(agentProcess) {

    override fun toString(): String = "Early termination by policy ${policy.name} - $reason"
}

/**
 * Enables early termination of an agent process.
 *
 * Early termination policies provide a mechanism to stop agent processes before they
 * naturally complete. This is useful for enforcing constraints like maximum number of actions,
 * budget limits, or other custom termination conditions.
 *
 * Implementations should be stateless and thread-safe.
 */
interface EarlyTerminationPolicy {

    /**
     * The name of this policy, used for logging and debugging.
     * By default, uses the simple class name.
     */
    val name: String get() = this::class.simpleName ?: "Unknown"

    /**
     * Checks if the agent process should be terminated early.
     *
     * @param agentProcess The agent process to evaluate
     * @return An EarlyTermination object if the process should be terminated, or null if it should continue
     */
    fun shouldTerminate(agentProcess: AgentProcess): EarlyTermination?

    companion object {

        /**
         * Policy that terminates the process if it becomes stuck.
         * This can be useful with utility planning,
         * when we might want an AgentProcess to terminate without error if it cannot make progress.
         */
        @JvmStatic
        val ON_STUCK: EarlyTerminationPolicy = OnStuckEarlyTerminationPolicy

        /**
         * Creates a policy that terminates the process after a maximum number of actions.
         *
         * @param maxActions The maximum number of actions allowed
         * @return An EarlyTerminationPolicy that enforces the action limit
         */
        @JvmStatic
        fun maxActions(maxActions: Int): EarlyTerminationPolicy =
            MaxActionsEarlyTerminationPolicy(maxActions)

        @JvmStatic
        fun maxTokens(maxTokens: Int): EarlyTerminationPolicy =
            MaxTokensEarlyTerminationPolicy(maxTokens)

        /**
         * Combines multiple early termination policies into one.
         * The process will terminate if any of the provided policies triggers termination.
         * Policies are evaluated in the order they are provided.
         *
         * @param earlyTerminationPolicies The policies to combine
         * @return A combined EarlyTerminationPolicy
         */
        @JvmStatic
        fun firstOf(vararg earlyTerminationPolicies: EarlyTerminationPolicy): EarlyTerminationPolicy =
            FirstOfEarlyTerminationPolicy(earlyTerminationPolicies.toList())

        /**
         * Fallback budget limit for the agent process.
         * This is a last resort termination policy to prevent runaway costs.
         * A call to a model without a price also terminates the process with an error at the next check,
         * because its spend is unknown. An infinite [budget] never terminates.
         *
         * @param budget The maximum cost allowed for the process in dollars
         * @return An EarlyTerminationPolicy that enforces the budget limit
         */
        @JvmStatic
        fun hardBudgetLimit(budget: Double): EarlyTerminationPolicy =
            MaxCostEarlyTerminationPolicy(budget)
    }
}

private object OnStuckEarlyTerminationPolicy : EarlyTerminationPolicy {
    override fun shouldTerminate(agentProcess: AgentProcess): EarlyTermination? =
        if (agentProcess.status == AgentProcessStatusCode.STUCK) {
            EarlyTermination(
                agentProcess = agentProcess,
                error = false,
                reason = "Agent process is stuck",
                policy = this,
            )
        } else null

}

private data class MaxActionsEarlyTerminationPolicy(
    private val maxActions: Int,
) : EarlyTerminationPolicy {
    override fun shouldTerminate(agentProcess: AgentProcess): EarlyTermination? =
        if (agentProcess.history.size >= maxActions) {
            EarlyTermination(
                agentProcess = agentProcess,
                error = true,
                reason = "Max actions of $maxActions reached",
                policy = this,
            )
        } else null

}

private data class MaxTokensEarlyTerminationPolicy(
    private val maxTokens: Int,
) : EarlyTerminationPolicy {
    override fun shouldTerminate(agentProcess: AgentProcess): EarlyTermination? =
        if ((agentProcess.totalUsage().totalTokens ?: 0) >= maxTokens) {
            EarlyTermination(
                agentProcess = agentProcess,
                error = true,
                reason = "Max tokens of $maxTokens reached",
                policy = this,
            )
        } else null

}

/**
 * Stops the process once its known cost reaches [budget]. [stopOnUnpricedModel] is true for a cost limit the
 * caller set and decides what happens when a model has no price, which makes the cost unknowable.
 */
internal data class MaxCostEarlyTerminationPolicy(
    private val budget: Double,
    private val stopOnUnpricedModel: Boolean = true,
) : EarlyTerminationPolicy {

    override val name: String get() = "MaxCostEarlyTerminationPolicy"

    /**
     * Applies these checks to the process and its children, in order:
     * 1. An infinite [budget] never terminates.
     * 2. A model without a price terminates with an error if [stopOnUnpricedModel].
     * 3. Otherwise that model is logged once per top-level run, and checking continues.
     * 4. A known cost at or above [budget] terminates with an error.
     */
    override fun shouldTerminate(agentProcess: AgentProcess): EarlyTermination? {
        if (budget == Double.POSITIVE_INFINITY) return null
        val (unpriced, warnedInTree) = (agentProcess as? AbstractAgentProcess)?.unpricedAndWarnedInTree()
            ?: (agentProcess.unpricedModels() to emptySet())
        if (unpriced.isNotEmpty()) {
            if (stopOnUnpricedModel) {
                return EarlyTermination(
                    agentProcess, true,
                    "Cannot enforce monetary budget: no price for ${unpriced.joinToString()}", this,
                )
            }
            val warned = unpricedModelsWarnedFor(agentProcess, warnedInTree)
            unpriced.filter { warned.add(it) }.forEach {
                logger.warn(
                    "Process {}: no price for model '{}', so its calls count as \$0 against the default budget; " +
                        "set a pricing model, or an explicit budget cost to stop such runs", agentProcess.id, it,
                )
            }
            // Kept on the process itself, so a checkpoint saves it without looking up other processes.
            (agentProcess as? AbstractAgentProcess)?.unpricedModelTracker?.warnedModels?.addAll(warned)
        }
        val cost = agentProcess.totalCost()
        return if (cost >= budget) {
            EarlyTermination(
                agentProcess = agentProcess,
                error = true,
                reason = "Exceeded budget of $${"%.4f".format(budget)}: cost=$${"%.4f".format(cost)}",
                policy = this,
            )
        } else null
    }

    private companion object {
        val logger: Logger = LoggerFactory.getLogger(EarlyTerminationPolicy::class.java)

    }
}

/**
 * Enforces the process's own [ProcessOptions.budget], read at each check, so options copied with
 * another budget enforce that budget.
 */
internal data object ProcessBudgetEarlyTerminationPolicy : EarlyTerminationPolicy {
    override fun shouldTerminate(agentProcess: AgentProcess): EarlyTermination? =
        agentProcess.processOptions.budget.earlyTerminationPolicy().shouldTerminate(agentProcess)
}

// Models already logged, per top-level run, so a child's call is logged once by the child and parent checks.
private val warnedByRun = java.util.WeakHashMap<AgentProcess, MutableSet<String>>()

/**
 * Unpriced models already logged for [agentProcess]'s top-level run. Includes what the run's root and
 * [agentProcess]'s own subtree logged before a restore, read from processes the budget check already visits.
 */
private fun unpricedModelsWarnedFor(agentProcess: AgentProcess, warnedInTree: Set<String>): MutableSet<String> {
    val run = (agentProcess as? AbstractAgentProcess)?.topLevelProcess() ?: agentProcess
    val warned = synchronized(warnedByRun) {
        warnedByRun.getOrPut(run) { java.util.concurrent.ConcurrentHashMap.newKeySet() }
    }
    (run as? AbstractAgentProcess)?.let { warned.addAll(it.unpricedModelTracker.warnedModels) }
    warned.addAll(warnedInTree)
    return warned
}

private data class FirstOfEarlyTerminationPolicy(
    private val earlyTerminationPolicies: List<EarlyTerminationPolicy>,
) : EarlyTerminationPolicy {
    override fun shouldTerminate(agentProcess: AgentProcess): EarlyTermination? {
        for (earlyTerminationPolicy in earlyTerminationPolicies) {
            val termination = earlyTerminationPolicy.shouldTerminate(agentProcess)
            if (termination != null) {
                return termination
            }
        }
        return null
    }

}
