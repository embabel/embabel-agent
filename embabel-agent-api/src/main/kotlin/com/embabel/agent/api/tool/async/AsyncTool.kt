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
package com.embabel.agent.api.tool.async

import com.embabel.agent.api.common.Asyncer
import com.embabel.agent.api.tool.DelegatingTool
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.ToolCallContext
import com.embabel.agent.api.tool.hitl.ToolArgumentsCanonicalizer
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.AgentProcess.Companion.withCurrent
import com.embabel.common.ai.model.ModelSelectionContext
import com.embabel.common.ai.model.ModelSelectionContextHolder
import org.slf4j.LoggerFactory
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.annotation.concurrent.GuardedBy
import javax.annotation.concurrent.ThreadSafe

/**
 * Proof of concept for the "Async Tool Decorator" in embabel-agent#2346 (the simplified model with a callback).
 *
 * 1. The LLM calls the tool.
 * 2. This decorator starts the delegate in the background with the [Asyncer]
 *    (the same infrastructure the parallel tool loop uses) and at once answers the LLM
 *    that the tool was invoked with its input, that the result is pending, and with a call id.
 * 3. The tool loop finishes without waiting, so the tool's run time does not count
 *    against the LLM timeout and cannot cause a retry.
 * 4. When the delegate finishes, [timeout] passes or [cancel] is called, [listener] gets an
 *    [AsyncToolCompletion]. The listener runs on the [Asyncer], with the agent process and the
 *    model selection context of the call. It does not run inside the tool call's observation,
 *    which ended with the pending reply.
 * 5. The application continues the conversation in a separate LLM call with the respond API,
 *    passing [AsyncToolCompletion.toUserMessage]; the call id links that message to step 2.
 *
 * Repeated calls: if the LLM calls the tool again while an earlier call is still running, the tool
 * does not start a second run. It returns the same call id as the first call.
 * - By default ([onePendingPerTool]), all calls from one agent process share one slot. You can choose
 *   to give each different input its own slot instead; inputs are compared as JSON, so key order and
 *   spacing don't matter.
 * - Calls from different agent processes never share a slot. Calls made outside any agent process
 *   share one slot.
 * - If the earlier call was cancelled or timed out but has not stopped yet, the new call gets an error.
 *   A timeout or cancel interrupts the tool; the tool must react to interrupts to really stop.
 * - With [failureCooldown], if the tool failed a moment ago in the same agent process, a new call gets
 *   an error telling the LLM not to retry, so it does not loop on a failing tool.
 *
 * Threads: pass the platform's [Asyncer] bean, so the background run follows the configured
 * threading model (see "Threading Model" in the reference guide); this class creates no executor.
 * If the asyncer runs tasks on the submitting thread (a shared executor with `CallerRunsPolicy`
 * under load), the call blocks until the delegate ends, as a plain tool call would; the timeout
 * still applies, because its timer starts before the task is submitted.
 *
 * Artifacts: to sink a [Tool.Result.WithArtifact] (blackboard, assets), put the sinking decorator
 * inside this one, `AsyncTool(ArtifactSinkingTool(slow, ...), ...)`, so it runs when the real result
 * exists; a decorator outside only sees the pending reply. The artifact is also on
 * [AsyncToolCompletion.artifact], with the context, agent process and real running time.
 *
 * Not covered in this POC: persistence of running calls across restarts, provider continuation
 * ids, tool events for the background run (events time only the pending reply; the completion
 * has the real running time), and control-flow exceptions thrown by the delegate (replan,
 * terminate), which are reported as errors because the calling tool loop has moved on.
 *
 * @param delegate the slow tool
 * @param asyncer runs the delegate and the listener off the tool loop thread; normally the platform's [Asyncer] bean
 * @param listener called with the result when the delegate finishes, times out or is cancelled
 * @param timeout bound on the background run, [DEFAULT_TIMEOUT] by default; null for none.
 *   When it passes the delegate is interrupted and the result is [AsyncToolResult.Timeout]
 * @param onePendingPerTool when true, a call while any call of this tool is pending in the same agent process joins it
 * @param failureCooldown when set, calls in the same agent process within this time after a failed run there are refused
 * @param callIdGenerator creates call ids; random UUIDs by default
 */
