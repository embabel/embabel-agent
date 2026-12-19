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
package com.embabel.agent.api.codemode

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.CodeModeScope
import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.api.annotation.support.SupervisorAction
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.api.common.PlannerType
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.spi.codemode.CodeModeProvider
import com.embabel.agent.spi.codemode.CodeModeRequest
import com.embabel.agent.test.integration.IntegrationTestUtils
import com.embabel.agent.test.integration.ScriptedLlmOperations
import com.embabel.agent.test.unit.FakeOperationContext
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.context.support.GenericApplicationContext
import kotlin.reflect.KFunction
import com.embabel.agent.core.Agent as RegisteredAgent

class OperationContextCodeModeTest {

    interface CatalogFind
    interface CatalogEdit
    interface CatalogCheck

    data class Report(val text: String)

    @Agent(description = "Review a request", scan = false)
    @CodeModeScope(CatalogFind::class, CatalogEdit::class, actions = ["route"], agents = ["support", "billing"])
    class Reviewer {
        lateinit var received: OperationContext

        @Action
        @CodeModeScope(CatalogFind::class, agents = ["support"])
        @AchievesGoal(description = "Return a review")
        fun review(request: UserInput, context: OperationContext): Report {
            received = context
            return context.codeMode().createObject<Report>(request.content)
        }
    }

    data class Note(val text: String)

    @Agent(description = "Supervise a review", planner = PlannerType.SUPERVISOR, scan = false)
    @CodeModeScope(CatalogFind::class, CatalogCheck::class)
    class SupervisedReview {
        @Action
        @CodeModeScope(CatalogFind::class)
        fun collect(input: UserInput, context: OperationContext) =
            Note(context.codeMode().createObject<Report>(input.content).text)

        @Action
        @CodeModeScope(CatalogCheck::class)
        @AchievesGoal(description = "Complete the review")
        fun finish(note: Note, context: OperationContext): Report =
            context.codeMode().createObject<Report>(note.text)
    }

    @Test
    fun `supervisor tool and goal keep their distinct registered scopes`() {
        val agent = AgentMetadataReader().createAgentMetadata(SupervisedReview()) as RegisteredAgent
        val supervisor = agent.actions.single() as SupervisorAction
        val provider = RecordingCodeModeProvider(Report("approved"))
        val model = ScriptedLlmOperations().callTool("collect").respond("Collected")
        GenericApplicationContext().use { spring ->
            spring.beanFactory.registerSingleton("environment", provider)
            spring.refresh()
            val platform = IntegrationTestUtils.dummyAgentPlatform(model, spring)
            platform.runAgentFrom(agent, ProcessOptions(plannerType = PlannerType.SUPERVISOR),
                mapOf("it" to UserInput("Review this")))
        }
        assertEquals("collect", model.toolCallsMade.single().toolName)
        assertEquals(listOf(setOf(CatalogFind::class.java), setOf(CatalogCheck::class.java)),
            provider.invocations.map { requireNotNull(it.second).serviceTypes })
        supervisor.registeredChildren.zip(provider.invocations).forEach { (action, call) ->
            assertSame(action, call.first.operation)
            assertSame(action.codeModeScope, call.second)
        }
        val other = AgentMetadataReader().createAgentMetadata(SupervisedReview()) as RegisteredAgent
        val sameName = (other.actions.single() as SupervisorAction).toolActions.single()
        val tool = supervisor.toolActions.single()
        val duplicate = agent.copy(actions = listOf(supervisor, tool))
        assertThrows<IllegalArgumentException> { FakeOperationContext.withCodeMode(agent, sameName, provider).codeMode() }
        assertThrows<IllegalArgumentException> { FakeOperationContext.withCodeMode(duplicate, tool, provider).codeMode() }
        assertEquals(2, provider.invocations.size)
    }

    private fun registered(bean: Reviewer = Reviewer()) =
        AgentMetadataReader().createAgentMetadata(bean) as RegisteredAgent

    @Test
    fun `the native call passes the executing context and exact registered method selection`() {
        val reviewer = Reviewer()
        val agent = registered(reviewer)
        val action = agent.actions.single()
        val provider = RecordingCodeModeProvider(Report("approved"))
        GenericApplicationContext().use { spring ->
            spring.beanFactory.registerSingleton("environment", provider)
            spring.refresh()
            val platform = IntegrationTestUtils.dummyAgentPlatform(ScriptedLlmOperations(), spring)
            val process = platform.createAgentProcessFrom(agent, ProcessOptions.DEFAULT, UserInput("Review this"))
            assertEquals(Report("approved"), process.run().resultOfType(Report::class.java))
        }
        val (context, scope) = provider.invocations.single()
        assertSame(reviewer.received, context)
        assertSame(action, context.operation)
        assertSame(action.codeModeScope, scope)
        assertEquals(setOf(CatalogFind::class.java), requireNotNull(scope).serviceTypes)
        assertEquals(setOf("support"), scope.agents)
        assertTrue(scope.actions.isEmpty())
        assertEquals(listOf("Review this" to Report::class.java), provider.requests)
    }

    @Test
    fun `a registered Action cannot use code mode without a configured provider`() {
        val agent = registered()
        val context = FakeOperationContext(agent, operation = agent.actions.single())
        val failure = assertThrows<IllegalStateException> { context.codeMode() }
        assertTrue(failure.message.orEmpty().contains("CodeModeProvider"))
    }

    @Test
    fun `a matching name cannot substitute for a unique registered Action instance`() {
        val agent = registered()
        val action = agent.actions.single()
        val other = registered().actions.single()
        assertEquals(action.name, other.name)
        assertNotSame(action, other)
        val provider = RecordingCodeModeProvider(Report("must not run"))
        for (owner in listOf(agent.copy(actions = listOf(other)), agent.copy(actions = listOf(action, other)))) {
            val context = FakeOperationContext.withCodeMode(owner, action, provider)
            assertThrows<IllegalArgumentException> { context.codeMode() }
        }
        assertTrue(provider.invocations.isEmpty())
    }
}

/** An API-only provider. No author, worker or sandbox implementation is needed to test dispatch. */
class RecordingCodeModeProvider(private val answer: Any) : CodeModeProvider {
    val invocations = mutableListOf<Pair<OperationContext, CodeModeSelection?>>()
    val requests = mutableListOf<Pair<String, Class<*>>>()

    override fun invocation(request: CodeModeRequest): CodeMode {
        invocations.add(request.context to request.scope)
        return object : CodeMode() {
            override fun withServices(vararg services: Any) = error("Unexpected selection")
            override fun withViews(vararg types: Class<*>) = error("Unexpected selection")
            override fun withOperations(vararg methods: KFunction<*>) = error("Unexpected selection")
            override fun withActions(vararg actions: String) = error("Unexpected selection")
            override fun withAgents(vararg agents: String) = error("Unexpected selection")
            override fun withAllApproved() = error("Unexpected selection")
            override fun transactional() = error("Unexpected transaction")

            override fun <O : Any> createObject(task: String, output: Class<O>): O {
                requests.add(task to output)
                return output.cast(answer)
            }

            override fun <O : Any> run(
                task: String,
                output: Class<O>,
                assessment: ResultAssessment<O>,
            ): CodeModeOutcome<O> {
                val result = assessment.assess(createObject(task, output), emptyList())
                check(result is Assessment.Supported)
                return object : CodeModeOutcome<O> {
                    override val status = Status.ACCEPTED
                    override val value = result.value
                    override val program = null
                    override val gaps = result.gaps
                    override val receipts = emptyList<Receipt>()
                }
            }
        }
    }
}
