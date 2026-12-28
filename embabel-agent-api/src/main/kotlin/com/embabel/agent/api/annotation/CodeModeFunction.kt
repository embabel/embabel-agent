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
package com.embabel.agent.api.annotation

import org.jetbrains.annotations.ApiStatus

/**
 * Offer a method on an explicitly supplied object to a program. Independent of [LlmTool].
 * The host must check the declared behavior and the current caller's permissions.
 *
 * @param name optional program name, defaults to the method name
 * @param readOnly whether the method is a query. A false value requires separate host
 * authorization for effects and excludes the method from a read-only Tool.
 * @param maxCalls positive per-program allowance, subject to any stricter request limit
 * @param resultDescription optional guidance on what the result means. It does not declare the result type.
 */
@ApiStatus.Experimental
@MustBeDocumented
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class CodeModeFunction(
    val description: String = "",
    val name: String = "",
    val readOnly: Boolean,
    val maxCalls: Int = 1,
    val resultDescription: String = "",
) {
    /** Explain a parameter. Supply a name if the compiler does not retain one. */
    @MustBeDocumented
    @Target(AnnotationTarget.VALUE_PARAMETER)
    @Retention(AnnotationRetention.RUNTIME)
    annotation class Param(val description: String, val name: String = "")
}
