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
package com.embabel.agent.spi.loop.support

import com.embabel.agent.api.common.Asyncer
import com.embabel.agent.api.tool.TerminateActionException
import com.embabel.agent.api.tool.TerminateAgentException
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.ToolCallContext
import com.embabel.agent.api.tool.ToolControlFlowSignal
import com.embabel.agent.api.tool.callback.ToolCallInspector
import com.embabel.agent.api.tool.callback.ToolLoopInspector
import com.embabel.agent.api.tool.callback.ToolLoopTransformer
import com.embabel.agent.api.tool.config.ToolLoopConfiguration.ParallelModeProperties
import com.embabel.agent.core.BlackboardUpdater
import com.embabel.agent.core.ReplanRequestedException
import com.embabel.agent.spi.loop.AutoCorrectionPolicy
import com.embabel.agent.spi.loop.EmptyResponsePolicy
import com.embabel.agent.spi.loop.ExitOnEmptyPolicy
import com.embabel.agent.spi.loop.LlmMessageSender
import com.embabel.agent.spi.loop.ToolInjectionStrategy
import com.embabel.agent.spi.loop.ToolNotFoundAction
import com.embabel.agent.spi.loop.ToolNotFoundException
import com.embabel.agent.spi.loop.ToolNotFoundPolicy
import com.embabel.chat.ToolCall
import tools.jackson.databind.ObjectMapper
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.annotation.concurrent.ThreadSafe
import org.slf4j.LoggerFactory

/**
 * [com.embabel.agent.spi.loop.ToolLoop] implementation that executes
 * multiple tool calls from a single LLM response in parallel.
 *
 * Reduces latency for I/O-bound tool operations by running independent tools concurrently.
 *
 * Key behaviors:
 * - Tool names are resolved on the calling thread, in call order, before any tool runs.
 *   The [ToolNotFoundPolicy] is called there once per unknown call, and [ToolNotFoundPolicy.onToolFound]
 *   once per known call, as in [DefaultToolLoop]. If the policy throws, no tool in the batch runs
 * - Parallel execution with collect-then-add pattern for thread-safe history
 * - First-wins strategy for [ReplanRequestedException] - stops loop on first replan request
 * - Injection strategy applied once after all tools complete, using the last successful
 *   tool's context. If all tools fail or timeout, injection strategy is not invoked
 *   and no tools are added or removed for that iteration
 * - Per-tool and batch timeouts from [ParallelModeProperties]
 *
 * @param llmMessageSender Framework-agnostic interface for making single LLM calls
 * @param objectMapper ObjectMapper for deserializing tool results
 * @param injectionStrategy Strategy for dynamically injecting tools
 * @param maxIterations Maximum number of tool loop iterations
 * @param toolDecorator Optional decorator applied to injected tools
 * @param asyncer Asyncer for parallel tool execution with context propagation
 * @param parallelConfig Configuration for parallel mode (timeouts, etc.)
 */
