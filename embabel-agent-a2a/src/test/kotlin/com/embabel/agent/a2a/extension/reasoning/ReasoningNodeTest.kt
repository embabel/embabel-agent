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

import com.embabel.agent.api.models.OpenAiModels
import com.embabel.common.core.thinking.ThinkingBlock
import com.embabel.common.core.thinking.ThinkingOrigin
import com.embabel.common.core.thinking.ThinkingTagType
import com.embabel.common.util.EmbabelObjectMapperHolder
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** [ReasoningNode] is the wire model: it must survive a JSON round trip unchanged, children included. */
class ReasoningNodeTest {

    private val mapper = EmbabelObjectMapperHolder.createDefault().get()

    @Test
    fun `node with steps and children round trips through JSON`() {
        val node = ReasoningNode(
            agent = "endocrinology",
            contextId = "ctx-1",
            taskId = "task-1",
            steps = listOf(
                ReasoningStep(
                    seq = 0,
                    action = "assess",
                    model = OpenAiModels.GPT_61_TERRA,
                    blocks = listOf(
                        ThinkingBlock("TSH is high", ThinkingTagType.TAG, "think", ThinkingOrigin.PROMPT_EXTRACTED),
                    ),
                ),
            ),
            children = listOf(ReasoningNode(agent = "nephrology", seq = 1)),
        )
        val json = mapper.writeValueAsString(node)
        assertEquals(node, mapper.readValue(json, ReasoningNode::class.java))
    }

    @Test
    fun `missing optional fields read as defaults`() {
        val node = mapper.readValue("""{"agent":"nephrology"}""", ReasoningNode::class.java)
        assertEquals(ReasoningNode(agent = "nephrology"), node)
    }
}
