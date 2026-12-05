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
@file:OptIn(InternalObservabilityApi::class)

package com.embabel.agent.core.support

import com.embabel.agent.api.common.TerminationScope
import com.embabel.agent.api.common.TerminationSignal
import com.embabel.agent.api.event.observation.InternalObservabilityApi
import com.embabel.agent.api.termination.TerminationSignalPolicy
import com.embabel.agent.api.tool.TerminateActionException
import com.embabel.agent.api.tool.TerminateAgentException
import com.embabel.agent.api.common.PlatformServices
import com.embabel.agent.api.common.StuckHandlingResultCode
import com.embabel.agent.api.common.ToolsStats
import com.embabel.agent.api.event.*
import com.embabel.agent.api.event.observation.ActionObservationContext
import com.embabel.agent.api.event.observation.AgentObservationContext
import com.embabel.agent.core.*
import com.embabel.agent.core.AgentProcess.Companion.withCurrent
import com.embabel.agent.spi.DelayedActionExecutionSchedule
import com.embabel.agent.spi.ProntoActionExecutionSchedule
import com.embabel.agent.spi.ScheduledActionExecutionSchedule
import com.embabel.agent.spi.support.AgenticEventListenerToolsStats
import com.embabel.common.ai.model.EmbeddingServiceMetadata
import com.embabel.common.ai.model.LlmMetadata
import com.embabel.plan.WorldState
import com.embabel.plan.common.condition.WorldStateDeterminer
import com.fasterxml.jackson.annotation.JsonIgnore
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * Abstract implementation of AgentProcess that provides common functionality
 */
