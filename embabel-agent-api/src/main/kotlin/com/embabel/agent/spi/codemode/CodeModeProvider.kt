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
package com.embabel.agent.spi.codemode

import com.embabel.agent.api.annotation.support.SupervisorAction
import com.embabel.agent.api.codemode.CodeMode
import com.embabel.agent.api.codemode.CodeModeSelection
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.core.Action
import org.jetbrains.annotations.ApiStatus

/**
 * Platform-local binding for code mode. Resolve fresh authority for this caller on each
 * invocation and enforce [CodeModeRequest.scope] in the host, the worker bindings and the author prompt.
 * Without a scope require a selection unless the host opted into a default read catalog.
 * A declaration or a default never grants a write.
 */
@ApiStatus.Experimental
fun interface CodeModeProvider {
    fun invocation(request: CodeModeRequest): CodeMode
}

/**
 * Captures the effective scope from the current Action. There is no independent scope
 * argument which a caller or adapter could omit when opening a registered invocation.
 */
@ApiStatus.Experimental
class CodeModeRequest(val context: OperationContext) {
    val scope: CodeModeSelection?

    init {
        val action = context.operation
        require(action is Action) { "Code mode requires an Action" }
        val matches = context.agentProcess.agent.actions.asSequence()
            .flatMap { registered ->
                if (registered is SupervisorAction) sequenceOf(registered) + registered.registeredChildren
                else sequenceOf(registered)
            }
            .filter { it.name == action.name }
            .take(2)
            .toList()
        require(matches.size < 2) { "Ambiguous code mode Action ${action.name}" }
        require(matches.singleOrNull() === action) {
            "Code mode requires the current agent's registered Action"
        }
        scope = action.codeModeScope
    }
}
