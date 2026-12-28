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

/** Properties enforced by a provider for the duration of an attempt. */
enum class Control {
    /** Guest access to application operations goes exclusively through the supplied [HostPort]. */
    HOST_CALLS_ONLY,
    /** Guest code executes outside the host process. This alone implies no resource restrictions. */
    SEPARATE_PROCESS,
    /** The provider enforces the attempt timeout independently of guest cooperation. */
    WORKER_TIMEOUT,
    /** Guest code cannot open network connections. The provider may still use a private control channel. */
    NO_NETWORK,
    /** Before evaluation, reject any program whose host calls cannot be verified as declared reads. */
    CHECKED_READS,
}

/** Minimum controls for the selected language. The host can require additional controls. */
enum class Execution {
    /** Require HOST_CALLS_ONLY, SEPARATE_PROCESS and WORKER_TIMEOUT. */
    WORKER,
    /** Require HOST_CALLS_ONLY and CHECKED_READS and a read-only schema. No process boundary is implied. */
    CHECKED_INTERPRETER,
}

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
 *
 * @param timeout positive duration allowed for this attempt, as a relative length of time
 */
data class Attempt(
    val source: String, val inputJson: String, val timeout: Duration, val languageId: String,
) {
    init {
        require(languageId.isNotBlank())
        require(!timeout.isNegative && !timeout.isZero) { "timeout must be positive" }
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
 * Allow at most one synchronous call at a time, only while the attempt admits callbacks.
 * Never retain a port for reuse. See [SandboxProvider.start] and [AttemptHandle.close].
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

    /**
     * Start one attempt and transfer cleanup responsibility to the caller on return.
     * If startup throws, the provider must stop admitting callbacks before propagating the
     * failure, request worker shutdown and perform the cleanup required by [AttemptHandle.close].
     * The caller receives no handle. A failed start does not rule out earlier host effects.
     */
    fun start(attempt: Attempt, port: HostPort): AttemptHandle
}

/**
 * Report a known worker cancellation as [AttemptEnd.Cancelled]. A transport exception, including
 * cancellation of a local future, leaves worker completion uncertain. It cannot undo host effects.
 */
interface AttemptHandle : AutoCloseable {
    /** Terminal means no further host calls. Report loss when execution cannot be confirmed. */
    @Throws(InterruptedException::class)
    fun await(): AttemptEnd
    /** Signal cancellation promptly. Must be thread-safe, including concurrent close and repeated stops. */
    fun requestStop()
    /**
     * Idempotently end callback admission even if [await] was interrupted. Before returning
     * or throwing, revoke access to the port even if worker shutdown fails. After that point,
     * no new [HostPort.call] may begin. Do not deliver a late reply to the guest. A host call
     * already in progress can finish after close. The host retains its resources through
     * completion and records any effects independently of the worker's state.
     */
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
