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
import java.util.concurrent.ConcurrentHashMap
import javax.annotation.concurrent.ThreadSafe

/**
 * Finds the recording of the request an agent process belongs to. The extension works only inside
 * an embabel agent process, so the process id is the key, and the platform's own propagation of
 * the current process is what makes the recording reachable from worker threads.
 *
 * The request's listener registers the root process and each child process it hears created,
 * against the same recording, and the request removes them when it ends. So only requests in
 * flight have entries.
 */
@ThreadSafe
internal class ReasoningRecordings {

    private val byProcessId = ConcurrentHashMap<String, ReasoningRecording>()

    fun register(processId: String, recording: ReasoningRecording) {
        byProcessId[processId] = recording
    }

    fun find(process: AgentProcess?): ReasoningRecording? =
        process?.let { byProcessId[it.id] }

    /** The recording of the agent process running on this thread, if any. */
    fun forCurrentProcess(): ReasoningRecording? = find(AgentProcess.get())

    /** Drops every process id registered to [recording]. */
    fun remove(recording: ReasoningRecording) {
        byProcessId.values.removeIf { it === recording }
    }
}
