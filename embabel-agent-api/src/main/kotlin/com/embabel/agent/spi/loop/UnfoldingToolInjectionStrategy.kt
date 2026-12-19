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

import com.embabel.agent.api.tool.DelegatingTool
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.progressive.UnfoldingTool
import com.embabel.agent.spi.support.unwrapAs
import org.slf4j.LoggerFactory

/**
 * Injection strategy that handles [UnfoldingTool] invocations.
 *
 * When an UnfoldingTool is invoked:
 * 1. Its selected inner tools are added to the available tools
 * 2. The facade is removed (in exclusive mode, all other tools too)
 * 3. A guide tool with the facade's name is added; see [guideTool]
 *
 * This enables progressive tool disclosure - presenting simplified categories
 * initially, then revealing granular tools when the LLM expresses intent.
 *
 * Example flow:
 * 1. LLM sees: "database_operations" tool
 * 2. LLM invokes: database_operations
 * 3. Result: query_table/insert/update/delete added, and a guide named database_operations
 *    replaces the facade
 * 4. LLM can now use specific database tools
 *
 * This strategy can be combined with other strategies using [ChainedToolInjectionStrategy].
 *
 * @see UnfoldingTool
 */
class UnfoldingToolInjectionStrategy : ToolInjectionStrategy {

    private val logger = LoggerFactory.getLogger(javaClass)

    override fun evaluate(context: ToolInjectionContext): ToolInjectionResult {
        // Find the invoked tool (may be wrapped in decorators)
        val wrappedTool = context.currentTools.find {
            it.definition.name == context.lastToolCall.toolName
        }
        if (wrappedTool == null) {
            logger.debug(
                "Tool '{}' not found in current tools: {}",
                context.lastToolCall.toolName,
                context.currentTools.map { it.definition.name })
            return ToolInjectionResult.noChange()
        }

        logger.debug(
            "Found tool '{}' of type {}, attempting unwrap",
            wrappedTool.definition.name, wrappedTool::class.simpleName
        )

        // Unwrap to find underlying UnfoldingTool (handles decorator wrappers)
        val invokedTool = wrappedTool.unwrapAs<UnfoldingTool>()
        if (invokedTool == null) {
            logger.debug(
                "Tool '{}' is not an UnfoldingTool after unwrap. Chain: {}",
                wrappedTool.definition.name, getUnwrapChain(wrappedTool)
            )
            return ToolInjectionResult.noChange()
        }

        logger.debug("Successfully unwrapped '{}' to UnfoldingTool", invokedTool.definition.name)

        // Select tools based on input
        val selectedTools = invokedTool.selectTools(context.lastToolCall.toolInput)

        if (selectedTools.isEmpty()) {
            logger.warn(
                "UnfoldingTool '{}' selected no inner tools for input: {}",
                invokedTool.definition.name,
                context.lastToolCall.toolInput
            )
            return ToolInjectionResult.noChange()
        }

        logger.debug(
            "UnfoldingTool '{}' exposing {} tools: {}",
            invokedTool.definition.name,
            selectedTools.size,
            selectedTools.map { it.definition.name }
        )

        // The facade is replaced by: all selected inner tools + one guide tool.
        // The guide tool has the facade's name, so the model still sees that name in the tool list.
        // If the model calls that name again, it gets the guide tool's reply: the list of inner tools.
        // No guide tool is added if an inner tool already has the facade's name (guideTool returns null).
        val guide = guideTool(invokedTool, selectedTools)
        val toolsToAdd = if (guide == null) selectedTools else selectedTools + guide

        // Exclusive mode: remove ALL other tools so the LLM focuses on inner tools only.
        // Normal mode: replace just the parent tool with its inner tools.
        if (invokedTool.exclusive) {
            logger.debug(
                "Exclusive UnfoldingTool '{}': removing all {} other tools",
                invokedTool.definition.name,
                context.currentTools.size,
            )
            return ToolInjectionResult(
                // A copy: the caller may change its own tool list after this returns
                toolsToRemove = context.currentTools.toList(),
                toolsToAdd = toolsToAdd,
            )
        }

        return ToolInjectionResult.replace(wrappedTool, toolsToAdd)
    }

    /**
     * The guide: a tool with the facade's name.
     * If the model calls the facade again, the guide answers with [guideText]
     * instead of the call failing as "not found".
     *
     * Returns null, so no guide is added, when one of the inner tools already has the facade's name.
     * Example: facade `search` with an inner tool `search`.
     * That inner tool already answers to the name, and many providers reject
     * a request with two tools of the same name.
     */
    private fun guideTool(facade: UnfoldingTool, selectedTools: List<Tool>): Tool? {
        val facadeName = facade.definition.name
        val innerToolNames = selectedTools.map { tool -> tool.definition.name }

        // An inner tool already has the facade's name: skip the guide
        if (facadeName in innerToolNames) {
            return null
        }

        val reply = guideText(facade, selectedTools)

        // The guide takes the facade's name. The facade is removed in the same step,
        // so the model keeps seeing a tool with that name (for example `docs`),
        // which now answers with the list of inner tools.
        return Tool.of(
            name = facadeName,
            description = "Call a specific tool instead: " + innerToolNames.joinToString(", "),
        ) { Tool.Result.text(reply) }
    }

    /**
     * The text the guide returns: one line per inner tool, then the facade's usage notes, if set.
     *
     * Example, for a facade with two inner tools and usage notes:
     *
     *     Use one of these tools directly:
     *     - docs_fusedSearch: Search by meaning and keywords
     *     - docs_textSearch: Search for exact phrases
     *
     *     Start with fusedSearch. Use textSearch for exact phrases.
     */
    private fun guideText(facade: UnfoldingTool, selectedTools: List<Tool>): String {
        val text = StringBuilder("Use one of these tools directly:")

        // One line per tool: "- name: description"
        for (tool in selectedTools) {
            text.append("\n- ").append(tool.definition.name).append(": ").append(tool.definition.description)
        }

        // The facade's usage notes, after a blank line
        val usageNotes = facade.childToolUsageNotes
        if (!usageNotes.isNullOrBlank()) {
            text.append("\n\n").append(usageNotes)
        }

        return text.toString()
    }

    /**
     * Build a string showing the decorator chain for debugging.
     */
    private fun getUnwrapChain(tool: Tool): String {
        val chain = mutableListOf<String>()
        var current: Tool = tool
        while (true) {
            chain.add(current::class.simpleName ?: "Unknown")
            if (current is DelegatingTool) {
                current = current.delegate
            } else {
                break
            }
        }
        return chain.joinToString(" -> ")
    }

    companion object {
        /**
         * Singleton instance for convenience.
         */
        @JvmField
        val INSTANCE = UnfoldingToolInjectionStrategy()
    }
}
