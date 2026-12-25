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

import javax.annotation.concurrent.GuardedBy
import javax.annotation.concurrent.ThreadSafe

/**
 * The reasoning of one inbound request, while it runs. Parallel actions add to it from several
 * threads, so every change and every read holds the lock: steps and children get their number
 * and their place in the list together, and both lists stay in [ReasoningNode.seq] order.
 */
@ThreadSafe
internal class ReasoningRecording(val agent: String) {

    @GuardedBy("this")
    private var nextSeq = 0

    @GuardedBy("this")
    private val steps = mutableListOf<ReasoningStep>()

    @GuardedBy("this")
    private val children = mutableListOf<ReasoningNode>()

    @Synchronized
    fun addStep(step: ReasoningStep) {
        steps += step.copy(seq = nextSeq++)
    }

    @Synchronized
    fun addChild(child: ReasoningNode) {
        children += child.copy(seq = nextSeq++)
    }

    /** The node so far, or null when nothing was recorded. */
    @Synchronized
    fun toNode(): ReasoningNode? =
        if (steps.isEmpty() && children.isEmpty()) null
        else ReasoningNode(agent = agent, steps = steps.toList(), children = children.toList())
}
