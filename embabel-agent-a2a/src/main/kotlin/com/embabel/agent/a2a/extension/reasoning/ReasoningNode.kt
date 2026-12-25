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

import com.embabel.common.core.thinking.ThinkingBlock

/**
 * One LLM call's reasoning inside an agent: the thinking blocks of that call, as the agent's
 * LLM returned them. Whether they came from native thinking or from the prompt is the agent's
 * choice and is kept in each block's origin.
 *
 * @property seq the step's position in its agent's [ReasoningNode]. Steps and children are
 * numbered from one counter, starting at 0, in the order they were recorded, so comparing `seq`
 * values shows which came first, even between a step and a child. Parallel actions can make
 * that order differ from one run to the next.
 * @property action the name of the action that made the LLM call, if known
 * @property model the model that answered, if known
 * @property blocks the thinking blocks of that call
 */
data class ReasoningStep(
    val seq: Int = 0,
    val action: String? = null,
    val model: String? = null,
    val blocks: List<ThinkingBlock> = emptyList(),
)

/**
 * One agent's reasoning: its own steps, plus the nodes returned by the agents it called over A2A.
 * The tree follows the call graph.
 *
 * @property agent the name of the agent that reasoned
 * @property contextId the A2A `contextId` of the task this node answers: the identifier the A2A
 * specification uses to group related tasks and messages into one conversation. Set by the
 * server that produced the node; null when the node was not produced for an A2A task.
 * @property taskId the A2A `id` of the [Task][io.a2a.spec.Task] this node answers. Set by the
 * server that produced the node; null as for [contextId].
 * @property steps this agent's own LLM calls, in [ReasoningStep.seq] order
 * @property children the nodes returned by the agents this one called, in [seq] order
 * @property seq this node's position among its parent's steps and children, on the same counter
 * as [ReasoningStep.seq]; 0 for the root node
 */
data class ReasoningNode(
    val agent: String,
    val contextId: String? = null,
    val taskId: String? = null,
    val steps: List<ReasoningStep> = emptyList(),
    val children: List<ReasoningNode> = emptyList(),
    val seq: Int = 0,
)
