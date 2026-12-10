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
import org.slf4j.LoggerFactory
import tools.jackson.module.kotlin.jacksonObjectMapper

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
 */
internal class CompletedToolCalls {

    private val logger = LoggerFactory.getLogger(CompletedToolCalls::class.java)

    private val executed = mutableListOf<Pair<CallKey, Tool.Result>>()

    private var reusable = mutableMapOf<CallKey, ArrayDeque<Tool.Result>>()

    @Synchronized
    fun startAttempt() {
        reusable = executed
            .groupBy({ it.first }, { it.second })
            .mapValuesTo(mutableMapOf()) { ArrayDeque(it.value) }
    }

    fun guard(tool: Tool): Tool = if (tool.unwrapAs<DomainBoundTool>() != null) tool else ReusingTool(tool)

    @Synchronized
    private fun takeReusable(key: CallKey): Tool.Result? = reusable[key]?.removeFirstOrNull()

    @Synchronized
    private fun record(key: CallKey, result: Tool.Result) {
        executed += key to result
    }

    private inner class ReusingTool(
        override val delegate: Tool,
    ) : DelegatingTool {

        override val definition: Tool.Definition = delegate.definition
        override val metadata: Tool.Metadata = delegate.metadata

        override fun call(input: String, context: ToolCallContext): Tool.Result {
            val key = CallKey(definition.name, normalized(input))
            takeReusable(key)?.let {
                logger.info("Reusing result of tool {} from an earlier attempt instead of running it again", definition.name)
                return it
            }
            return delegate.call(input, context).also {
                if (it is Tool.Result.Text) record(key, it)
            }
        }
    }

    private data class CallKey(val toolName: String, val arguments: Any)

    private companion object {

        private val objectMapper = jacksonObjectMapper()

        /** Compare arguments as JSON where possible, so whitespace and key order don't matter. */
        fun normalized(input: String): Any = runCatching { objectMapper.readTree(input) }.getOrDefault(input)
    }
}
