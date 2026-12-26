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
package com.embabel.codemode.language

import com.embabel.codemode.sandbox.Execution

/** Describe and link one calling convention. Never pass a managed receiver or a grant to a worker. */
interface ServiceLanguage {
    val id: String
    val execution: Execution get() = Execution.WORKER
    /** Refuse incompatible types and any additional name collisions introduced by the language. */
    fun validate(schema: ServiceSchema) {}
    fun instructions(schema: ServiceSchema): String
    fun callForm(function: ServiceFunction): String

    /** Inspect a draft without evaluating it. Runtime admission and linking are separate. */
    fun check(source: String, schema: ServiceSchema): SourceCheck = SourceCheck.Unavailable
    /**
     * Prepare the text for the attempt. Use [SourceCheck.Compiled.source] when compiled,
     * otherwise the admitted draft. Never link a rejected draft. Submit the returned text
     * unchanged as [com.embabel.codemode.sandbox.Attempt.source].
     */
    fun link(source: String, schema: ServiceSchema): String
}

data class ServiceParameter(val name: String, val type: String, val description: String)

/**
 * An operation visible to a program. An empty [service] denotes an ungrouped operation.
 * [operation] is a name in this program API only. It carries no authority or cross-run identity.
 *
 * @property returns the result type
 * @property resultDescription optional guidance on what the result means
 */
data class ServiceFunction(
    val service: String,
    val serviceDescription: String,
    val name: String,
    val description: String,
    val parameters: List<ServiceParameter>,
    val returns: String,
    val maxCalls: Int,
    val isWrite: Boolean,
    val resultDescription: String = "",
) {
    init {
        require(maxCalls > 0) { "maxCalls must be positive" }
    }

    val operation: String get() = if (service.isEmpty()) name else "$service.$name"
}

/** The catalog's immutable projection after selection. No receivers, grants or host port. */
class ServiceSchema(
    functions: List<ServiceFunction>,
    val input: String,
    val result: String,
) {
    val functions: List<ServiceFunction> = java.util.List.copyOf(functions.map {
        it.copy(parameters = java.util.List.copyOf(it.parameters))
    })

    init {
        require(this.functions.all { it.name.isNotBlank() && (it.service.isEmpty() || it.service.isNotBlank()) }) {
            "Operations require a name and a nonblank group when grouped"
        }
        require(this.functions.distinctBy { it.operation }.size == this.functions.size) {
            "Operation names must be unique within a program"
        }
    }
}

/** The guest call form alongside the host's parameter, result, effect and budget metadata. */
data class ServiceSignature(val call: String, val function: ServiceFunction)

/** A successful source check says nothing about permission to execute or the business result. */
sealed interface SourceCheck {
    data object Unavailable : SourceCheck
    sealed interface Passed : SourceCheck
    data object SyntaxChecked : Passed
    /** Direct calls only. A runtime value can still have the wrong type. */
    data object CallsChecked : Passed
    data object TypeChecked : Passed
    /** A compiler may supply different executable text for this runtime ABI. */
    data class Compiled(val source: String) : Passed

    /** Positions are one-based when the checker supplies them. */
    data class Rejected(val message: String, val line: Int? = null, val column: Int? = null) : SourceCheck
}
