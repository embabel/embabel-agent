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

import com.embabel.agent.api.tool.Tool
import org.jetbrains.annotations.ApiStatus
import tools.jackson.databind.JsonNode
import kotlin.reflect.KFunction

/**
 * One request for a typed result. Selectors narrow the available scope.
 * Selecting a service does not authorize writes.
 */
@ApiStatus.Experimental
abstract class CodeMode {

    /** Select approved operations on the supplied managed instances. Preserve the original receivers. */
    abstract fun withServices(vararg services: Any): CodeMode

    open fun withServices(services: Iterable<Any>): CodeMode = withServices(*services.toList().toTypedArray())

    /** Select registered declaring service views by exact class or interface. */
    abstract fun withViews(vararg types: Class<*>): CodeMode

    /** Select exact operations by unbound Kotlin function reference, such as `Tools::incident`. */
    abstract fun withOperations(vararg methods: KFunction<*>): CodeMode

    /**
     * Select existing Tools that a program may call. [tools] must identify approved registrations
     * within the effective scope. A matching display name or presence in a prompt is insufficient.
     * Refuse a selection if its result, effects or caller checks cannot be preserved.
     * Service and Tool selections can contribute to one program. Aliases share the same allowance.
     */
    open fun withTools(vararg tools: Tool): CodeMode =
        throw UnsupportedOperationException("This provider does not expose Tools to programs")

    /**
     * Restrict this invocation to computation over values. No host operations may be described
     * or called, even if a default is configured. Further selection cannot restore them.
     */
    open fun withoutOperations(): CodeMode =
        throw UnsupportedOperationException("This provider requires host operations")

    /**
     * Offer the selected environment to a model as one request-bound, read-only Tool.
     * The model can skip it or request it repeatedly. A Tool reply is input to the conversation.
     * Use [run] when the application requires an assessed outcome from a particular execution.
     */
    open fun tool(): Tool =
        throw UnsupportedOperationException("This provider does not offer conversational execution")

    /** Optional Action descriptions. Never ignore an unsupported selection or widen the scope. */
    open fun withActions(vararg actions: String): CodeMode =
        throw UnsupportedOperationException("This provider does not expose Action descriptions")

    /** Optional agent descriptions. Listing an agent does not authorize invocation. */
    open fun withAgents(vararg agents: String): CodeMode =
        throw UnsupportedOperationException("This provider does not expose agent descriptions")

    /** Select all operations within the current limits. Never restore an excluded operation. */
    abstract fun withAllApproved(): CodeMode

    /** Optional transaction around execution. Managed receivers keep their own advice independently. */
    @Deprecated("Configure execution transactions on the host integration")
    open fun transactional(): CodeMode =
        throw UnsupportedOperationException("This provider does not support transactional execution")

    /** Generate a read-only result. Use [run] to require business evidence in addition to the result type. */
    inline fun <reified O : Any> createObject(task: String): O = createObject(task, O::class.java)

    abstract fun <O : Any> createObject(task: String, output: Class<O>): O

    /** Retain evidence and require an application assessment when writes are in scope. */
    inline fun <reified O : Any> run(task: String, assessment: ResultAssessment<O>): CodeModeOutcome<O> =
        run(task, O::class.java, assessment)

    /**
     * Request a program and return the host decision. The final answer of another model turn
     * cannot substitute for this outcome. The host remains responsible for admission across
     * retries, current caller authority and release of the assessed value.
     */
    abstract fun <O : Any> run(
        task: String,
        output: Class<O>,
        assessment: ResultAssessment<O>,
    ): CodeModeOutcome<O>
}

@ApiStatus.Experimental
fun interface ResultAssessment<O : Any> {
    fun assess(result: O, calls: List<ServiceCall>): Assessment<O>
}

/** Host-only evidence for a released result. Each JSON getter returns a defensive copy. */
@ApiStatus.Experimental
class ServiceCall(val operation: String, arguments: JsonNode, value: JsonNode, val isWrite: Boolean = false) {
    private val originalArguments = arguments.deepCopy()
    private val originalValue = value.deepCopy()

    val arguments: JsonNode get() = originalArguments.deepCopy()
    val value: JsonNode get() = originalValue.deepCopy()
}

/** A value can be supported but incomplete. Invalid claims have no usable value. */
@ApiStatus.Experimental
sealed interface Assessment<out O> {
    data class Supported<O> @JvmOverloads constructor(val value: O, val gaps: List<String> = emptyList()) : Assessment<O>
    data class Rejected<O>(val reason: String) : Assessment<O>
}
