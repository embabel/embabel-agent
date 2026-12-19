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

/**
 * Immutable service view types and metadata names selected at Action registration.
 * Types match exactly. The host resolves live bindings for each invocation.
 */
@ApiStatus.Experimental
class CodeModeSelection @JvmOverloads constructor(
    serviceTypes: Set<Class<*>>,
    actions: Set<String> = emptySet(),
    agents: Set<String> = emptySet(),
) {
    val serviceTypes: Set<Class<*>> = java.util.Set.copyOf(serviceTypes)
    val actions: Set<String> = java.util.Set.copyOf(actions)
    val agents: Set<String> = java.util.Set.copyOf(agents)

    init {
        require(this.serviceTypes.size + this.actions.size + this.agents.size > 0) {
            "Declare at least one code mode service view or metadata name"
        }
        require((this.actions + this.agents).none { it.isBlank() }) { "Code mode names cannot be blank" }
        require(this.serviceTypes.none { it.isPrimitive || it.isArray || it.isAnnotation }) {
            "Code mode service views must be classes or interfaces: ${this.serviceTypes}"
        }
    }

    override fun equals(other: Any?): Boolean =
        other is CodeModeSelection && serviceTypes == other.serviceTypes && actions == other.actions &&
            agents == other.agents

    override fun hashCode(): Int = java.util.Objects.hash(serviceTypes, actions, agents)

    internal fun includes(other: CodeModeSelection): Boolean =
        serviceTypes.containsAll(other.serviceTypes) && actions.containsAll(other.actions) &&
            agents.containsAll(other.agents)
}
