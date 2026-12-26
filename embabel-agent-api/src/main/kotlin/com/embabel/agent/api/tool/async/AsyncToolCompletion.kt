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

import com.embabel.agent.api.tool.ToolCallContext
import com.embabel.agent.api.tool.async.AsyncTool.AsyncToolResult
import com.embabel.agent.core.AgentProcess
import com.embabel.chat.UserMessage
import java.time.Duration

/**
 * Outcome of a tool started in the background by [AsyncTool].
 *
 * @param callId id the LLM was given when the tool started; links the pending reply to this result
 * @param toolName name of the tool that ran
 * @param input JSON input the LLM passed to the tool
 * @param result how the run ended: [AsyncToolResult.Success], [AsyncToolResult.Error],
 *   [AsyncToolResult.Timeout] or [AsyncToolResult.Cancelled]
 * @param runningTime how long the delegate really ran, from start to completion; the tool loop's own
 *   tool events only time the pending reply
 * @param context the [ToolCallContext] the tool was called with
 * @param agentProcess the agent process that called the tool, if any; also the current process
 *   while the listener runs
 */
data class AsyncToolCompletion @JvmOverloads constructor(
    val callId: String,
    val toolName: String,
    val input: String,
    val result: AsyncToolResult,
    val runningTime: Duration = Duration.ZERO,
    val context: ToolCallContext = ToolCallContext.EMPTY,
    val agentProcess: AgentProcess? = null,
) {

    val isError: Boolean get() = result !is AsyncToolResult.Success

    /** The artifact of a successful run, null otherwise. */
    val artifact: Any? get() = (result as? AsyncToolResult.Success)?.artifact

    /** Why the run did not succeed, null if it did. */
    val errorMessage: String?
        get() = when (result) {
            is AsyncToolResult.Success -> null
            is AsyncToolResult.Error -> result.message
            is AsyncToolResult.Timeout -> "Tool '$toolName' timed out after ${result.after.toMillis()}ms and was stopped"
            AsyncToolResult.Cancelled -> "Tool '$toolName' was cancelled"
        }

    /** Text of the result, as the LLM would have seen it from a normal tool call. */
    val content: String
        get() = (result as? AsyncToolResult.Success)?.content ?: "Error: $errorMessage"

    /**
     * Message that hands the result to the LLM in a follow-up call, for example
     * `promptRunner.respond(history + completion.toUserMessage())`.
     */
    fun toUserMessage(): UserMessage =
        if (isError) {
            UserMessage(
                "Tool '$toolName' FAILED for callId $callId: $errorMessage. " +
                    "It is not running and was not retried. " +
                    "Tell the user it failed; do not call it again for this request.",
            )
        } else {
            UserMessage("Result of tool '$toolName' for callId $callId: $content")
        }
}

/**
 * Called when a tool started by [AsyncTool] finishes, on the [com.embabel.agent.api.common.Asyncer],
 * with the agent process that made the call as the current process.
 */
fun interface AsyncToolListener {
    fun onComplete(completion: AsyncToolCompletion)
}
