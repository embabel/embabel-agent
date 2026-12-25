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
 * Host evidence about an execution. A value is eligible for release only on [Status.ACCEPTED]
 * or [Status.PARTIAL]. Consult [gaps] before using a partial answer. Acceptance covers only
 * the checks the host applied. An attempt can leave effects even when no value is available.
 */
@ApiStatus.Experimental
interface CodeModeOutcome<out O : Any> {
    val status: Status
    val program: Program?
    val value: O?
    val gaps: List<String>
    val receipts: List<Receipt>
    val writeMayHaveRun: Boolean get() = receipts.any { it.writeMayHaveRun }

    enum class Status {
        ACCEPTED, PARTIAL, REJECTED, REFUSED, FAILED, TIMED_OUT, CANCELLED, INDETERMINATE, AUTHORIZATION_DENIED
    }

    /** Source and digest for inspection. This description carries neither authorization nor a replay contract. */
    interface Program {
        val source: String
        val digest: String
    }

    enum class Disposition { RELEASED, WITHHELD, DENIED, FAILED, IN_FLIGHT }

    /** Timing relative to the bound method, independent of transaction completion. */
    enum class DenialPhase { BEFORE_INVOCATION, AFTER_INVOCATION, UNKNOWN }

    /** A host decision about a reply. Delivery and the business transaction are separate facts. */
    data class Receipt @JvmOverloads constructor(
        val operation: String,
        val disposition: Disposition,
        val isWrite: Boolean = false,
        val writeMayHaveRun: Boolean = isWrite,
        /** Use UNKNOWN when the timing of a denial cannot be established. */
        val denialPhase: DenialPhase? = null,
    ) {
        /** Only a confirmed denial before invocation rules out execution of a write. */
        constructor(
            operation: String,
            disposition: Disposition,
            isWrite: Boolean,
            denialPhase: DenialPhase?,
        ) : this(operation, disposition, isWrite, isWrite && denialPhase != DenialPhase.BEFORE_INVOCATION, denialPhase)

        init {
            require(denialPhase == null || disposition == Disposition.DENIED)
            require(writeMayHaveRun == (isWrite && denialPhase != DenialPhase.BEFORE_INVOCATION))
        }
    }
}
