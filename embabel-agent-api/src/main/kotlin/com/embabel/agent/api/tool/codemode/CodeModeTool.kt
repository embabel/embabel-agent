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
package com.embabel.agent.api.tool.codemode

import com.embabel.agent.api.annotation.CodeModeFunction
import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.ToolCallContext
import com.embabel.agent.api.tool.ToolObject
import com.embabel.agent.api.tool.progressive.NestedTool
import com.embabel.agent.spi.codemode.CodeModeToolFactory
import org.jetbrains.annotations.ApiStatus

/**
 * A read-only Tool that accepts a program written by the calling model. Its definition
 * describes the operations available to that program. The model can skip or repeat this Tool.
 * Refuse writes and unknown effects for both Tools and annotated methods before advertising them.
 *
 * Each configuration method returns a new view. Combine contributions before offering the Tool
 * to a prompt. Only explicitly selected operations can participate. Reject conflicts or
 * unsupported contributions before advertising the program API.
 */
@ApiStatus.Experimental
interface CodeModeTool : NestedTool {

    /**
     * The tools that anyone holding this Tool can safely inspect and call without an
     * AgentProcess. This is separate from the list passed to [of], which is input that
     * offers candidates for admission. Return an immutable snapshot of the tools the host
     * has explicitly made safe to inspect and call. A guarded standalone Tool can qualify
     * if it checks authority and budget on every call.
     *
     * Leave out handles bound to a program or a request, including async and guarded
     * references, so they can't escape through inspection. The empty default is always safe.
     *
     * Never use this list for progressive disclosure, and never implement UnfoldingTool on
     * a CodeModeTool. Doing so promotes these children to tools the model can call directly.
     */
    override val innerTools: List<Tool> get() = emptyList()

    /** Add a group of candidates within the host's existing limits. An empty group adds nothing. */
    fun withContext(context: CodeModeContext): CodeModeTool

    /** Add the original Tool with its guards and a limit of one call per program. */
    fun withTool(tool: Tool): CodeModeTool = withTools(listOf(tool))

    /**
     * Request up to [maxCalls] calls to this Tool per program, subject to stricter host limits.
     * Keep the supplied instance and its guards. Never resolve a Tool by display name.
     * @throws IllegalArgumentException if [maxCalls] is less than one.
     */
    fun withTool(tool: Tool, maxCalls: Int): CodeModeTool =
        withContext(CodeModeContext(tools = listOf(tool), maxCallsPerTool = maxCalls))

    /** Request one call per Tool per program. Aliases of the same operation share a limit. */
    fun withTools(tools: List<Tool>): CodeModeTool =
        withContext(CodeModeContext(tools = tools))

    fun withTools(tool: Tool, vararg tools: Tool): CodeModeTool =
        withTools(listOf(tool) + tools)

    /**
     * Select only [CodeModeFunction] methods on this receiver. An `@LlmTool` annotation
     * does not make a method eligible. Preserve the supplied
     * instance, including any proxy. Apply [ToolObject] filters before renaming.
     * Exclude methods declared readOnly=false before selection. Reject ambiguous names,
     * selected methods with unverified effects and objects with no eligible methods.
     * Use [withTool] for an existing Agent Tool.
     */
    fun withToolObject(toolObject: Any): CodeModeTool =
        withToolObjects(listOf(toolObject))

    fun withToolObjects(toolObjects: List<Any>): CodeModeTool =
        withContext(CodeModeContext(toolObjects = toolObjects.map { ToolObject.from(it) }))

    fun withToolObjects(toolObject: Any, vararg toolObjects: Any): CodeModeTool =
        withToolObjects(listOf(toolObject) + toolObjects)

    override fun call(input: String): Tool.Result = call(input, ToolCallContext.EMPTY)

    /**
     * Handle call metadata explicitly. Check current authority at dispatch and release.
     * Missing request state must never widen access. A Tool reply is conversation input.
     */
    override fun call(input: String, context: ToolCallContext): Tool.Result

    companion object {
        /**
         * Create a Tool from [factory] for [innerTools], requesting up to [maxCallsPerTool] calls
         * per Tool per program. The context copies the list and preserves the supplied instances and guards.
         * @throws IllegalArgumentException if [maxCallsPerTool] is less than one.
         */
        @JvmStatic
        @JvmOverloads
        fun of(factory: CodeModeToolFactory, innerTools: List<Tool>, maxCallsPerTool: Int = 1): CodeModeTool =
            factory.create(CodeModeContext(tools = innerTools, maxCallsPerTool = maxCallsPerTool))
    }
}
