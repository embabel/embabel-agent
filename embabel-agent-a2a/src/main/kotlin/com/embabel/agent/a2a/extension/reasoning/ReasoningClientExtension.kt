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
import com.embabel.common.util.EmbabelObjectMapperHolder
import io.a2a.spec.AgentCard
import io.a2a.spec.Task
import org.slf4j.LoggerFactory
import javax.annotation.concurrent.ThreadSafe

/** Largest reasoning node, as JSON, that the server sends and the client accepts. */
internal const val MAX_REMOTE_REASONING_BYTES = 1024 * 1024

/** Deepest remote reasoning tree accepted; a node without children is one level. */
internal const val MAX_REMOTE_REASONING_DEPTH = 16

/**
 * The reasoning extension on the client. Inside a request that records reasoning, it asks a remote
 * agent that declares the extension for its reasoning, and adds the node it returns as a child of
 * the request's own. The node comes from another agent, so it is checked first: one that is not a
 * reasoning node, or is too large or too deep, is dropped with a warning. The response itself is
 * never affected.
 */
@ThreadSafe
internal class ReasoningClientExtension(
    private val recordings: ReasoningRecordings,
    private val objectMapperHolder: EmbabelObjectMapperHolder,
) : A2AClientExtension {

    private val logger = LoggerFactory.getLogger(ReasoningClientExtension::class.java)

    override val uri: String = REASONING_EXTENSION_URI

    /** Only a call made inside a request that records reasoning asks for it. */
    override fun activateFor(remoteCard: AgentCard): Boolean = recordings.forCurrentProcess() != null

    override fun onResponse(task: Task) {
        val recording = recordings.forCurrentProcess() ?: return
        val raw = task.artifacts?.firstNotNullOfOrNull { it.metadata()?.get(REASONING_EXTENSION_URI) } ?: return
        trusted(raw, task.id)?.let(recording::addChild)
    }

    /** The node, if it is a well-formed reasoning node within the limits; null, with a warning, otherwise. */
    private fun trusted(raw: Any, taskId: String?): ReasoningNode? {
        val mapper = objectMapperHolder.get()
        // Size first, so nothing is converted from an oversized value
        val size = mapper.writeValueAsBytes(raw).size
        if (size > MAX_REMOTE_REASONING_BYTES) {
            logger.warn(
                "Dropped reasoning from remote task {}: {} bytes, over the {} byte limit",
                taskId, size, MAX_REMOTE_REASONING_BYTES,
            )
            return null
        }
        val node = try {
            mapper.convertValue(raw, ReasoningNode::class.java)
        } catch (e: Exception) {
            logger.warn("Dropped reasoning from remote task {}: not a reasoning node ({})", taskId, e.message)
            return null
        }
        val depth = depthOf(node)
        if (depth > MAX_REMOTE_REASONING_DEPTH) {
            logger.warn(
                "Dropped reasoning from remote task {}: {} levels deep, over the {} level limit",
                taskId, depth, MAX_REMOTE_REASONING_DEPTH,
            )
            return null
        }
        return node
    }

    private fun depthOf(node: ReasoningNode): Int = 1 + (node.children.maxOfOrNull { depthOf(it) } ?: 0)
}
