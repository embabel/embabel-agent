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
package com.embabel.agent.spi.support

import com.embabel.agent.api.tool.DelegatingTool
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.ToolCallContext
import com.embabel.agent.api.tool.agentic.DomainBoundTool
import com.embabel.agent.api.tool.hitl.ToolArgumentsCanonicalizer
import org.slf4j.LoggerFactory
import java.time.Duration
import java.util.concurrent.locks.ReentrantLock
import javax.annotation.concurrent.GuardedBy
import javax.annotation.concurrent.ThreadSafe
import kotlin.concurrent.withLock

/**
 * Remembers the tool calls made during one logical LLM call, so a retry of that call
 * does not run a tool again for a request it already answered.
 *
 * A retry restarts the tool loop from the original messages, so the model usually asks
 * for the same tools again. Each successful text result from an earlier attempt can be
 * reused once per attempt, matched by tool name and arguments. Calls made within the same
 * attempt run as usual.
 *
 * Not remembered, so they run again on retry:
 * - a call that threw or returned [Tool.Result.Error]
 * - a [Tool.Result.WithArtifact], since artifact sinks and tool chaining act on it
 * - a [DomainBoundTool], whose result depends on the bound instance, not only its arguments
 *
 * Guards the undecorated tool, so it sees exceptions before they are turned into text,
 * on whichever thread the tool runs.
 *
 * A new attempt waits for the tool calls of the previous attempt to return, for at most the
 * LLM call's timeout. A parallel tool loop reports a tool that exceeds its timeout to the model,
 * but the tool keeps running on its worker; waiting means its result is known before the retry
 * decides what to run again. If a call is still running when the wait ends, the retry goes
 * ahead and may run that call a second time.
 */
@ThreadSafe
internal class CompletedToolCalls {

    private val logger = LoggerFactory.getLogger(CompletedToolCalls::class.java)

    private val lock = ReentrantLock()

    private val noCallsRunning = lock.newCondition()

    @GuardedBy("lock")
    private val executed = mutableListOf<Pair<CallKey, Tool.Result>>()

    @GuardedBy("lock")
    private var reusable = mutableMapOf<CallKey, ArrayDeque<Tool.Result>>()

    @GuardedBy("lock")
    private var runningCalls = 0

    /**
     * Waits up to [maxWait] for the tool calls of the previous attempt to return, then makes
     * their results available to this attempt.
     *
     * @throws IllegalStateException if the thread is interrupted while waiting. The interrupt
     * flag is restored, and the exception is not retried.
     */
    fun startAttempt(maxWait: Duration) = lock.withLock {
        awaitRunningCalls(maxWait)
        reusable = executed
            .groupBy({ it.first }, { it.second })
            .mapValuesTo(mutableMapOf()) { ArrayDeque(it.value) }
    }

    @GuardedBy("lock")
    private fun awaitRunningCalls(maxWait: Duration) {
        if (runningCalls == 0) return
        logger.info("Waiting up to {} ms for {} tool call(s) from the previous attempt to finish", maxWait.toMillis(), runningCalls)
        var remaining = maxWait.toNanos()
        while (runningCalls > 0) {
            if (remaining <= 0) {
                logger.warn(
                    "{} tool call(s) from the previous attempt still running after {} ms; retrying without them",
                    runningCalls,
                    maxWait.toMillis(),
                )
                return
            }
            try {
                remaining = noCallsRunning.awaitNanos(remaining)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("Interrupted while waiting for tool calls of the previous attempt", e)
            }
        }
    }

    fun guard(tool: Tool): Tool = if (tool.unwrapAs<DomainBoundTool>() != null) tool else ReusingTool(tool)

    /** Takes a result to reuse, or registers the call as running if there is none. */
    private fun takeReusableOrStart(key: CallKey): Tool.Result? = lock.withLock {
        reusable[key]?.removeFirstOrNull() ?: run {
            runningCalls++
            null
        }
    }

    private fun finish(key: CallKey, result: Tool.Result?) = lock.withLock {
        if (result is Tool.Result.Text) executed += key to result
        if (--runningCalls == 0) noCallsRunning.signalAll()
    }

    private inner class ReusingTool(
        override val delegate: Tool,
    ) : DelegatingTool {

        override val definition: Tool.Definition = delegate.definition
        override val metadata: Tool.Metadata = delegate.metadata

        override fun call(input: String, context: ToolCallContext): Tool.Result {
            val key = CallKey(definition.name, ToolArgumentsCanonicalizer.canonicalize(input))
            takeReusableOrStart(key)?.let {
                logger.info("Reusing result of tool {} from an earlier attempt instead of running it again", definition.name)
                return it
            }
            var result: Tool.Result? = null
            try {
                result = delegate.call(input, context)
                return result
            } finally {
                finish(key, result)
            }
        }
    }

    private data class CallKey(val toolName: String, val arguments: String)
}
