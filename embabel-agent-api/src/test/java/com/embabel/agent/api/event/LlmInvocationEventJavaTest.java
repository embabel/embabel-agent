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
package com.embabel.agent.api.event;

import com.embabel.agent.core.AgentProcess;
import com.embabel.agent.core.LlmInvocation;
import com.embabel.agent.core.Usage;
import com.embabel.chat.AssistantMessage;
import com.embabel.common.ai.model.LlmMetadata;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;

/**
 * Java-facing contract for {@link LlmInvocationEvent}: the constructor without a reply stays
 * callable, and the reply and iteration read as plain nullable values.
 */
class LlmInvocationEventJavaTest {

    private final AgentProcess agentProcess = mock(AgentProcess.class);

    private final LlmInvocation invocation = new LlmInvocation(
            mock(LlmMetadata.class), new Usage(10, 5, null), "test-agent", Instant.now(), Duration.ZERO);

    @Test
    void constructorWithoutReplyLeavesReplyAndIterationNull() {
        var event = new LlmInvocationEvent(agentProcess, invocation, "interaction-1");

        assertSame(invocation, event.getInvocation());
        assertNull(event.getReply());
        assertNull(event.getIteration());
    }

    @Test
    void constructorWithReplyAndIterationExposesBoth() {
        var reply = new AssistantMessage("the answer");

        var event = new LlmInvocationEvent(agentProcess, invocation, "interaction-1", reply, 2);

        assertSame(reply, event.getReply());
        assertEquals(2, event.getIteration());
    }
}
