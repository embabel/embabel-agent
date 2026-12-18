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
package com.embabel.agent.codemode.prototype.usecases

import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.createCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

/** What the stand-in guest does next. */
sealed interface GuestStep {

    /** The guest asks the host for something and waits. */
    data class Calls(val operation: String, val arguments: Map<String, Any?>) : GuestStep

    /** The guest finished and handed back a value. */
    data class Returns(val value: Any?) : GuestStep

    /** The guest finished and handed back nothing. */
    data object ReturnsUnit : GuestStep

    /** The guest stopped with an error of its own. */
    data class Faults(val message: String) : GuestStep
}

/** Thrown inside the stand-in when the host answers a call with a fault instead of data. */
class GuestFault(message: String) : RuntimeException(message)

/** What a stand-in body can do: ask the host for something. */
class GuestScope internal constructor(private val guest: ScriptedGuest) {

    /**
     * Ask the host to run [operation]. Returns the data the host released,
     * or throws [GuestFault] if the host answered with a fault. A guest may catch that.
     */
    suspend fun call(operation: String, arguments: Map<String, Any?>): Any? =
        guest.suspendOn(GuestStep.Calls(operation, arguments))
}

typealias GuestBody = suspend GuestScope.(arguments: Map<String, Any?>) -> Any?

/**
 * Plays the part of a guest program in the examples.
 *
 * This is a test double and nothing more. It never reads program text, isolates nothing
 * and limits nothing. Its one job is to make a canned body pause at every host call,
 * so each mock can show its own way of carrying that call to the host and the answer back.
 * It runs on the caller's thread, one step at a time.
 */
class ScriptedGuest(private val body: GuestBody) {

    private var next: GuestStep? = null
    private var waiting: Continuation<Any?>? = null

    /** Hand the guest its entry arguments and run it to its first call or its end. */
    fun start(arguments: Map<String, Any?>): GuestStep {
        val scope = GuestScope(this)
        val finished = Continuation<Any?>(EmptyCoroutineContext) { outcome ->
            next = outcome.fold(
                onSuccess = { if (it === Unit) GuestStep.ReturnsUnit else GuestStep.Returns(it) },
                onFailure = { GuestStep.Faults(it.message ?: it.toString()) },
            )
        }
        suspend { scope.body(arguments) }.createCoroutine(finished).resume(Unit)
        return next!!
    }

    /** Answer the guest's pending call with data and run it to its next call or its end. */
    fun answer(data: Any?): GuestStep {
        val continuation = takeWaiting()
        continuation.resume(data)
        return next!!
    }

    /** Answer the guest's pending call with a fault and run it to its next call or its end. */
    fun answerWithFault(message: String): GuestStep {
        val continuation = takeWaiting()
        continuation.resumeWithException(GuestFault(message))
        return next!!
    }

    internal suspend fun suspendOn(call: GuestStep.Calls): Any? = suspendCoroutine { continuation ->
        waiting = continuation
        next = call
    }

    private fun takeWaiting(): Continuation<Any?> {
        val continuation = waiting ?: error("The guest is not waiting on a call")
        waiting = null
        return continuation
    }
}
