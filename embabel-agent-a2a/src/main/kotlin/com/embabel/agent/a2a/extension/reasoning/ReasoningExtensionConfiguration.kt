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

import com.embabel.common.util.EmbabelObjectMapperHolder
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Registers the reasoning extension when `embabel.agent.platform.a2a.extensions.reasoning.enabled`
 * is `true`. Off by default: an agent's reasoning is returned only when the application chooses to.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
    prefix = "embabel.agent.platform.a2a.extensions.reasoning",
    name = ["enabled"],
    havingValue = "true",
)
class ReasoningExtensionConfiguration {

    // Internal, like the classes they create; Kotlin changes the JVM name of internal functions,
    // so each bean is named explicitly
    @Bean("reasoningRecordings")
    internal fun reasoningRecordings() = ReasoningRecordings()

    @Bean("reasoningServerExtension")
    internal fun reasoningServerExtension(
        recordings: ReasoningRecordings,
        objectMapperHolder: EmbabelObjectMapperHolder,
    ) = ReasoningServerExtension(recordings, objectMapperHolder)
}
