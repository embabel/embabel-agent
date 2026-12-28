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
package com.embabel.agent.spi.loop

/**
 * Thrown when the LLM requests a tool that is not available.
 */
class ToolNotFoundException(
    val requestedTool: String,
    val availableTools: List<String>,
) : RuntimeException(
    "Tool '$requestedTool' not found. Available tools: $availableTools"
)

/**
 * Thrown when the tool loop exceeds the maximum number of iterations.
 */
class MaxIterationsExceededException(
    val maxIterations: Int,
) : RuntimeException(
    "Tool loop exceeded maximum iterations ($maxIterations). " +
            "This may indicate a loop in tool calls or an overly complex task."
)

/**
 * Thrown when the LLM asked for tool calls in a response that stopped early, for example at
 * the output token limit or with a refusal. Such tool calls may have incomplete arguments, so
 * none of them is run.
 *
 * @param finishReason the finish reason the provider reported
 * @param toolCalls names of the tool calls that were not run
 * @see FinishReasons.isStoppedEarly
 */
class IncompleteToolCallsException(
    val finishReason: String,
    val toolCalls: List<String>,
) : RuntimeException(
    "LLM response stopped early (finish reason '$finishReason'), so its tool calls $toolCalls were not run"
)
