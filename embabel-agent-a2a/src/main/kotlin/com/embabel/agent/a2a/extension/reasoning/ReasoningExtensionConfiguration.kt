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
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Registers the reasoning extension when `embabel.agent.platform.a2a.extensions.reasoning.enabled`
 * is `true`. Off by default: an agent's reasoning is returned only when the application chooses to.
 * One [ReasoningExtension] provides both sides, so they share its registry.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
    prefix = "embabel.agent.platform.a2a.extensions.reasoning",
    name = ["enabled"],
    havingValue = "true",
)
class ReasoningExtensionConfiguration {

    @Bean
    fun reasoningExtension(objectMapperHolder: EmbabelObjectMapperHolder) = ReasoningExtension(objectMapperHolder)

    @Bean
    fun reasoningServerExtension(reasoning: ReasoningExtension): A2AServerExtension = reasoning.server

    @Bean
    fun reasoningClientExtension(reasoning: ReasoningExtension): A2AClientExtension = reasoning.client
}