@ThreadSafe
internal class ParallelToolLoop(
    llmMessageSender: LlmMessageSender,
    objectMapper: ObjectMapper,
    injectionStrategy: ToolInjectionStrategy,
    maxIterations: Int,
    toolDecorator: ((Tool) -> Tool)?,
    toolLoopInspectors: List<ToolLoopInspector> = emptyList(),
    toolLoopTransformers: List<ToolLoopTransformer> = emptyList(),
    toolCallInspectors: List<ToolCallInspector> = emptyList(),
    private val asyncer: Asyncer,
    private val parallelConfig: ParallelModeProperties,
    toolCallContext: ToolCallContext = ToolCallContext.EMPTY,
    toolNotFoundPolicy: ToolNotFoundPolicy = AutoCorrectionPolicy(),
    emptyResponsePolicy: EmptyResponsePolicy = ExitOnEmptyPolicy,
) : DefaultToolLoop(
    llmMessageSender = llmMessageSender,
    objectMapper = objectMapper,
    injectionStrategy = injectionStrategy,
    maxIterations = maxIterations,
    toolDecorator = toolDecorator,
    toolLoopInspectors = toolLoopInspectors,
    toolLoopTransformers = toolLoopTransformers,
    toolCallInspectors = toolCallInspectors,
    toolCallContext = toolCallContext,
    toolNotFoundPolicy = toolNotFoundPolicy,
    emptyResponsePolicy = emptyResponsePolicy,
) {

    private val logger = LoggerFactory.getLogger(javaClass)

    /**
     * Executes tool calls in parallel using the configured executor.
     *
     * @param toolCalls the tool calls to process
     * @param state the current loop state
     * @return true if loop should continue, false if replan was requested
     */
    override fun processToolCalls(
        toolCalls: List<ToolCall>,
        state: LoopState,
    ): Boolean {
        checkForKill()
        // Check for graceful action termination before processing
        checkForActionTerminationSignal()

        // Single tool - delegate to sequential execution
        if (toolCalls.size == 1) {
            return super.processToolCalls(toolCalls, state)
        }

        logger.debug("Executing {} tools in parallel", toolCalls.size)
        val startTime = System.currentTimeMillis()

        // 1. Resolve every tool call before submitting any
        val availableToolsSnapshot = state.availableTools.toList()
        val resolved = try {
            findToolsBeforeCall(toolCalls, availableToolsSnapshot)
        } catch (e: Exception) {
            // No tool has run, but keep the batch duration in the log as when the batch completes
            val duration = System.currentTimeMillis() - startTime
            logger.debug("Resolving {} tools failed after {}ms", toolCalls.size, "%,d".format(duration))
            throw e
        }

        // 2. Submit the known tools with per-tool timeout, keeping the original call order.
        // We only get here if step 1 didn't throw: the ToolNotFoundPolicy either found every tool
        // or turned the missing ones into feedback for the model (ResolvedToolCall.NotFound).
        val perToolTimeoutMs = parallelConfig.perToolTimeout.toMillis()

        val futures: List<CompletableFuture<ParallelToolResult>> = resolved.map { resolvedCall ->
            val toolCall = resolvedCall.toolCall
            if (resolvedCall is ResolvedToolCall.NotFound) {
                return@map CompletableFuture.completedFuture(ParallelToolResult.Error(toolCall, resolvedCall.message))
            }
            val tool = (resolvedCall as ResolvedToolCall.Found).tool
            asyncer.async { executeSingleToolCall(toolCall, tool) }
                .orTimeout(perToolTimeoutMs, TimeUnit.MILLISECONDS)
                .exceptionally { e ->
                    when (val cause = e.cause ?: e) {
                        is TimeoutException -> {
                            logger.warn("Tool '{}' timed out after {}ms", toolCall.name, "%,d".format(Locale.ROOT, perToolTimeoutMs))
                            ParallelToolResult.Timeout(toolCall)
                        }
                        // Termination signals - capture for processing after all tools complete
                        is TerminateActionException -> {
                            logger.info("Tool '{}' requested action termination: {}", toolCall.name, cause.reason)
                            ParallelToolResult.ActionTermination(toolCall, cause.reason)
                        }
                        is TerminateAgentException -> {
                            logger.info("Tool '{}' requested agent termination: {}", toolCall.name, cause.reason)
                            ParallelToolResult.AgentTermination(toolCall, cause.reason)
                        }
                        is ToolControlFlowSignal -> {
                            logger.info("Tool '{}' raised control flow signal: {}", toolCall.name, cause::class.simpleName)
                            ParallelToolResult.ControlFlowSignal(toolCall, cause)
                        }
                        // A tool threw ToolNotFoundException, e.g. while delegating to another tool:
                        // propagate it as the sequential loop does
                        is ToolNotFoundException -> ParallelToolResult.ControlFlowSignal(toolCall, cause)
                        else -> {
                            logger.error("Unexpected error for tool '{}'", toolCall.name, e)
                            ParallelToolResult.Error(toolCall, e.message ?: "Unknown error")
                        }
                    }
                }
        }

        // 3. Wait for all with batch timeout and collect results
        val results = try {
            CompletableFuture.allOf(*futures.toTypedArray())
                .orTimeout(parallelConfig.batchTimeout.toMillis(), TimeUnit.MILLISECONDS)
                .thenApply { futures.map { f -> f.join() } }
                .join()
        } catch (e: Exception) {
            logger.warn("Batch timeout exceeded, collecting available results")
            futures.map { f -> f.getNow(ParallelToolResult.Timeout(toolCalls[futures.indexOf(f)])) }
        }

        val duration = System.currentTimeMillis() - startTime
        logger.debug("All {} tools completed in {}ms", toolCalls.size, "%,d".format(duration))

        // 4. Check for control flow signals (priority: agent > action > unhandled > replan)
        propagateControlFlowSignals(results)

        val replanRequest = results.filterIsInstance<ParallelToolResult.ReplanRequest>().firstOrNull()
        if (replanRequest != null) {
            logger.debug("Tool '{}' requested replan: {}", replanRequest.toolCall.name, replanRequest.reason)
            state.replanRequested = true
            state.replanReason = replanRequest.reason
            state.blackboardUpdater = replanRequest.blackboardUpdater
            return false
        }

        // 5. Add results to history IN ORDER (preserves deterministic conversation)
        for (result in results) {
            when (result) {
                is ParallelToolResult.Success ->
                    addToolResultToHistory(result.toolCall, result.result, result.resultContent, state)

                is ParallelToolResult.Error ->
                    addToolResultToHistory(result.toolCall, Tool.Result.error(result.message), "Error: ${result.message}", state)

                is ParallelToolResult.Timeout ->
                    addToolResultToHistory(result.toolCall, Tool.Result.error("Tool execution timed out"), "Error: Tool execution timed out", state)

                // Control flow results don't add to history - they throw above
                is ParallelToolResult.ReplanRequest,
                is ParallelToolResult.ActionTermination,
                is ParallelToolResult.AgentTermination,
                is ParallelToolResult.ControlFlowSignal -> Unit
            }
        }

        // 6. Check for signal set by tools or transformers
        checkForActionTerminationSignal()

        // 7. Apply injection strategy once (using last successful result's context)
        val successes = results.filterIsInstance<ParallelToolResult.Success>()
        val lastSuccess = successes.lastOrNull()
        if (lastSuccess != null) {
            applyInjectionStrategy(lastSuccess.toolCall, lastSuccess.resultContent, state)
        }

        state.returnDirectContent = successes.lastOrNull { it.returnDirect }?.resultContent

        return true
    }

    /**
     * Resolves every tool call on the calling thread, in order, before any tool is submitted.
     * A [ToolNotFoundPolicy] that throws fails the batch before anything runs, and stateful
     * policies see the same sequence of calls as in the sequential loop.
     */
    private fun findToolsBeforeCall(
        toolCalls: List<ToolCall>,
        availableTools: List<Tool>,
    ): List<ResolvedToolCall> = toolCalls.map { toolCall ->
        val tool = findTool(availableTools, toolCall.name)
        if (tool == null) {
            when (val action = toolNotFoundPolicy.handle(toolCall.name, availableTools)) {
                is ToolNotFoundAction.Throw -> throw action.exception
                is ToolNotFoundAction.FeedbackToModel -> {
                    logger.warn(action.message)
                    ResolvedToolCall.NotFound(toolCall, action.message)
                }
            }
        } else {
            toolNotFoundPolicy.onToolFound()
            ResolvedToolCall.Found(toolCall, tool)
        }
    }

    private fun executeSingleToolCall(
        toolCall: ToolCall,
        tool: Tool,
    ): ParallelToolResult {
        return try {
            val (result, resultContent) = executeToolCall(tool, toolCall)
            ParallelToolResult.Success(toolCall, result, resultContent, tool.metadata.returnDirect)
        } catch (e: ReplanRequestedException) {
            ParallelToolResult.ReplanRequest(toolCall, e.reason, e.blackboardUpdater)
        } catch (e: Exception) {
            if (e is ToolControlFlowSignal || e is ToolNotFoundException) {
                // Other control flow signals (e.g., UserInputRequiredException) must propagate,
                // and so must a ToolNotFoundException, as in the sequential loop
                throw e
            }
            logger.error("Tool '{}' execution failed", toolCall.name, e)
            ParallelToolResult.Error(toolCall, e.message ?: "Unknown error")
        }
    }

    /**
     * Checks results for control flow signals and throws if found.
     * Priority: agent termination > action termination > unhandled control flow.
     * Replan is handled separately after this method.
     */
    private fun propagateControlFlowSignals(results: List<ParallelToolResult>) {
        // Agent termination - most severe, stops entire agent
        results.filterIsInstance<ParallelToolResult.AgentTermination>().firstOrNull()?.let {
            throw TerminateAgentException(it.reason)
        }

        // Action termination - stops current action
        results.filterIsInstance<ParallelToolResult.ActionTermination>().firstOrNull()?.let {
            throw TerminateActionException(it.reason)
        }

        // Unhandled control flow signals - propagate as-is
        results.filterIsInstance<ParallelToolResult.ControlFlowSignal>().firstOrNull()?.let {
            throw it.exception
        }
    }

    /**
     * A tool call resolved on the calling thread before the batch is submitted.
     */
    private sealed class ResolvedToolCall {
        abstract val toolCall: ToolCall

        data class Found(
            override val toolCall: ToolCall,
            val tool: Tool,
        ) : ResolvedToolCall()

        data class NotFound(
            override val toolCall: ToolCall,
            val message: String,
        ) : ResolvedToolCall()
    }

    /**
     * Result of a single tool execution in parallel mode.
     */
    private sealed class ParallelToolResult {
        abstract val toolCall: ToolCall

        data class Success(
            override val toolCall: ToolCall,
            val result: Tool.Result,
            val resultContent: String,
            val returnDirect: Boolean,
        ) : ParallelToolResult()

        data class ReplanRequest(
            override val toolCall: ToolCall,
            val reason: String,
            val blackboardUpdater: BlackboardUpdater,
        ) : ParallelToolResult()

        data class Error(
            override val toolCall: ToolCall,
            val message: String,
        ) : ParallelToolResult()

        data class Timeout(
            override val toolCall: ToolCall,
        ) : ParallelToolResult()

        data class ActionTermination(
            override val toolCall: ToolCall,
            val reason: String,
        ) : ParallelToolResult()

        data class AgentTermination(
            override val toolCall: ToolCall,
            val reason: String,
        ) : ParallelToolResult()

        /**
         * Catch-all for unhandled [ToolControlFlowSignal] (e.g., AwaitableResponseException)
         * and [ToolNotFoundException] thrown by a tool
         */
        data class ControlFlowSignal(
            override val toolCall: ToolCall,
            val exception: Throwable,
        ) : ParallelToolResult()
    }
}
