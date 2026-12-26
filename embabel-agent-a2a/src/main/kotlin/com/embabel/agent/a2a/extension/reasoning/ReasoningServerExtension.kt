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

import com.embabel.agent.a2a.server.spi.A2AExtensionRequest
import com.embabel.agent.a2a.server.spi.A2AServerExtension
import com.embabel.agent.api.event.AgentProcessCreationEvent
import com.embabel.agent.api.event.AgentProcessEvent
import com.embabel.agent.api.event.AgenticEventListener
import com.embabel.agent.api.event.LlmResponseEvent
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.ProcessOptions
import com.embabel.common.core.thinking.ThinkingResponse
import com.embabel.common.util.EmbabelObjectMapperHolder
import io.a2a.spec.AgentExtension
import io.a2a.spec.Artifact
import io.a2a.spec.Task
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.slf4j.LoggerFactory
import javax.annotation.concurrent.ThreadSafe

/** URI of version 1 of the reasoning extension. A breaking change gets a new URI. */
const val REASONING_EXTENSION_URI = "https://embabel.com/a2a/ext/reasoning/v1"

/**
 * Returns the reasoning an agent produced while handling a request: the thinking blocks of every
 * LLM call made with thinking, by the request's agent process and its child processes. Whether an
 * agent thinks, natively or through its prompt, is the agent's choice; plain calls add nothing.
 *
 * The reasoning describes the whole run. It travels in the result artifact's metadata under
 * [REASONING_EXTENSION_URI], so a client that does not know the extension reads the output as before.
 */
@ThreadSafe
internal class ReasoningServerExtension(
    private val recordings: ReasoningRecordings,
    private val objectMapperHolder: EmbabelObjectMapperHolder,
) : A2AServerExtension {

    private val logger = LoggerFactory.getLogger(ReasoningServerExtension::class.java)

    override val agentExtension: AgentExtension = AgentExtension.Builder()
        .uri(REASONING_EXTENSION_URI)
        .description("Returns the agent's reasoning with the result: the thinking of each LLM call, and of the agents it called")
        .required(false)
        .build()

    override fun activate(request: A2AExtensionRequest): A2AServerExtension.Session = Session()

    /**
     * One request's reasoning. It is also the listener of the request's agent processes: core adds
     * it to the request's process options, and the platform hands every event of those processes,
     * and of the child processes they create, to the listeners in those options. So every event it
     * receives is this request's, and no lookup is needed to record a step.
     */
    @ThreadSafe
    private inner class Session : A2AServerExtension.Session, AgenticEventListener {

        // Created by the first root process, named after its agent; child processes share it
        private val recording = AtomicReference<ReasoningRecording?>()

        // Set by close(): from then on, no process is registered
        private val closed = AtomicBoolean(false)

        override fun processOptions(options: ProcessOptions): ProcessOptions = options.withListener(this)

        override fun onProcessEvent(event: AgentProcessEvent) {
            when (event) {
                is AgentProcessCreationEvent -> register(event.agentProcess)
                is LlmResponseEvent<*> -> stepOf(event)?.let { step -> recording.get()?.addStep(step) }
                else -> Unit
            }
        }

        private fun register(process: AgentProcess) {
            if (closed.get()) return
            if (process.parentId == null) {
                recording.compareAndSet(null, ReasoningRecording(process.agent.name))
            }
            recording.get()?.let {
                recordings.register(process.id, it)
                // close() may have run between the check above and this registration: undo it,
                // so nothing registered outlives the request
                if (closed.get()) recordings.remove(it)
            }
        }

        /**
         * A step for a call made with thinking that returned blocks; null for anything else.
         * A call made with thinking publishes its [ThinkingResponse] as the event's response, or a
         * [Result] holding one for the `IfPossible` variant; a plain call publishes its bare result.
         */
        private fun stepOf(event: LlmResponseEvent<*>): ReasoningStep? {
            val thinking = when (val response = event.response) {
                is ThinkingResponse<*> -> response
                is Result<*> -> response.getOrNull() as? ThinkingResponse<*>
                else -> null
            }
            if (thinking == null || thinking.thinkingBlocks.isEmpty()) return null
            return ReasoningStep(
                action = event.request.action?.name,
                model = event.request.llmMetadata.name,
                blocks = thinking.thinkingBlocks,
            )
        }

        /** Puts the node in the result artifact, the first one, which the server always builds. */
        override fun decorate(task: Task): Task {
            val node = recording.get()?.toNode()?.copy(contextId = task.contextId, taskId = task.id) ?: return task
            val result = task.artifacts?.firstOrNull() ?: return task
            @Suppress("UNCHECKED_CAST")
            val reasoning = objectMapperHolder.get().convertValue(node, Map::class.java) as Map<String, Any>
            // Our own client drops a node over this limit, so the server does not send one:
            // the output still goes out, without the reasoning
            val size = objectMapperHolder.get().writeValueAsBytes(reasoning).size
            if (size > MAX_REMOTE_REASONING_BYTES) {
                logger.warn(
                    "Left out the reasoning of task {}: {} bytes, over the {} byte limit",
                    task.id, size, MAX_REMOTE_REASONING_BYTES,
                )
                return task
            }
            val decorated = Artifact.Builder(result)
                // Builder(result) copies everything: id, name, description and parts, the output itself.
                // Only metadata and extensions change below, so a client that does not know the
                // extension reads exactly the artifact it would have read without it.
                //
                // The reasoning is added under the extension's own URI, as the A2A spec advises for
                // extension data. Any metadata already on the artifact is kept; only that one key is
                // set, and it replaces an earlier value under the same key.
                .metadata((result.metadata() ?: emptyMap()) + (REASONING_EXTENSION_URI to reasoning))
                // The artifact's extensions list the URIs whose data it carries, so a client can
                // tell the reasoning is there without looking into the metadata. Listed once, even if
                // the task is decorated again.
                .extensions(((result.extensions() ?: emptyList()) + REASONING_EXTENSION_URI).distinct())
                .build()
            return Task.Builder(task).artifacts(listOf(decorated) + task.artifacts.drop(1)).build()
        }

        // Sets the flag before removing, and register() checks it after registering, so whichever
        // runs second cleans up
        override fun close() {
            closed.set(true)
            recording.get()?.let(recordings::remove)
        }
    }
}
