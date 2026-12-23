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
import kotlin.reflect.KFunction

/**
 * One request for a typed result. Selectors narrow the available scope.
 * Selecting a service does not authorize writes.
 */
@ApiStatus.Experimental
abstract class CodeMode {

    abstract fun withServices(vararg services: Any): CodeMode

    open fun withServices(services: Iterable<Any>): CodeMode = withServices(*services.toList().toTypedArray())

    /** Select registered declaring service views by exact class or interface. */
    abstract fun withViews(vararg types: Class<*>): CodeMode

    /** Select exact operations by unbound Kotlin function reference, such as `Tools::incident`. */
    abstract fun withOperations(vararg methods: KFunction<*>): CodeMode

    /** Optional Action descriptions. Never ignore an unsupported selection or widen the scope. */
    open fun withActions(vararg actions: String): CodeMode =
        throw UnsupportedOperationException("This provider does not expose Action descriptions")

    /** Optional agent descriptions. Listing an agent does not authorize invocation. */
    open fun withAgents(vararg agents: String): CodeMode =
        throw UnsupportedOperationException("This provider does not expose agent descriptions")

    /** Opt into the current approved view inside the declaration, before selecting a subset. */
    abstract fun withAllApproved(): CodeMode

    /** Optional transaction around execution. Managed receivers keep their own advice independently. */
    open fun transactional(): CodeMode =
        throw UnsupportedOperationException("This provider does not support transactional execution")

    /** Generate a read-only result. Use [run] to require business evidence in addition to the result type. */
    inline fun <reified O : Any> createObject(task: String): O = createObject(task, O::class.java)

    abstract fun <O : Any> createObject(task: String, output: Class<O>): O

    /** Retain evidence and require an application assessment when writes are in scope. */
    inline fun <reified O : Any> run(task: String, assessment: ResultAssessment<O>): CodeModeOutcome<O> =
        run(task, O::class.java, assessment)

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
