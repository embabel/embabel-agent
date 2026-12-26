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
package com.embabel.agent.a2a.server.spi

import com.embabel.agent.core.ProcessOptions
import io.a2a.spec.AgentExtension
import io.a2a.spec.Task

/**
 * An A2A extension on the server side. Core lists [agentExtension] on the agent card, and for each
 * request that asks for its URI calls [activate], then uses the returned [Session] for that
 * request only. Core knows nothing about what an extension does.
 */
interface A2AServerExtension {

    /** The entry this extension adds to the agent card's `capabilities.extensions`. */
    val agentExtension: AgentExtension

    /** Called once per request that asked for [agentExtension]'s URI. */
    fun activate(request: A2AExtensionRequest): Session

    /**
     * The extension's hooks for a single request. Core calls [processOptions] before the agent
     * process starts, [decorate] on the finished task, and [close] when the request ends, also on
     * failure. The defaults change nothing.
     */
    interface Session : AutoCloseable {

        fun processOptions(options: ProcessOptions): ProcessOptions = options

        /**
         * The task sent back to this request. Only the response carries the change; the stored
         * task, which `tasks/get` and `tasks/resubscribe` return, does not.
         */
        fun decorate(task: Task): Task = task

        override fun close() {
            // Nothing to release by default: a session that holds nothing need not override this
        }
    }
}
