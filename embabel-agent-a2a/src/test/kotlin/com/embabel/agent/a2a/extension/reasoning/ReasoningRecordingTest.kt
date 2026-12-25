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

import com.embabel.agent.spi.support.ExecutorAsyncer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.util.concurrent.Executors

/**
 * One request's recording. Steps and children are numbered from one counter, so a reader can tell
 * which came first. Parallel actions write to the same recording from several threads.
 */
class ReasoningRecordingTest {

    @Test
    fun `steps and children share one sequence in arrival order`() {
        val recording = ReasoningRecording("endocrinology")
        recording.addStep(ReasoningStep(action = "assess"))
        recording.addChild(ReasoningNode(agent = "nephrology"))
        recording.addStep(ReasoningStep(action = "recommend"))

        val node = recording.toNode()!!
        assertEquals("endocrinology", node.agent)
        assertEquals(listOf(0, 2), node.steps.map { it.seq })
        assertEquals(listOf("assess", "recommend"), node.steps.map { it.action })
        assertEquals(1, node.children.single().seq)
    }

    @Test
    fun `empty recording gives no node`() {
        assertNull(ReasoningRecording("nephrology").toNode())
    }

    @Test
    fun `children alone make a node`() {
        val recording = ReasoningRecording("physician")
        recording.addChild(ReasoningNode(agent = "endocrinology"))
        assertEquals(1, recording.toNode()!!.children.size)
    }

    @Test
    fun `concurrent writers lose nothing and every seq is unique`() {
        val writes = 1_600
        val recording = ReasoningRecording("endocrinology")

        Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            ExecutorAsyncer(executor).parallelMap((0 until writes).toList(), maxConcurrency = writes) { i ->
                if (i % 2 == 0) recording.addStep(ReasoningStep(action = "step-$i"))
                else recording.addChild(ReasoningNode(agent = "child-$i"))
            }
        }

        val node = recording.toNode()!!
        val seqs = node.steps.map { it.seq } + node.children.map { it.seq }
        assertEquals((0 until writes).toList(), seqs.sorted())
        assertEquals(node.steps.map { it.seq }.sorted(), node.steps.map { it.seq })
        assertEquals(node.children.map { it.seq }.sorted(), node.children.map { it.seq })
    }
}