abstract class AbstractAgentProcess(
    override val id: String,
    override val parentId: String?,
    override val agent: Agent,
    override val processOptions: ProcessOptions,
    override val blackboard: Blackboard,
    @get:JsonIgnore
    protected val platformServices: PlatformServices,
    override val timestamp: Instant = Instant.now(),
) : AgentProcess, Blackboard by blackboard {

    protected val logger: Logger = LoggerFactory.getLogger(javaClass)

    private var _lastWorldState: WorldState? = null

    protected var _goal: com.embabel.plan.Goal? = null

    private val _history: MutableList<ActionInvocation> = CopyOnWriteArrayList()

    private val _status = AtomicReference(AgentProcessStatusCode.NOT_STARTED)

    private var _failureInfo: Any? = null

    override val failureInfo: Any?
        get() = _failureInfo

    private val _terminationRequest = AtomicReference<TerminationSignal?>(null)

    internal val terminationRequest: TerminationSignal?
        get() = _terminationRequest.get()

    private fun setTerminationRequest(signal: TerminationSignal) {
        _terminationRequest.set(signal)
    }

    /**
     * Atomically clear the slot only if its current value is exactly [expected].
     * Returns true if the caller successfully consumed the observed signal.
     * Returns false if the slot was mutated concurrently — the newer value
     * is preserved and will be visible to the next consumer.
     */
    internal fun compareAndResetTerminationRequest(expected: TerminationSignal): Boolean =
        _terminationRequest.compareAndSet(expected, null)

    override fun terminateAgent(reason: String) {
        // Cascade to children first
        val children = platformServices.agentProcessRepository.findByParentId(id)
        children.forEach { child ->
            logger.debug("Terminating child process {} of {}", child.id, id)
            child.terminateAgent(reason)
        }

        // Exhaustive when - compile error if new status added
        @Suppress(names=["UNUSED_VARIABLE"])
        val _forceExhaustive = when (status) {
            AgentProcessStatusCode.RUNNING,
            AgentProcessStatusCode.NOT_STARTED -> {
                // Will reach checkpoint - set signal for deferred termination
                setTerminationRequest(TerminationSignal(TerminationScope.AGENT, reason))
            }
            AgentProcessStatusCode.COMPLETED,
            AgentProcessStatusCode.KILLED,
            AgentProcessStatusCode.FAILED,
            AgentProcessStatusCode.TERMINATED -> {
                // Already in terminal state - ignore
                logger.info("Process {} already {}, ignoring terminate request", id, status)
            }
            AgentProcessStatusCode.STUCK,
            AgentProcessStatusCode.WAITING,
            AgentProcessStatusCode.PAUSED -> {
                // No guaranteed next tick - set status immediately
                logger.info("Terminating process {} (was {}): {}", id, status, reason)
                val previousStatus = setAndReturnPrevStatus(AgentProcessStatusCode.TERMINATED)
                // Custom repositories need not inherit the base repository's ephemeral guard.
                if (!processOptions.ephemeral) {
                    platformServices.agentProcessRepository.update(this)
                }
                if (previousStatus != AgentProcessStatusCode.TERMINATED) {
                    processContext.onProcessEvent(AgentProcessTerminatedEvent(this))
                }
                Unit
            }
        }
    }

    override fun terminateAction(reason: String) {
        setTerminationRequest(TerminationSignal(TerminationScope.ACTION, reason))
    }

    override val lastWorldState: WorldState?
        get() = _lastWorldState

    private val agenticEventListenerToolsStats = AgenticEventListenerToolsStats()

    override val goal: com.embabel.plan.Goal? get() = _goal

    override val processContext = ProcessContext(
        platformServices = platformServices.withEventListener(
            agenticEventListenerToolsStats,
        ),
        agentProcess = this,
        processOptions = processOptions,
        outputChannel = platformServices.outputChannel + processOptions.outputChannel,
    )

    /**
     * Get the WorldStateDeterminer for this process
     */
    protected abstract val worldStateDeterminer: WorldStateDeterminer

    private val _llmInvocations: MutableList<LlmInvocation> = CopyOnWriteArrayList()

    override val llmInvocations: List<LlmInvocation>
        get() = _llmInvocations.toList()

    override fun recordLlmInvocation(llmInvocation: LlmInvocation) {
        _llmInvocations.add(llmInvocation)
    }

    private val _embeddingInvocations: MutableList<EmbeddingInvocation> = CopyOnWriteArrayList()

    override val embeddingInvocations: List<EmbeddingInvocation>
        get() = _embeddingInvocations.toList()

    override fun recordEmbeddingInvocation(invocation: EmbeddingInvocation) {
        _embeddingInvocations.add(invocation)
    }

    // --- Subtree aggregation (fix #368) ----------------------------------------
    //
    // When an AgentProcess spawns child processes, cost/usage/models reporting
    // must reflect the *entire* subtree, not just this process's own LLM calls.
    // Each override below follows the same pattern:
    //     result = <own contribution> + Σ child.<same method>()
    // The recursion walks the tree via `childProcesses()`, which resolves
    // direct children at call time through the AgentProcess repository.

    /**
     * Direct children of this process (non-recursive).
     * Resolved on every call — not cached — so children spawned later are picked up.
     */
    private fun childProcesses(): List<AgentProcess> =
        platformServices.agentProcessRepository.findByParentId(id)

    // Invocations are not saved in snapshots; these carry what the budget check and summaries need across a restore.
    @Volatile
    internal var restoredUnpricedLlmModels: Set<String> = emptySet()

    @Volatile
    internal var restoredUnpricedEmbeddingModels: Set<String> = emptySet()

    /** Unpriced LLM models this process itself called, including before a restore. Visits no other process. */
    internal fun ownUnpricedLlmModels(): Set<String> =
        llmInvocations.filter { !it.costKnown }.map { it.llmMetadata.name }.toSet() + restoredUnpricedLlmModels

    /** Unpriced embedding models this process itself called, including before a restore. Visits no other process. */
    internal fun ownUnpricedEmbeddingModels(): Set<String> =
        embeddingInvocations.filter { !it.costKnown }.map { it.embeddingMetadata.name }.toSet() +
            restoredUnpricedEmbeddingModels

    /** Unpriced models already logged for this process's run, as this process knows them; saved in snapshots. */
    internal val warnedUnpricedModels: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Models this process itself called without a price, including before a restore. Visits no other process. */
    internal fun ownUnpricedModels(): Set<String> =
        ownUnpricedLlmModels() + ownUnpricedEmbeddingModels()

    /**
     * Unpriced models in this process's tree, and the models its processes already warned about, from one walk
     * that reads each process's children once.
     */
    internal fun unpricedAndWarnedInTree(): Pair<Set<String>, Set<String>> {
        val unpriced = ownUnpricedModels().toMutableSet()
        val warned = warnedUnpricedModels.toMutableSet()
        childProcesses().forEach { child ->
            if (child is AbstractAgentProcess) {
                val (childUnpriced, childWarned) = child.unpricedAndWarnedInTree()
                unpriced += childUnpriced
                warned += childWarned
            } else {
                unpriced += child.unpricedModels()
            }
        }
        return unpriced to warned
    }

    override fun unpricedModels(): Set<String> = unpricedAndWarnedInTree().first

    override fun anyCostEstimated(): Boolean =
        super.anyCostEstimated() || childProcesses().any { it.anyCostEstimated() }

    override fun unpricedLlmModels(): Set<String> =
        ownUnpricedLlmModels() + childProcesses().flatMap { it.unpricedLlmModels() }

    override fun unpricedEmbeddingModels(): Set<String> =
        ownUnpricedEmbeddingModels() + childProcesses().flatMap { it.unpricedEmbeddingModels() }

    /** The root of this process's tree: the run whose budget checks share warnings. */
    internal fun topLevelProcess(): AgentProcess {
        var process: AgentProcess = this
        repeat(MAX_PROCESS_DEPTH) {
            val parentId = process.parentId ?: return process
            process = platformServices.agentProcessRepository.findById(parentId) ?: return process
        }
        return process
    }

    /** LLM cost = own LLM cost + sum of each child's LLM cost (recursive). */
    override fun cost(): Double =
        ownCost() + childProcesses().sumOf { it.cost() }

    /**
     * LLM token usage aggregated across the whole subtree.
     * Nulls from children with no invocations are coerced to 0.
     */
    override fun usage(): Usage =
        childProcesses().fold(ownUsage()) { total, child -> total + child.usage() }

    /**
     * Distinct LLMs used anywhere in the subtree, sorted by name.
     * `distinctBy { it.name }` removes duplicates when the same model is used
     * at multiple levels.
     */
    override fun modelsUsed(): List<LlmMetadata> =
        (ownModelsUsed() + childProcesses().flatMap { it.modelsUsed() })
            .distinctBy { it.name }.sortedBy { it.name }

    /** Embedding cost = own + sum of each child's embedding cost (recursive). */
    override fun embeddingCost(): Double =
        embeddingInvocations.sumOf { it.cost() } + childProcesses().sumOf { it.embeddingCost() }

    /** Embedding usage aggregated across the whole subtree. */
    override fun embeddingUsage(): Usage {
        val ownPrompt = embeddingInvocations.sumOf { it.usage.promptTokens ?: 0 }
        val children = childProcesses()
        return Usage(
            ownPrompt + children.sumOf { it.embeddingUsage().promptTokens ?: 0 },
            null,
            null,
        )
    }

    /** Distinct embedding services used anywhere in the subtree, sorted by name. */
    override fun embeddingModelsUsed(): List<EmbeddingServiceMetadata> =
        (embeddingInvocations.map { it.embeddingMetadata } +
                childProcesses().flatMap { it.embeddingModelsUsed() })
            .distinctBy { it.name }.sortedBy { it.name }

    /** Total LLM call count across the whole subtree. */
    override fun llmInvocationCount(): Int =
        llmInvocations.size + childProcesses().sumOf { it.llmInvocationCount() }

    /** Total embedding call count across the whole subtree. */
    override fun embeddingInvocationCount(): Int =
        embeddingInvocations.size + childProcesses().sumOf { it.embeddingInvocationCount() }

    override val status: AgentProcessStatusCode
        get() = _status.get()

    override val history: List<ActionInvocation>
        get() = _history.toList()

    @InternalAgentStateApi
    internal fun replaceRuntimeState(
        status: AgentProcessStatusCode,
        history: List<ActionInvocation>,
    ) {
        _status.set(status)
        _history.clear()
        _history.addAll(history)
    }

    override val toolsStats: ToolsStats
        get() = agenticEventListenerToolsStats

    protected fun setStatus(status: AgentProcessStatusCode) {
        _status.set(status)
    }

    /** Atomically replace the status and return the value observed before the change. */
    protected fun setAndReturnPrevStatus(status: AgentProcessStatusCode): AgentProcessStatusCode =
        _status.getAndSet(status)

    override fun kill(): ProcessKilledEvent? {
        // Kill child processes first (recursive)
        val children = platformServices.agentProcessRepository.findByParentId(id)
        children.forEach { child ->
            logger.debug("Killing child process {} of {}", child.id, id)
            // The caller publishes only the root's event: publish each live child's here.
            // A child that already finished has already reported its end.
            val wasFinished = child.finished
            val killEvent = child.kill()
            if (killEvent != null && !wasFinished) {
                child.processContext.onProcessEvent(killEvent)
            }
        }

        setStatus(AgentProcessStatusCode.KILLED)
        return ProcessKilledEvent(this)
    }

    override fun bind(
        key: String,
        value: Any,
    ): Bindable {
        blackboard[key] = value
        processContext.onProcessEvent(
            ObjectBoundEvent(
                agentProcess = this,
                name = key,
                value = value,
            )
        )
        return this
    }

    override fun plusAssign(pair: Pair<String, Any>) {
        bind(pair.first, pair.second)
    }

    // Override set to bind so that delegation works
    override operator fun set(
        key: String,
        value: Any,
    ) {
        bind(key, value)
    }

    override fun addObject(value: Any): Bindable {
        blackboard.addObject(value)
        processContext.onProcessEvent(
            ObjectAddedEvent(
                agentProcess = this,
                value = value,
            )
        )
        return this
    }

    override operator fun plusAssign(value: Any) {
        addObject(value)
    }

    private fun makeRunning(): Boolean {
        val currentStatus = _status.get()
        return when (currentStatus) {
            AgentProcessStatusCode.COMPLETED,
            AgentProcessStatusCode.KILLED, AgentProcessStatusCode.TERMINATED,
                -> {
                logger.warn("Process {} Cannot be made RUNNING as its status is {}", this.id, status)
                return false
            }

            else -> {
                _status.compareAndSet(currentStatus, AgentProcessStatusCode.RUNNING)
                true
            }
        }
    }

    override fun run(): AgentProcess {
        if (!makeRunning()) {
            return this
        }
        return platformServices.instrumentation.observe(
            { AgentObservationContext(this) },
        ) { executeTurn() }
    }

    /**
     * Execute one turn: plan and tick until the status leaves RUNNING, then emit the terminal
     * lifecycle event. Wrapped in the `embabel.agent` span by [run] when observability is configured.
     */
    private fun executeTurn(): AgentProcess {
        if (agent.goals.isEmpty() && processOptions.plannerType.needsGoals) {
            logger.error("🛑 Process {} has no goals", this.id)
            error("Agent ${agent.name} has no goals: ${agent.infoString(verbose = true)}")
        }

        tick()

        while (status == AgentProcessStatusCode.RUNNING) {
            val earlyTermination = identifyEarlyTermination()
            if (earlyTermination != null) {
                // Apply the same protection for custom repositories as in immediate termination.
                if (!processOptions.ephemeral) {
                    platformServices.agentProcessRepository.update(this)
                }
                processContext.onProcessEvent(AgentProcessTerminatedEvent(this))
                return this
            }
            tick()
        }
        when (status) {
            AgentProcessStatusCode.NOT_STARTED -> {
                logger.debug("Process {} is not started: {}", this.id, status)
            }

            AgentProcessStatusCode.RUNNING -> {
                logger.debug("Process {} is happily running: {}", this.id, status)
            }

            AgentProcessStatusCode.COMPLETED -> {
                processContext.onProcessEvent(AgentProcessCompletedEvent(this))
            }

            AgentProcessStatusCode.FAILED -> {
                processContext.onProcessEvent(AgentProcessFailedEvent(this))
            }

            AgentProcessStatusCode.TERMINATED, AgentProcessStatusCode.KILLED -> {
                // Event will have been raised at the point of termination
            }

            AgentProcessStatusCode.WAITING -> {
                processContext.onProcessEvent(AgentProcessWaitingEvent(this))
            }

            AgentProcessStatusCode.PAUSED -> {
                processContext.onProcessEvent(AgentProcessPausedEvent(this))
                handleStuck(agent)
            }

            AgentProcessStatusCode.STUCK -> {
                processContext.onProcessEvent(AgentProcessStuckEvent(this))
                handleStuck(agent)
            }
        }
        return this
    }

    /**
     * Should this process be terminated early?
     * Also clears any pending termination requests after processing.
     */
    protected fun identifyEarlyTermination(): EarlyTermination? {
        // Check for API-driven termination signal first
        val signalTermination = TerminationSignalPolicy.shouldTerminate(this)
        if (signalTermination != null) {
            val observed = terminationRequest
            if (observed != null) compareAndResetTerminationRequest(observed)
            logger.debug(
                "Process {} terminated by termination signal: {}",
                this.id,
                signalTermination.reason,
            )
            _failureInfo = signalTermination
            setStatus(AgentProcessStatusCode.TERMINATED)
            processContext.onProcessEvent(signalTermination)
            return signalTermination
        }

        // Clear any stale ACTION signal that wasn't consumed by tool loop
        // (e.g., set by a simple action without tool loop)
        val staleSignal = terminationRequest
        if (staleSignal != null && staleSignal.scope == TerminationScope.ACTION) {
            if (compareAndResetTerminationRequest(staleSignal)) {
                logger.debug("Clearing stale ACTION termination signal: {}", staleSignal.reason)
            }
        }

        // Check configured early termination policies
        val earlyTermination = processOptions.processControl.earlyTerminationPolicy.shouldTerminate(this)
        if (earlyTermination != null) {
            logger.debug(
                "Process {} terminated by {} because {}",
                this.id,
                earlyTermination.policy,
                earlyTermination.reason,
            )
            _failureInfo = earlyTermination
            setStatus(AgentProcessStatusCode.TERMINATED)
            processContext.onProcessEvent(earlyTermination)
            return earlyTermination
        }
        return null
    }

    /**
     * Try to resolve a stuck process using StuckHandler if provided
     */
    protected fun handleStuck(agent: Agent) {
        val stuckHandler = agent.stuckHandler
        if (stuckHandler == null) {
            if (processOptions.plannerType.needsGoals) {
                logger.warn(
                    "Process {} is stuck with no StuckHandler. This may or may not be an error. History ({}):\n\t{}",
                    this.id,
                    history.size,
                    history.joinToString("\n\t") { it.actionName },
                )
            } else {
                // This is not an error. It's a common state for chatbots, for example.
                logger.debug("Process {} is paused, with no available actions", this.id)
            }
            return
        }
        val result = stuckHandler.handleStuck(this)
        processContext.onProcessEvent(result)
        when (result.code) {
            StuckHandlingResultCode.REPLAN -> {
                if (finished) {
                    logger.info("Process {} is {} during stuck handling, will not replan", this.id, status)
                    return
                }
                logger.info("Process {} unstuck and will replan: {}", this.id, result.message)
                setStatus(AgentProcessStatusCode.RUNNING)
                run()
            }

            StuckHandlingResultCode.NO_RESOLUTION -> {
                logger.warn("Process {} stuck: {}", this.id, result.message)
                setStatus(AgentProcessStatusCode.STUCK)
            }
        }
    }

    override fun tick(): AgentProcess {
        if (!makeRunning()) {
            return this
        }

        val worldState = worldStateDeterminer.determineWorldState()
        _lastWorldState = worldState
        processContext.onProcessEvent(
            AgentProcessReadyToPlanEvent(
                agentProcess = this,
                worldState = worldState,
            )
        )
        logger.debug(
            "Process {} tick (about to plan): {}, blackboard={}",
            id,
            worldState,
            blackboard.infoString(verbose = false),
        )

        // Let subclasses handle the planning and execution
        val previousStatus = status
        return formulateAndExecutePlan(worldState)
            .apply {
                platformServices.agentProcessRepository.update(this)
                // Publish after persistence, and only when this tick changed the process to TERMINATED.
                // This guard does not suppress the separate EarlyTermination event.
                if (previousStatus != AgentProcessStatusCode.TERMINATED &&
                    status == AgentProcessStatusCode.TERMINATED
                ) {
                    processContext.onProcessEvent(AgentProcessTerminatedEvent(this))
                }
            }
    }


    /**
     * Execute the plan based on the current world state
     * @param worldState The current world state
     */
    protected abstract fun formulateAndExecutePlan(
        worldState: WorldState,
    ): AgentProcess

    /**
     * Execute the given action, wrapping it in a Micrometer observation for tracing.
     * The status code is recorded on the [ActionObservationContext]; the observation
     * is skipped when no registry is active (see [Observations.observeOrSkip]).
     *
     * @param action the action to execute
     * @return the [ActionStatus] describing the outcome
     */
    protected fun executeAction(action: Action): ActionStatus {
        val observationContext = ActionObservationContext(this, action)
        return platformServices.instrumentation.observe(
            { observationContext },
        ) {
            val actionStatus = doExecuteAction(action)
            observationContext.statusCode = actionStatus.status
            actionStatus
        }
    }

    private fun doExecuteAction(action: Action): ActionStatus {
        val outputTypes: Map<String, DomainType> =
            action.outputs.associateBy({ it.name }, { agent.resolveType(it.type) })
        logger.debug(
            "⚙️ Process {} executing action {}: outputTypes={}",
            id,
            action.name,
            outputTypes,
        )

        val actionExecutionStartEvent = ActionExecutionStartEvent(
            agentProcess = this,
            action = action,
        )
        processContext.onProcessEvent(actionExecutionStartEvent)
        val actionExecutionSchedule = platformServices.operationScheduler.scheduleAction(actionExecutionStartEvent)
        when (actionExecutionSchedule) {
            is ProntoActionExecutionSchedule -> {
                // Do nothing
            }

            is DelayedActionExecutionSchedule -> {
                // Delay and move on
                logger.debug("Process {} delayed action {}: {}", id, action.name, actionExecutionSchedule)
                try {
                    Thread.sleep(actionExecutionSchedule.delay.toMillis())
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return ActionStatus(
                        runningTime = Duration.between(actionExecutionStartEvent.timestamp, Instant.now()),
                        status = ActionStatusCode.AGENT_TERMINATED,
                    )
                }
                logger.debug("Process {} delayed action {}: done", id, action.name)
            }

            is ScheduledActionExecutionSchedule -> {
                return ActionStatus(
                    Duration.between(actionExecutionStartEvent.timestamp, Instant.now()),
                    ActionStatusCode.PAUSED
                )
            }
        }

        // Capture blackboard state before execution to detect if it was cleared
        val blackboardObjectsBefore = blackboard.objects.toList()

        val timestamp = Instant.now()
        val actionStatus = try {
            withCurrent {
                val effectiveAction = action.withEffectiveQos(platformServices.actionQosProperties())
                effectiveAction.qos
                    .retryTemplate("Action-${action.name}")
                    .execute<ActionStatus, Throwable> { context ->
                        // Clear effect conditions on retry (not first attempt)
                        if (context.retryCount > 0) {
                            logger.debug(
                                "Retry attempt {} for action {}, clearing effect conditions",
                                context.retryCount,
                                action.name
                            )
                            action.effects.forEach { (condition, _) ->
                                blackboard.setCondition(condition, false)
                            }
                        }

                        effectiveAction.execute(
                            processContext = processContext,
                        )
                    }
            }
        } catch (e: TerminateActionException) {
            logger.info("Action {} terminated early: {}", action.name, e.reason)
            ActionStatus(Duration.between(timestamp, Instant.now()), ActionStatusCode.TERMINATED)
        } catch (e: TerminateAgentException) {
            logger.info("Action {} requested agent termination: {}", action.name, e.reason)
            ActionStatus(Duration.between(timestamp, Instant.now()), ActionStatusCode.AGENT_TERMINATED)
        }
        val runningTime = Duration.between(timestamp, Instant.now())
        _history += ActionInvocation(
            actionName = action.name,
            timestamp = timestamp,
            runningTime = runningTime,
        )

        // Set hasRun condition on blackboard after action execution.
        // This must be set for ALL actions (not just canRerun=false) because other
        // actions may depend on hasRun as a precondition (e.g., aggregate actions).
        // The canRerun flag controls whether hasRun=FALSE is a precondition, not
        // whether to track that the action ran.
        // Only set if the blackboard wasn't cleared during execution.
        // For state-clearing actions, the blackboard reset naturally prevents re-runs
        // since inputs are gone. Setting hasRun on the NEW state's blackboard would
        // incorrectly block actions that haven't run in the new state.
        val blackboardWasCleared = blackboard.objects.none { it in blackboardObjectsBefore }
        if (!blackboardWasCleared) {
            blackboard.setCondition(Rerun.hasRunCondition(action), true)
        }

        processContext.onProcessEvent(
            actionExecutionStartEvent.resultEvent(
                actionStatus = actionStatus,
            )
        )

        logger.debug("New world state: {}", worldStateDeterminer.determineWorldState())
        return actionStatus
    }

    /**
     * Convert action status to agent process status
     */
    protected fun actionStatusToAgentProcessStatus(actionStatus: ActionStatus): AgentProcessStatusCode {
        return when (actionStatus.status) {
            ActionStatusCode.SUCCEEDED -> {
                logger.debug("Process {} action {} is running", id, actionStatus.status)
                AgentProcessStatusCode.RUNNING
            }

            ActionStatusCode.FAILED -> {
                logger.debug("❌ Process {} action {} failed", id, actionStatus.status)
                AgentProcessStatusCode.FAILED
            }

            ActionStatusCode.WAITING -> {
                logger.debug("⏳ Process {} action {} waiting", id, actionStatus.status)
                AgentProcessStatusCode.WAITING
            }

            ActionStatusCode.PAUSED -> {
                logger.debug("⏳ Process {} action {} paused", id, actionStatus.status)
                AgentProcessStatusCode.PAUSED
            }

            ActionStatusCode.TERMINATED -> {
                logger.debug("Process {} action terminated early, continuing", id)
                AgentProcessStatusCode.RUNNING
            }

            ActionStatusCode.AGENT_TERMINATED -> {
                logger.debug("Process {} action requested agent termination", id)
                AgentProcessStatusCode.TERMINATED
            }
        }
    }

    private companion object {
        // Guards against a parent cycle in a corrupt repository.
        const val MAX_PROCESS_DEPTH = 1000
    }
}
