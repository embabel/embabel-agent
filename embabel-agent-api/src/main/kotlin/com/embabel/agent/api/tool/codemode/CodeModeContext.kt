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

import com.embabel.agent.api.tool.Tool
import com.embabel.agent.api.tool.ToolObject
import com.embabel.agent.core.ToolSpec
import org.jetbrains.annotations.ApiStatus

/**
 * Explicit host contributions to one program API. A contributor may supply existing Tools,
 * annotated objects, or both. No implicit lookup in the prompt, agent or application container.
 *
 * Keep these references on the host. Membership is a request for inclusion and confers
 * no permission. The host must preserve wrappers, enforce limits across aliases and retries,
 * and refuse operations whose effects or results it cannot handle safely.
 */
@ApiStatus.Experimental
class CodeModeContext @JvmOverloads constructor(
    tools: List<Tool> = emptyList(),
    toolObjects: List<ToolObject> = emptyList(),
) : ToolSpec {
    override val tools: List<Tool> = java.util.List.copyOf(tools)
    val toolObjects: List<ToolObject> = java.util.List.copyOf(
        toolObjects.map { it.copy(objects = java.util.List.copyOf(it.objects)) }
    )
}
