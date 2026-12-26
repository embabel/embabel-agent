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
import com.embabel.agent.a2a.server.spi.A2AServerExtension
import com.embabel.common.util.EmbabelObjectMapperHolder
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner

/** The reasoning extension is off unless the application turns it on. */
class ReasoningExtensionConfigurationTest {

    private val contextRunner = ApplicationContextRunner()
        .withUserConfiguration(ReasoningExtensionConfiguration::class.java)
        .withBean(EmbabelObjectMapperHolder::class.java, { EmbabelObjectMapperHolder.createDefault() })

    @Test
    fun `both sides are registered from one instance when enabled`() {
        contextRunner
            .withPropertyValues("embabel.agent.platform.a2a.extensions.reasoning.enabled=true")
            .run { context ->
                val reasoning = context.getBean(ReasoningExtension::class.java)
                assertSame(reasoning.server, context.getBean(A2AServerExtension::class.java))
                assertSame(reasoning.client, context.getBean(A2AClientExtension::class.java))
            }
    }

    @Test
    fun `extension is absent by default`() {
        contextRunner.run { context ->
            assertTrue(context.getBeansOfType(A2AServerExtension::class.java).isEmpty())
            assertTrue(context.getBeansOfType(A2AClientExtension::class.java).isEmpty())
            assertTrue(context.getBeansOfType(ReasoningExtension::class.java).isEmpty())
        }
    }
}
