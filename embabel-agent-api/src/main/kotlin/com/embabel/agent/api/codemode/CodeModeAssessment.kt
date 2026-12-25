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
import tools.jackson.databind.JsonNode

/** Host check on a program result and its observed calls, before an application accepts the value. */
@ApiStatus.Experimental
fun interface CodeModeAssessment<O : Any> {
    fun assess(result: O, calls: List<Call>): Decision<O>

    /** Host-only evidence for a released result. Each JSON getter returns a defensive copy. */
    class Call @JvmOverloads constructor(
        val operation: String,
        arguments: JsonNode,
        value: JsonNode,
        val isWrite: Boolean = false,
    ) {
        private val originalArguments = arguments.deepCopy()
        private val originalValue = value.deepCopy()

        val arguments: JsonNode get() = originalArguments.deepCopy()
        val value: JsonNode get() = originalValue.deepCopy()
    }

    /** A value can be supported but incomplete. Invalid claims have no usable value. */
    sealed interface Decision<out O> {
        /** Supply a stable value and an immutable snapshot of any gaps before releasing the decision. */
        data class Supported<O> @JvmOverloads constructor(
            val value: O,
            val gaps: List<String> = emptyList(),
        ) : Decision<O>

        data class Rejected<O>(val reason: String) : Decision<O>
    }
}
