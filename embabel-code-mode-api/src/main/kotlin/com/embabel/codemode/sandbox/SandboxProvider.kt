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

import java.io.IOException
import java.time.Duration

enum class Control { HOST_CALLS_ONLY, SEPARATE_PROCESS, WORKER_TIMEOUT, NO_NETWORK, CHECKED_READS }

enum class Execution { WORKER, CHECKED_INTERPRETER }

/** The host admits work against declared properties, independent of the provider location. */
class Profile(
    val name: String, controls: Set<Control>, val languageId: String,
) {
    val controls: Set<Control> = java.util.Set.copyOf(controls)

    init {
        require(name.isNotBlank() && languageId.isNotBlank())
    }
}

/**
 * A single admitted execution. The provider receives no application objects or credentials.
 * The host selects a compatible profile and enforces any wider request limits across attempts.
 */
data class Attempt(
    val source: String, val inputJson: String, val deadline: Duration, val languageId: String,
) {
    init {
        require(languageId.isNotBlank())
    }
}

/** A callback exposes only the authorized value or a disposition. The host retains diagnostics and receipts. */
sealed interface HostReply {
    /** One JSON value, including the literal null. Do not encode this text a second time. */
    data class Released(val valueJson: String) : HostReply
    /** The host withheld this result. The attempt may continue without it. */
    data object Withheld : HostReply
    /** The host refused the request or release. This says nothing about effects already incurred. */
    data object Denied : HostReply
    /** The operation failed. Never retry it automatically. */
    data object Failed : HostReply
}

/**
 * Exactly one synchronous call at a time, from start through await. Never retain a port for reuse.
 * Each call and reply remains subject to current authority. An operation name is local to this attempt.
 */
fun interface HostPort {
    /**
     * Invoke a declared operation with one JSON object of named arguments. Stop calling after
     * [HostReply.Denied] or [HostReply.Failed]. A provider owns any guest-specific wire format.
     * @throws IOException if the channel is unavailable. Treat lost replies as uncertain, never retry.
     */
    @Throws(IOException::class)
    fun call(operation: String, argumentsJson: String): HostReply
}

/** Optional installed default. The host retains policy, dispatch and authority over discovery. */
fun interface DefaultServiceRuntime {
    fun provider(): SandboxProvider
}

interface SandboxProvider {
    val profile: Profile

    /** Start a single attempt. The returned handle belongs to the caller. */
    fun start(attempt: Attempt, port: HostPort): AttemptHandle
}

/**
 * Report a known worker cancellation as [AttemptEnd.Cancelled]. A transport exception, including
 * cancellation of a local future, leaves worker completion uncertain. It cannot undo host effects.
 */
interface AttemptHandle : AutoCloseable {
    /** Terminal means no further host calls. Report loss when execution cannot be confirmed. */
    fun await(): AttemptEnd
    /** Signal cancellation promptly. Must be thread-safe, including concurrent close and repeated stops. */
    fun requestStop()
    /** Idempotent cleanup. Must not dispatch additional application calls. */
    override fun close()
}

/** The provider's terminal observation. Returning JSON establishes neither acceptance nor commit. */
sealed interface AttemptEnd {
    data class Returned(val json: String) : AttemptEnd
    data class Failed(val reason: String) : AttemptEnd
    data object TimedOut : AttemptEnd
    data object Cancelled : AttemptEnd
    data object Lost : AttemptEnd
}
