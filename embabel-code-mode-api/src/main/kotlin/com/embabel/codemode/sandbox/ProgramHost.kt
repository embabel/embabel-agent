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
package com.embabel.codemode.sandbox

/**
 * Application entry point for supplied or retained source. The host binds the permitted
 * operations, input type and result policy. Calling [run] requires no authoring model.
 *
 * @param I application input, or a nullable type for a program with no input
 * @param R the application's checked result or decision, including any required failure evidence
 */
fun interface ProgramHost<in I, out R : Any> {

    /**
     * Check compatibility and current authority on each run. Reject unsupported requirements
     * before starting. Reusing source must never restore earlier grants or imply retry safety.
     *
     * A Java host that catches [InterruptedException] and turns it into a failure decision or
     * unchecked exception must first stop execution where possible and close any attempt handle.
     * It must call `Thread.currentThread().interrupt()` on the interrupted thread before it
     * returns or throws. Never report success, retry or assume cancellation has completed.
     */
    fun run(program: ProgramSource, input: I): R
}

/**
 * Source for one language and application contract. The host decides which versions it accepts.
 * These identifiers are compatibility information only. They confer no permission to execute.
 */
class ProgramSource(
    val languageId: String,
    val contractId: String,
    val source: String,
) {
    init {
        require(languageId.isNotBlank() && contractId.isNotBlank() && source.isNotBlank())
    }
}