@ThreadSafe
class AsyncTool @JvmOverloads constructor(
    override val delegate: Tool,
    private val asyncer: Asyncer,
    private val listener: AsyncToolListener,
    private val timeout: Duration? = DEFAULT_TIMEOUT,
    private val onePendingPerTool: Boolean = true,
    private val failureCooldown: Duration? = DEFAULT_FAILURE_COOLDOWN,
    private val callIdGenerator: () -> String = { UUID.randomUUID().toString() },
) : DelegatingTool {

    private val logger = LoggerFactory.getLogger(javaClass)

    override val definition: Tool.Definition = Tool.Definition(
        name = delegate.definition.name,
        description = delegate.definition.description +
            "\nThis tool runs in the background: it returns a callId at once and the result arrives in a later message.",
        inputSchema = delegate.definition.inputSchema,
        metadata = delegate.definition.metadata,
    )

    /**
     * The delegate's metadata, but never `returnDirect`: the tool loop must not hand the pending reply
     * to the user as the answer. The real result arrives later through the listener.
     */
    override val metadata: Tool.Metadata =
        Tool.Metadata.create(returnDirect = false, providerMetadata = delegate.metadata.providerMetadata)

    @ThreadSafe
    private class Running(
        val callId: String,
        val input: String,
        val context: ToolCallContext,
        val agentProcess: AgentProcess?,
        val modelSelectionContext: ModelSelectionContext,
        val completion: CompletableFuture<AsyncToolCompletion> = CompletableFuture(),
        /** First of the delegate's result, the timeout and a cancel. */
        val outcome: CompletableFuture<AsyncToolResult> = CompletableFuture(),
        /** Completes true once the asyncer accepted the task, false if it refused it. */
        val scheduled: CompletableFuture<Boolean> = CompletableFuture(),
    ) {
        val startedAt: Instant = Instant.now()

        /** Set when the wait ended (timeout or cancel) before the delegate did; never reset. Written under `this`. */
        @Volatile
        @GuardedBy("this")
        var stopped: Boolean = false
            private set

        /** Thread running the delegate, set only while the delegate runs. */
        @GuardedBy("this")
        private var worker: Thread? = null

        /** True once the delegate's end, the timeout or a cancel has claimed [outcome]. */
        @GuardedBy("this")
        private var finished = false

        /**
         * Claims the outcome for the delegate's own end ([stop] false) or for a timeout or cancel
         * ([stop] true). Only the first claim wins; only the winner completes [outcome].
         * A winning stop marks the call stopped and interrupts the delegate if it is running.
         */
        fun claim(stop: Boolean): Boolean = synchronized(this) {
            if (finished) return false
            finished = true
            if (stop) {
                stopped = true
                worker?.interrupt()
            }
            true
        }

        /** True once the delegate started on a worker (or on the caller's thread). */
        @GuardedBy("this")
        private var started = false

        /** True once the asyncer accepted the task. */
        @GuardedBy("this")
        private var accepted = false

        /** The timeout passed before the task was accepted or started; it applies once one of them happens. */
        @GuardedBy("this")
        private var timeoutDue = false

        /** The asyncer refused the task: claim the outcome so a pending timeout does nothing. */
        fun abandon() = synchronized(this) { finished = true }

        /**
         * The timer fired. True if the run should stop now. Before the task was accepted or started,
         * the timeout is only noted: a start the asyncer then refuses must not report a timeout.
         */
        fun timeoutFired(): Boolean = synchronized(this) {
            if (started || accepted) return true
            timeoutDue = true
            false
        }

        /** The asyncer accepted the task. True if a noted timeout should stop it now. */
        fun markAccepted(): Boolean = synchronized(this) {
            accepted = true
            timeoutDue && !started
        }

        /** Runs [block] as the delegate; [onDueTimeout] stops the call if the timeout passed before it started. */
        fun <T> runOnWorker(onDueTimeout: () -> Unit, block: () -> T): T {
            val due = synchronized(this) {
                // Stopped while queued on the asyncer: the error was already delivered, so do not run
                if (finished) throw CancellationException("stopped before it started")
                if (!timeoutDue) {
                    worker = Thread.currentThread()
                    started = true
                }
                timeoutDue
            }
            if (due) {
                onDueTimeout()
                throw CancellationException("timed out before it started")
            }
            try {
                return block()
            } finally {
                synchronized(this) { worker = null }
                // An interrupt that arrived as the delegate returned must not leak to the pooled thread's next task
                Thread.interrupted()
            }
        }
    }

    /**
     * How a background run ended, modelled like the parallel tool loop's results.
     * The listener gets it as [AsyncToolCompletion.result].
     */
    sealed class AsyncToolResult {

        /** The tool returned a result. [artifact] is set when it returned a [Tool.Result.WithArtifact]. */
        data class Success @JvmOverloads constructor(
            val content: String,
            val artifact: Any? = null,
        ) : AsyncToolResult()

        /** The tool returned an error, or threw [cause]. */
        data class Error @JvmOverloads constructor(
            val message: String,
            val cause: Throwable? = null,
        ) : AsyncToolResult()

        /** The tool ran longer than [after] and was interrupted. */
        data class Timeout(val after: Duration) : AsyncToolResult()

        /** [AsyncTool.cancel] stopped the run. */
        data object Cancelled : AsyncToolResult()
    }

    /** A failed run, kept for [failureCooldown]. */
    private class RecentFailure(val at: Instant, val callId: String, val message: String)

    /** Calls whose delegate has not ended yet, by slot key, so a repeated call joins the running one. */
    private val runningBySlot = ConcurrentHashMap<String, Running>()

    /** Calls whose completion has not been delivered yet, keyed by call id. */
    private val runningById = ConcurrentHashMap<String, Running>()

    /** Last failed run per agent process scope, for [failureCooldown]. */
    private val lastFailureByScope = ConcurrentHashMap<String, RecentFailure>()

    /**
     * Starts the tool in the background, or joins a call of it that is still running.
     *
     * Calls are scoped to the agent process current on the calling thread.
     * Calls outside any agent process share one scope.
     *
     * Rules, in order:
     * - With [failureCooldown] set, a call within that time after a failed run
     *   (an error or a timeout, not a cancel) in the same scope is refused.
     * - With [onePendingPerTool] (the default), a call joins any pending call of
     *   this tool in the same scope. Otherwise it joins only a call with the same
     *   input, compared after canonicalization.
     * - A joined call gets the same call id and starts no new run. If the asyncer
     *   refuses the start it joined, it gets an error instead.
     * - While a cancelled or timed-out run has not ended yet, a repeat is refused.
     *
     * The input, tool context, agent process and model selection context are kept
     * for the background run and the listener. If the asyncer runs the task on the
     * calling thread, this call blocks until the tool ends; the timeout still applies.
     *
     * @param input arguments from the LLM, normally JSON; other text is accepted as is
     * @param context context supplied by the tool loop
     * @return a pending reply with the call id, or an error if the call is refused
     *   or the asyncer cannot start it
     * @see running
     * @see cancel
     */
    override fun call(input: String, context: ToolCallContext): Tool.Result {
        val agentProcess = AgentProcess.get()
        val scope = scopeOf(agentProcess)
        recentFailure(scope)?.let { failure ->
            logger.info("Tool '{}' failed {} ago (callId {}); refusing to run it again", definition.name,
                Duration.between(failure.at, Instant.now()), failure.callId)
            return Tool.Result.error(
                "Tool '${definition.name}' FAILED moments ago (callId ${failure.callId}): ${failure.message}. " +
                    "It was not run again. Tell the user it failed; do not call it again for this request.",
            )
        }
        var started: Running? = null
        val slot = scope + SCOPE_SEPARATOR + if (onePendingPerTool) ONE_SLOT else canonicalKey(input)
        // One slot per scope (the agent process): with onePendingPerTool every call in the scope
        // uses the same slot, otherwise each canonical input gets its own. computeIfAbsent creates
        // and registers the call atomically, so of two racing calls exactly one starts the tool
        // and the other joins it.
        val running = runningBySlot.computeIfAbsent(slot) {
            Running(callIdGenerator(), input, context, agentProcess, ModelSelectionContextHolder.get()).also {
                runningById[it.callId] = it
                started = it
            }
        }
        if (running !== started) {
            // Do not promise a result for a call whose start the asyncer is about to refuse.
            // With a normal executor this returns at once; if the executor runs tasks on the
            // caller's thread, the joiner waits for that run, as a plain tool call would.
            if (!running.scheduled.join()) {
                return Tool.Result.error("Could not start tool '${definition.name}': the earlier call was refused")
            }
            if (running.stopped) {
                logger.warn("Tool '{}' was stopped but has not ended yet, callId {}", definition.name, running.callId)
                return Tool.Result.error(
                    "Tool '${definition.name}' is still running from an earlier call (callId ${running.callId}) " +
                        "that timed out or was cancelled. It was not started again.",
                )
            }
            logger.debug("Tool '{}' already pending, callId {}", definition.name, running.callId)
            return Tool.Result.text(pendingMessage(running.input, running.callId, alreadyRunning = true))
        }
        try {
            start(slot, running)
        } catch (e: Exception) {
            // The asyncer refused the task: nothing runs, so tell the LLM now
            running.abandon()
            running.scheduled.complete(false)
            runningBySlot.remove(slot, running)
            runningById.remove(running.callId, running)
            running.completion.completeExceptionally(e)
            return Tool.Result.error("Could not start tool '${definition.name}': ${e.message}", e)
        }
        return Tool.Result.text(pendingMessage(input, running.callId, alreadyRunning = false))
    }

    /**
     * The completion of a call not yet delivered to the listener, or null if [callId] is unknown or done.
     * Lets the application wait for a result instead of using the listener.
     */
    fun running(callId: String): CompletableFuture<AsyncToolCompletion>? =
        runningById[callId]?.completion

    /** Number of calls whose tool is still running, including ones stopped but not yet ended. */
    fun runningCount(): Int = runningBySlot.size

    /**
     * Stops the call with this call id: interrupts the delegate and completes the call
     * with [AsyncToolResult.Cancelled], which the listener receives as usual. A cancel does not start [failureCooldown].
     * @return false if no call with this id is pending
     */
    fun cancel(callId: String): Boolean {
        val running = runningById[callId] ?: return false
        return stop(running, AsyncToolResult.Cancelled)
    }

    private fun start(slot: String, running: Running) {
        running.outcome.thenAccept { result -> deliver(running, result) }
        // The timer starts before the task is submitted: an executor that runs the task on the
        // caller's thread (CallerRunsPolicy under load) only returns from async() when the tool ends,
        // so a timer set after it would never bound that run. If it fires before the task was
        // accepted or started, the timeout waits for one of those, so a refused start reports no timeout.
        if (timeout != null) {
            // completeOnTimeout drops its timer task once the future completes, so a call that ends
            // early does not stay referenced by the timer for the rest of the timeout
            val timer = CompletableFuture<Unit>().completeOnTimeout(Unit, timeout.toMillis(), TimeUnit.MILLISECONDS)
            timer.thenRun { if (running.timeoutFired()) stop(running, AsyncToolResult.Timeout(timeout)) }
            running.outcome.whenComplete { _, _ -> timer.cancel(false) }
            running.scheduled.thenAccept { accepted -> if (!accepted) timer.cancel(false) }
        }
        val onDueTimeout = { if (timeout != null) stop(running, AsyncToolResult.Timeout(timeout)) }
        asyncer.async { running.runOnWorker(onDueTimeout) { delegate.call(running.input, running.context) } }
            .whenComplete { result, error ->
                // The tool really ended: a call after this point starts a new run
                runningBySlot.remove(slot, running)
                if (running.claim(stop = false)) running.outcome.complete(if (error == null) toAsyncResult(result) else errorResult(error))
            }
        if (running.markAccepted()) onDueTimeout()
        running.scheduled.complete(true)
    }

    /** Ends the wait with [result] if the delegate has not ended, and interrupts the delegate. */
    private fun stop(running: Running, result: AsyncToolResult): Boolean {
        if (!running.claim(stop = true)) return false
        running.outcome.complete(result)
        return true
    }

    /**
     * Hands the completion to the listener on the asyncer, never on the timer thread. The listener gets
     * the call's agent process and model selection context explicitly, because after a timeout this
     * runs on the timer thread, which carries neither.
     */
    private fun deliver(running: Running, result: AsyncToolResult) {
        val completion = AsyncToolCompletion(
            callId = running.callId,
            toolName = definition.name,
            input = running.input,
            result = result,
            runningTime = Duration.between(running.startedAt, Instant.now()),
            context = running.context,
            agentProcess = running.agentProcess,
        )
        val failureMessage = completion.errorMessage
        if (failureCooldown != null && failureMessage != null && result !is AsyncToolResult.Cancelled) {
            val now = Instant.now()
            // Drop expired entries so processes that never call again do not pile up
            lastFailureByScope.values.removeIf { Duration.between(it.at, now) >= failureCooldown }
            lastFailureByScope[scopeOf(running.agentProcess)] = RecentFailure(now, running.callId, failureMessage)
        }
        val notify = {
            ModelSelectionContextHolder.with(running.modelSelectionContext) {
                withProcess(running.agentProcess) {
                    try {
                        listener.onComplete(completion)
                    } catch (e: Exception) {
                        logger.warn("Listener failed for tool '{}' callId {}", definition.name, running.callId, e)
                    } finally {
                        // Removed before the future completes, so once it is done running(callId) is null
                        runningById.remove(running.callId, running)
                        running.completion.complete(completion)
                    }
                }
            }
        }
        try {
            asyncer.async(notify)
        } catch (e: Exception) {
            logger.warn("Asyncer refused the listener for tool '{}'; running it inline", definition.name, e)
            notify()
        }
    }

    private fun recentFailure(scope: String): RecentFailure? {
        val cooldown = failureCooldown ?: return null
        val failure = lastFailureByScope[scope] ?: return null
        return failure.takeIf { Duration.between(it.at, Instant.now()) < cooldown }
    }

    private fun <T> withProcess(agentProcess: AgentProcess?, block: () -> T): T =
        agentProcess?.withCurrent(block) ?: block()

    /** Guards are kept per agent process; calls outside any process share [NO_PROCESS_SCOPE]. */
    private fun scopeOf(agentProcess: AgentProcess?): String = agentProcess?.id ?: NO_PROCESS_SCOPE

    /**
     * Same arguments in another key order, spacing, explicit nulls or `1` vs `1.0` give the same key,
     * so they join the running call. Input that is not JSON is trimmed.
     */
    private fun canonicalKey(input: String): String = ToolArgumentsCanonicalizer.canonicalize(input)

    private fun toAsyncResult(result: Tool.Result): AsyncToolResult = when (result) {
        is Tool.Result.Text -> AsyncToolResult.Success(result.content)
        is Tool.Result.WithArtifact -> AsyncToolResult.Success(result.content, result.artifact)
        is Tool.Result.Error -> AsyncToolResult.Error(result.message, result.cause)
    }

    private fun errorResult(error: Throwable): AsyncToolResult {
        val cause = if (error is CompletionException && error.cause != null) error.cause!! else error
        return AsyncToolResult.Error("Tool '${definition.name}' failed: ${cause.message}", cause)
    }

    private fun pendingMessage(input: String, callId: String, alreadyRunning: Boolean): String {
        val note = if (alreadyRunning) {
            "A call of this tool is already running with the input shown; this call joined it and did not start a new run."
        } else {
            "The tool was invoked and is running."
        }
        val reply = objectMapper.createObjectNode()
        reply.put("status", "pending")
        reply.put("tool", definition.name)
        // readTree gives a missing node, not an error, for blank input
        val parsedInput = runCatching { objectMapper.readTree(input) }.getOrNull()
        if (parsedInput != null && !parsedInput.isMissingNode) reply.set("input", parsedInput) else reply.put("input", input)
        reply.put("callId", callId)
        reply.put(
            "message",
            "$note Its result will arrive in a later message with this callId. " +
                "Do not call the tool again for this request; tell the user the result is on its way.",
        )
        return objectMapper.writeValueAsString(reply)
    }

    companion object {

        /** Default bound on a background run, so a tool that hangs does not stay running forever. */
        @JvmField
        val DEFAULT_TIMEOUT: Duration = Duration.ofMinutes(5)

        /** Default time after a failed run during which the tool is not run again. */
        @JvmField
        val DEFAULT_FAILURE_COOLDOWN: Duration = Duration.ofSeconds(30)

        private const val ONE_SLOT = "*"

        private const val NO_PROCESS_SCOPE = ""

        private const val SCOPE_SEPARATOR = "\u0000"

        private val objectMapper = jacksonObjectMapper()
    }
}
