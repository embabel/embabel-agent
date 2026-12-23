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
 * Describe a service or interface to the program author. A name is only needed for a
 * stable script alias. Only explicitly marked methods can be made available.
 */
@ApiStatus.Experimental
@MustBeDocumented
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.RUNTIME)
annotation class CodeModeService(val description: String = "", val name: String = "")

/**
 * Offer a query. The service must enforce its read-only contract and the caller's permissions.
 * @param maxCalls per-program allowance. A host may impose a stricter limit across the request.
 */
@ApiStatus.Experimental
@MustBeDocumented
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class CodeModeRead(
    val description: String = "",
    val maxCalls: Int = 8,
    val returns: String = "",
)

/**
 * Mark a command as eligible for a separate host grant. Scanning alone never authorizes a write.
 * @param maxCalls per-program allowance. This does not provide deduplication or retry safety.
 */
@ApiStatus.Experimental
@MustBeDocumented
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class CodeModeWrite(
    val description: String = "",
    val maxCalls: Int = 1,
    val returns: String = "",
)

/** Explain what a parameter means. Supply a name if the compiler does not retain one. */
@ApiStatus.Experimental
@MustBeDocumented
@Target(AnnotationTarget.VALUE_PARAMETER)
@Retention(AnnotationRetention.RUNTIME)
annotation class CodeModeParam(val description: String = "", val name: String = "")
