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

import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.AgentProcess.Companion.withCurrent
import com.embabel.agent.spi.support.ExecutorAsyncer
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import java.util.concurrent.Executors

/**
 * The registry finds the recording of the request an agent process belongs to (assumption A1).
 * An entry exists only between registration and removal.
 */
class ReasoningRecordingsTest {

    private val registry = ReasoningRecordings()

    private fun process(id: String, parentId: String? = null): AgentProcess = mockk {
        every { this@mockk.id } returns id
        every { this@mockk.parentId } returns parentId
    }

    @Test
    fun `registered process finds its recording`() {
        val recording = ReasoningRecording("endocrinology")
        registry.register("p1", recording)
        assertSame(recording, registry.find(process("p1")))
    }

    @Test
    fun `child process registered with the same recording finds it`() {
        val recording = ReasoningRecording("endocrinology")
        registry.register("p1", recording)
        registry.register("p1 >> c1", recording)
        assertSame(recording, registry.find(process("p1 >> c1", parentId = "p1")))
    }

    @Test
    fun `unknown or absent process finds nothing`() {
        assertNull(registry.find(process("p9")))
        assertNull(registry.find(null))
    }

    @Test
    fun `finds the recording of the agent process running on this thread`() {
        val recording = ReasoningRecording("endocrinology")
        registry.register("p1", recording)
        val found = process("p1").withCurrent { registry.forCurrentProcess() }
        assertSame(recording, found)
    }

    @Test
    fun `finds nothing when no agent process is running`() {
        registry.register("p1", ReasoningRecording("endocrinology"))
        assertNull(registry.forCurrentProcess())
    }

    @Test
    fun `finds the caller's recording from an asyncer worker thread`() {
        val recording = ReasoningRecording("endocrinology")
        registry.register("p1", recording)

        val found = Executors.newVirtualThreadPerTaskExecutor().use { executor ->
            process("p1").withCurrent {
                ExecutorAsyncer(executor).async { registry.forCurrentProcess() }.join()
            }
        }
        assertSame(recording, found)
    }

    @Test
    fun `remove drops every id of that recording and keeps others`() {
        val mine = ReasoningRecording("endocrinology")
        val other = ReasoningRecording("nephrology")
        registry.register("p1", mine)
        registry.register("p1 >> c1", mine)
        registry.register("p2", other)

        registry.remove(mine)

        assertNull(registry.find(process("p1")))
        assertNull(registry.find(process("p1 >> c1")))
        assertSame(other, registry.find(process("p2")))
    }
}
