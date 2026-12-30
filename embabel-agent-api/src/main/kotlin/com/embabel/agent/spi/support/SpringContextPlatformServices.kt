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
@file:OptIn(InternalObservabilityApi::class)

package com.embabel.agent.spi.support

import com.embabel.agent.api.channel.OutputChannel
import com.embabel.agent.api.common.Asyncer
import com.embabel.agent.api.common.PlatformServices
import com.embabel.agent.api.common.autonomy.Autonomy
import com.embabel.common.util.EmbabelObjectMapperHolder
import com.embabel.agent.api.event.AgenticEventListener
import com.embabel.agent.api.event.observation.AgentInstrumentation
import com.embabel.agent.api.event.observation.InternalObservabilityApi
import com.embabel.agent.api.event.observation.NoOpAgentInstrumentation
import com.embabel.agent.core.AgentPlatform
import com.embabel.agent.core.AgentProcessRepository
import com.embabel.agent.core.PlanChecker
import com.embabel.agent.core.expression.LogicalExpressionParser
import com.embabel.agent.core.internal.LlmOperations
import com.embabel.agent.spi.OperationScheduler
import com.embabel.agent.spi.config.spring.AgentPlatformProperties
import com.embabel.agent.spi.expression.spel.SpelLogicalExpressionParser
import com.embabel.chat.ConversationFactoryProvider
import com.embabel.common.ai.model.DecisionServiceRegistry
import com.embabel.common.ai.model.ModelProvider
import com.embabel.common.textio.template.TemplateRenderer
import tools.jackson.databind.ObjectMapper
import org.springframework.beans.factory.getBean
import org.springframework.beans.factory.getBeanProvider
import org.springframework.beans.factory.getBeansOfType
import org.springframework.context.ApplicationContext

/**
 * Uses Spring ApplicationContext to resolve some beans for platform services.
 * If a custom LogicalExpressionParser is provided, it will be used,
 * otherwise all LogicalExpressionParsers in the context will be combined.
 * A SpelLogicalExpressionParser will be added if not already present.
 */
data class SpringContextPlatformServices(
    override val agentPlatform: AgentPlatform,
    override val llmOperations: LlmOperations,
    override val eventListener: AgenticEventListener,
    override val operationScheduler: OperationScheduler,
    override val agentProcessRepository: AgentProcessRepository,
    override val asyncer: Asyncer,
    private val embabelObjectMapperHolder: EmbabelObjectMapperHolder,
    override val outputChannel: OutputChannel,
    override val templateRenderer: TemplateRenderer,
    val customLogicalExpressionParser: LogicalExpressionParser? = null,
    private val applicationContext: ApplicationContext?,
) : PlatformServices {

    override val objectMapper: ObjectMapper = embabelObjectMapperHolder.get()

    override val logicalExpressionParser = customLogicalExpressionParser ?: run {
        val parsers = buildList {
            val contextParsers = applicationContext?.getBeansOfType<LogicalExpressionParser>()?.values ?: emptyList()
            addAll(contextParsers)
            if (!contextParsers.any { it is SpelLogicalExpressionParser }) {
                add(SpelLogicalExpressionParser())
            }
        }
        LogicalExpressionParser.of(*parsers.toTypedArray())
    }

    /**
     * Resolves the [AgentInstrumentation] bean, else [NoOpAgentInstrumentation]. Only the
     * observability module contributes a real adapter, so when that module is absent (or disabled)
     * the core creates no span — without ever reading an ambient `ObservationRegistry`. Resolved
     * lazily, like [observationRegistry], to avoid touching the context at construction time.
     */
    override val instrumentation: AgentInstrumentation by lazy {
        applicationContext
            ?.getBeanProvider<AgentInstrumentation>()
            ?.getIfUnique { NoOpAgentInstrumentation }
            ?: NoOpAgentInstrumentation
    }

    /**
     * The context's [DecisionServiceRegistry] bean, else the empty registry. Resolved on first use,
     * like [instrumentation], so construction does not touch the context.
     */
    private val decisionServiceRegistry: DecisionServiceRegistry by lazy {
        applicationContext
            ?.getBeanProvider<DecisionServiceRegistry>()
            ?.getIfAvailable { DecisionServiceRegistry.empty() }
            ?: DecisionServiceRegistry.empty()
    }

    override fun decisionServices(): DecisionServiceRegistry = decisionServiceRegistry

    /**
     * The checkers of the context's [PlanCheckerRegistry], else none. Resolved on first use,
     * like [decisionServiceRegistry].
     */
    private val planCheckers: List<PlanChecker> by lazy {
        applicationContext
            ?.getBeanProvider<PlanCheckerRegistry>()
            ?.getIfAvailable()
            ?.planCheckers
            ?: emptyList()
    }

    override fun planCheckers(): List<PlanChecker> = planCheckers

    override fun withEventListener(agenticEventListener: AgenticEventListener): PlatformServices {
        return copy(
            eventListener = AgenticEventListener.of(eventListener, agenticEventListener)
        )
    }

    // We get this from the context because of circular dependencies
    override fun autonomy(): Autonomy {
        return requireNotNull(applicationContext) {
            "Application context is not available, cannot retrieve Autonomy bean."
        }.getBean<Autonomy>()
    }

    override fun modelProvider(): ModelProvider {
        return requireNotNull(applicationContext) {
            "Application context is not available, cannot retrieve ModelProvider bean."
        }.getBean<ModelProvider>()
    }

    override fun conversationFactoryProvider(): ConversationFactoryProvider {
        return requireNotNull(applicationContext) {
            "Application context is not available, cannot retrieve ConversationFactoryProvider bean."
        }.getBean<ConversationFactoryProvider>()
    }

    /**
     * Looks up [AgentPlatformProperties] from the Spring context and returns its
     * [AgentPlatformProperties.ActionQosProperties].
     *
     * This follows the same lazy-lookup pattern used by [autonomy] and [modelProvider]
     * to avoid circular dependency issues at construction time.
     *
     * Falls back to a default (all-null) [AgentPlatformProperties.ActionQosProperties]
     * when no application context is available (e.g. in unit tests) or when
     * [AgentPlatformProperties] is not registered in the context, which preserves
     * pre-fix behaviour: actions receive [com.embabel.agent.core.ActionQos] defaults.
     *
     * Uses [getBeansOfType] rather than [getBean] so that a missing bean produces an
     * empty map instead of throwing [org.springframework.beans.factory.NoSuchBeanDefinitionException].
     */
    override fun actionQosProperties(): AgentPlatformProperties.ActionQosProperties =
        applicationContext
            ?.getBeansOfType<AgentPlatformProperties>()
            ?.values
            ?.firstOrNull()
            ?.actionQos
            ?: AgentPlatformProperties.ActionQosProperties()

}
