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
package com.embabel.agent.a2a.extension.reasoning

import com.embabel.agent.a2a.client.spi.A2AClientExtension
import com.embabel.agent.a2a.server.spi.A2AServerExtension
import com.embabel.common.util.EmbabelObjectMapperHolder

/**
 * The reasoning extension, server and client side, sharing one registry: the server side records a
 * request's reasoning, and the client side adds the reasoning of the remote agents that request
 * calls. Both sides must come from the same instance, or calls made while handling a request
 * would not find its recording.
 *
 * With Spring, setting `embabel.agent.platform.a2a.extensions.reasoning.enabled=true` registers
 * one instance and both sides as beans. Without Spring, or when building the card handler and
 * client yourself, create one instance and pass [server] to the card handler and [client] to the
 * client.
 */
class ReasoningExtension(
    objectMapperHolder: EmbabelObjectMapperHolder = EmbabelObjectMapperHolder.createDefault(),
) {
    private val recordings = ReasoningRecordings()

    /** Pass to `EmbabelServerGoalsAgentCardHandler`. */
    val server: A2AServerExtension = ReasoningServerExtension(recordings, objectMapperHolder)

    /** Pass to `EmbabelA2AClient`. */
    val client: A2AClientExtension = ReasoningClientExtension(recordings, objectMapperHolder)
}
