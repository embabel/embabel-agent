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
package com.embabel.agent.a2a.client.spi

import io.a2a.spec.AgentCard
import io.a2a.spec.Task

/**
 * An A2A extension on the client side. Before each call, the client asks the remote agent for this
 * extension when the agent's card declares [uri] and [activateFor] returns true; after the call it
 * hands the returned task to [onResponse]. Calls are synchronous, so both run on the calling thread.
 */
interface A2AClientExtension {

    /** The extension's URI, as remote agents declare it on their cards. */
    val uri: String

    /** Whether to ask for this extension on the call about to be made to [remoteCard]'s agent. */
    fun activateFor(remoteCard: AgentCard): Boolean

    /**
     * The task the remote agent returned, for a call that asked for this extension. A failure here
     * is logged and does not fail the call.
     */
    fun onResponse(task: Task) {
        // Nothing to do by default: an extension that only changes the request need not read the response
    }
}
