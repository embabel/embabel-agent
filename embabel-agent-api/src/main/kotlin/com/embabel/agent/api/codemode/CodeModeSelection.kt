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
package com.embabel.agent.api.codemode

import org.jetbrains.annotations.ApiStatus

/** Immutable names selected at Action registration. The host resolves live bindings for each invocation. */
@ApiStatus.Experimental
class CodeModeSelection @JvmOverloads constructor(
    operations: Set<String>,
    actions: Set<String> = emptySet(),
    agents: Set<String> = emptySet(),
) {
    val operations: Set<String> = java.util.Set.copyOf(operations)
    val actions: Set<String> = java.util.Set.copyOf(actions)
    val agents: Set<String> = java.util.Set.copyOf(agents)

    init {
        val names = this.operations + this.actions + this.agents
        require(names.isNotEmpty() && names.none { it.isBlank() }) {
            "Declare at least one code mode operation or metadata name. Names cannot be blank"
        }
    }

    override fun equals(other: Any?): Boolean =
        other is CodeModeSelection && operations == other.operations && actions == other.actions && agents == other.agents

    override fun hashCode(): Int = java.util.Objects.hash(operations, actions, agents)

    internal fun includes(other: CodeModeSelection): Boolean =
        operations.containsAll(other.operations) && actions.containsAll(other.actions) && agents.containsAll(other.agents)
}
