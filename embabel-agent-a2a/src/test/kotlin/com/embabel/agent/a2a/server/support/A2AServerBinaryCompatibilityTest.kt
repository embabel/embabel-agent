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
package com.embabel.agent.a2a.server.support

import com.embabel.agent.a2a.server.A2ARequestHandler
import com.embabel.agent.core.AgentPlatform
import io.a2a.spec.SendStreamingMessageRequest
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Test

/**
 * Code compiled against the release before extensions calls these JVM signatures. Adding a
 * parameter with a default keeps source compatibility but changes the signature, so the
 * previous ones must still exist.
 */
class A2AServerBinaryCompatibilityTest {

    private val defaultConstructorMarker = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")

    @Test
    fun `card handler keeps its previous constructor`() {
        assertNotNull(
            EmbabelServerGoalsAgentCardHandler::class.java.getConstructor(
                String::class.java,
                AgentPlatform::class.java,
                A2ARequestHandler::class.java,
                Function1::class.java,
                String::class.java,
            )
        )
    }

    @Test
    fun `card handler keeps its previous constructor with defaults`() {
        // What a Kotlin caller that leaves out path or preferredTransport was compiled against
        assertNotNull(
            EmbabelServerGoalsAgentCardHandler::class.java.getDeclaredConstructor(
                String::class.java,
                AgentPlatform::class.java,
                A2ARequestHandler::class.java,
                Function1::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
                defaultConstructorMarker,
            )
        )
    }

    @Test
    fun `request handler keeps its previous handleMessageStream`() {
        assertNotNull(
            AutonomyA2ARequestHandler::class.java.getMethod(
                "handleMessageStream",
                SendStreamingMessageRequest::class.java,
                Any::class.java,
            )
        )
    }

    @Test
    fun `request handler keeps its previous handleMessageStream with defaults`() {
        // What a Kotlin caller that leaves out requestId was compiled against
        assertNotNull(
            AutonomyA2ARequestHandler::class.java.getDeclaredMethod(
                "handleMessageStream\$default",
                AutonomyA2ARequestHandler::class.java,
                SendStreamingMessageRequest::class.java,
                Any::class.java,
                Int::class.javaPrimitiveType,
                Any::class.java,
            )
        )
    }
}
