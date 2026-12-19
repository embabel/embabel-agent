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
package com.embabel.agent.test.integration

import com.embabel.agent.api.channel.DevNullOutputChannel
import com.embabel.agent.api.common.PlatformServices
import com.embabel.common.util.EmbabelObjectMapperHolder
import com.embabel.agent.api.event.AgenticEventListener
import com.embabel.agent.core.*
import com.embabel.agent.core.expression.LogicalExpressionParser
import com.embabel.agent.core.internal.LlmOperations
import com.embabel.agent.core.support.DefaultAgentPlatform
import com.embabel.agent.core.support.InMemoryBlackboard
import com.embabel.agent.core.support.SimpleAgentProcess
import com.embabel.agent.spi.OperationScheduler
import com.embabel.agent.spi.ToolGroupResolver
import com.embabel.agent.spi.config.spring.AgentPlatformProperties.ProcessType
import com.embabel.agent.spi.support.*
import com.embabel.agent.test.common.EventSavingAgenticEventListener
import com.embabel.common.textio.template.JinjavaTemplateRenderer
import org.springframework.context.ApplicationContext
import java.util.concurrent.Executors

object IntegrationTestUtils {
    /**
     * Create a dummy agent platform for integration testing.
     * The returned instance can be used to run agents.
     */
    @JvmStatic
    @JvmOverloads
    fun dummyAgentPlatform(
        llmOperations: LlmOperations? = null,
        listener: AgenticEventListener? = null,
        toolGroupResolver: ToolGroupResolver? = null,
        logicalExpressionParser: LogicalExpressionParser = LogicalExpressionParser.EMPTY,
    ): AgentPlatform = createDummyPlatform(llmOperations, listener, toolGroupResolver, logicalExpressionParser, null)

    /** Use the application's Spring services with a controllable test LLM. */
    @JvmStatic
    @JvmName("dummyAgentPlatformWithContext")
    fun dummyAgentPlatform(
        llmOperations: LlmOperations,
        applicationContext: ApplicationContext,
    ): AgentPlatform = createDummyPlatform(llmOperations, null, null, LogicalExpressionParser.EMPTY, applicationContext)

    private fun createDummyPlatform(
        llmOperations: LlmOperations?,
        listener: AgenticEventListener?,
        toolGroupResolver: ToolGroupResolver?,
        logicalExpressionParser: LogicalExpressionParser,
        applicationContext: ApplicationContext?,
    ): AgentPlatform {
        return DefaultAgentPlatform(
            llmOperations = llmOperations ?: DummyObjectCreatingLlmOperations.LoremIpsum,
            eventListener = AgenticEventListener.from(
                listOfNotNull(
                    EventSavingAgenticEventListener(),
                    listener
                )
            ),
            toolGroupResolver = toolGroupResolver ?: RegistryToolGroupResolver("empty", emptyList()),
            name = "dummy-agent-platform",
            description = "Dummy Agent Platform for Integration Testing",
            processType = ProcessType.SIMPLE,
            asyncer = ExecutorAsyncer(Executors.newSingleThreadExecutor()),
            embabelObjectMapperHolder = EmbabelObjectMapperHolder.createDefault(),
            outputChannel = DevNullOutputChannel,
            templateRenderer = JinjavaTemplateRenderer(),
            customLogicalExpressionParser = logicalExpressionParser,
            applicationContext = applicationContext,
        )
    }

    @JvmStatic
    @JvmOverloads
    fun dummyPlatformServices(
        eventListener: AgenticEventListener? = null,
        logicalExpressionParser: LogicalExpressionParser = LogicalExpressionParser.EMPTY,
    ): PlatformServices {
        return SpringContextPlatformServices(
            agentPlatform = dummyAgentPlatform(),
            llmOperations = DummyObjectCreatingLlmOperations.LoremIpsum,
            eventListener = eventListener ?: EventSavingAgenticEventListener(),
            operationScheduler = OperationScheduler.PRONTO,
            asyncer = ExecutorAsyncer(Executors.newSingleThreadExecutor()),
            embabelObjectMapperHolder = EmbabelObjectMapperHolder.createDefault(),
            applicationContext = null,
            outputChannel = DevNullOutputChannel,
            templateRenderer = JinjavaTemplateRenderer(),
            customLogicalExpressionParser = logicalExpressionParser,
            agentProcessRepository = InMemoryAgentProcessRepository(),
        )
    }

    @JvmStatic
    fun dummyAgentProcessRunning(
        agent: Agent,
        platformServices: PlatformServices? = null,
    ): AgentProcess {
        return SimpleAgentProcess(
            id = "dummy-agent-process",
            parentId = null,
            agent = agent,
            blackboard = InMemoryBlackboard(),
            processOptions = ProcessOptions(),
            platformServices = platformServices ?: dummyPlatformServices(),
            plannerFactory = DefaultPlannerFactory,
        )
    }

    @JvmStatic
    fun dummyProcessContext(agent: Agent): ProcessContext {
        return ProcessContext(
            processOptions = ProcessOptions(),
            platformServices = dummyPlatformServices(),
            agentProcess = dummyAgentProcessRunning(agent),
            outputChannel = DevNullOutputChannel,
        )
    }

}
