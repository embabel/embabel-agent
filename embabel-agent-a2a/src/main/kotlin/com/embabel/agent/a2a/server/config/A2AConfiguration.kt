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
package com.embabel.agent.a2a.server.config

import com.embabel.agent.a2a.config.A2AConfigurationProperties
import com.embabel.agent.a2a.server.AgentCardHandler
import com.embabel.agent.a2a.server.spi.A2AServerExtension
import com.embabel.agent.a2a.server.support.AutonomyA2ARequestHandler
import com.embabel.agent.a2a.server.support.EmbabelServerGoalsAgentCardHandler
import com.embabel.agent.core.AgentPlatform
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Expose AgentCardHandler objects.
 * Each will be exposed as an A2A endpoint with the path "a2a".
 */
@Configuration
@EnableConfigurationProperties(A2AConfigurationProperties::class)
class A2AConfiguration {

    @Bean
    fun defaultAgentCardHandler(
        agentPlatform: AgentPlatform,
        a2aMessageHandler: AutonomyA2ARequestHandler,
        properties: A2AConfigurationProperties,
        extensions: ObjectProvider<A2AServerExtension>,
    ): AgentCardHandler = EmbabelServerGoalsAgentCardHandler(
        path = "a2a",
        agentPlatform = agentPlatform,
        a2ARequestHandler = a2aMessageHandler,
        goalFilter = { true },
        preferredTransport = properties.server.preferredTransport,
        extensions = extensions.orderedStream().toList(),
    )
}
