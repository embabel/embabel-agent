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
package com.embabel.agent.api.action

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.api.annotation.support.OneTransformerActionOnly
import com.embabel.agent.api.annotation.support.PersonWithReverseTool
import com.embabel.agent.api.channel.DevNullOutputChannel
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.core.Action
import com.embabel.agent.core.ActionException
import com.embabel.agent.core.ActionQos
import com.embabel.agent.core.ActionStatusCode
import com.embabel.agent.core.Agent
import com.embabel.agent.core.IoBinding
import com.embabel.agent.core.ProcessContext
import com.embabel.agent.core.ReplanRequestedException
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.test.integration.IntegrationTestUtils.dummyAgentProcessRunning
import com.embabel.agent.test.integration.IntegrationTestUtils.dummyPlatformServices
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ActionInterceptorTest {

    private val agent = AgentMetadataReader().createAgentMetadata(OneTransformerActionOnly()) as Agent
    private val action = agent.actions.single()

    private fun processContext(vararg interceptors: ActionInterceptor): ProcessContext =
        processContext(agent, *interceptors)

    private fun processContext(agent: Agent, vararg interceptors: ActionInterceptor): ProcessContext {
        val platformServices = dummyPlatformServices(actionInterceptors = interceptors.toList())
        val processContext = ProcessContext(
            platformServices = platformServices,
            agentProcess = dummyAgentProcessRunning(agent, platformServices),
            outputChannel = DevNullOutputChannel,
        )
        processContext.agentProcess.bind(IoBinding.DEFAULT_BINDING, UserInput("John Doe"))
        return processContext
    }

    private class RecordingInterceptor(
        private val id: String,
        private val calls: MutableList<String>,
    ) : ActionInterceptor {

        var before: ActionInterceptionContext? = null
        var output: Any? = null
        var outputOnBlackboardInAfter: Boolean? = null

        override fun beforeAction(context: ActionInterceptionContext) {
            calls += "$id.before"
            before = context
        }

        override fun afterAction(context: ActionInterceptionContext, output: Any?) {
            calls += "$id.after"
            this.output = output
            outputOnBlackboardInAfter = context.blackboard.objects.any { it is PersonWithReverseTool }
        }
    }

    @Test
    fun `interceptors see inputs and output before the output is bound`() {
        val calls = mutableListOf<String>()
        val first = RecordingInterceptor("first", calls)
        val second = RecordingInterceptor("second", calls)
        val pc = processContext(first, second)

        val status = action.execute(pc)

        assertEquals(ActionStatusCode.SUCCEEDED, status.status)
        assertEquals(listOf("first.before", "second.before", "first.after", "second.after"), calls)
        val context = first.before!!
        assertSame(action, context.action)
        assertEquals(listOf("John Doe"), context.inputs.map { (it as UserInput).content })
        assertSame(pc.agentProcess, context.agentProcess)
        assertEquals(PersonWithReverseTool("John Doe"), first.output)
        assertEquals(false, first.outputOnBlackboardInAfter)
        assertEquals(PersonWithReverseTool("John Doe"), pc.blackboard.lastResult())
    }

    @Test
    fun `interceptor that does not apply is not called`() {
        val calls = mutableListOf<String>()
        val skipped = object : ActionInterceptor {
            override fun appliesTo(action: Action) = false
            override fun beforeAction(context: ActionInterceptionContext) {
                calls += "before"
            }

            override fun afterAction(context: ActionInterceptionContext, output: Any?) {
                calls += "after"
            }
        }

        val status = action.execute(processContext(skipped))

        assertEquals(ActionStatusCode.SUCCEEDED, status.status)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `throwing in beforeAction stops the action`() {
        val calls = mutableListOf<String>()
        val stopping = object : ActionInterceptor {
            override fun beforeAction(context: ActionInterceptionContext) {
                throw IllegalStateException("rejected input")
            }
        }
        val later = RecordingInterceptor("later", calls)
        val pc = processContext(stopping, later)

        val e = assertThrows<ActionInterceptorException> { action.execute(pc) }

        assertEquals("rejected input", e.cause?.message)
        assertTrue(calls.isEmpty(), "Later interceptors and the action must not run")
        assertNull(pc.blackboard.objects.firstOrNull { it is PersonWithReverseTool })
    }

    @Test
    fun `replan requested in afterAction keeps the output off the blackboard`() {
        val replanning = object : ActionInterceptor {
            override fun afterAction(context: ActionInterceptionContext, output: Any?) {
                throw ReplanRequestedException("rejected output")
            }
        }
        val pc = processContext(replanning)

        assertThrows<ReplanRequestedException> { action.execute(pc) }

        assertNull(pc.blackboard.objects.firstOrNull { it is PersonWithReverseTool })
    }

    /**
     * Runs the action the way the agent process does: inside the action's QoS retry,
     * with [attempts] attempts and no wait between them.
     */
    private fun executeWithRetry(action: Action, pc: ProcessContext, attempts: Int = 3) =
        ActionQos(maxAttempts = attempts, backoffMillis = 1, backoffMultiplier = 1.1, backoffMaxInterval = 2)
            .retryTemplate("test-${action.name}")
            .execute<Any, Throwable> { action.execute(pc) }

    @Nested
    inner class FailureAndRetry {

        private val counting = CountingAgent()
        private val countingAgent = AgentMetadataReader().createAgentMetadata(counting) as Agent
        private val countingAction = countingAgent.actions.single()

        @Test
        fun `a failing beforeAction is not retried and the method does not run`() {
            val calls = mutableListOf<String>()
            val failing = object : ActionInterceptor {
                override fun beforeAction(context: ActionInterceptionContext) {
                    calls += "before"
                    throw RuntimeException("interceptor down")
                }
            }
            val pc = processContext(countingAgent, failing)

            val e = assertThrows<ActionInterceptorException> { executeWithRetry(countingAction, pc) }

            assertEquals("interceptor down", e.cause?.message)
            assertEquals(listOf("before"), calls, "called once, not once per attempt")
            assertEquals(0, counting.runs)
        }

        @Test
        fun `a failing appliesTo is not retried and the method does not run`() {
            var checks = 0
            val failing = object : ActionInterceptor {
                override fun appliesTo(action: Action): Boolean {
                    checks++
                    throw RuntimeException("interceptor down")
                }
            }
            val pc = processContext(countingAgent, failing)

            val e = assertThrows<ActionInterceptorException> { executeWithRetry(countingAction, pc) }

            assertEquals("interceptor down", e.cause?.message)
            assertEquals(1, checks, "called once, not once per attempt")
            assertEquals(0, counting.runs)
        }

        @Test
        fun `a failing afterAction does not run the method again and the output is not bound`() {
            val failing = object : ActionInterceptor {
                override fun afterAction(context: ActionInterceptionContext, output: Any?) {
                    throw RuntimeException("interceptor down")
                }
            }
            val pc = processContext(countingAgent, failing)

            assertThrows<ActionInterceptorException> { executeWithRetry(countingAction, pc) }

            assertEquals(1, counting.runs, "the action method must not run a second time")
            assertNull(pc.blackboard.objects.firstOrNull { it is PersonWithReverseTool })
        }

        @Test
        fun `when the method throws, afterAction is not called`() {
            counting.failFirst = 1
            val calls = mutableListOf<String>()
            val pc = processContext(countingAgent, RecordingInterceptor("rec", calls))

            assertThrows<ActionException.Transient> { countingAction.execute(pc) }

            assertEquals(listOf("rec.before"), calls)
        }

        @Test
        fun `on a QoS retry of the method, interceptors run once per attempt`() {
            counting.failFirst = 1
            val calls = mutableListOf<String>()
            val pc = processContext(countingAgent, RecordingInterceptor("rec", calls))

            executeWithRetry(countingAction, pc)

            assertEquals(2, counting.runs)
            assertEquals(listOf("rec.before", "rec.before", "rec.after"), calls)
            assertEquals(PersonWithReverseTool("John Doe"), pc.blackboard.lastResult())
        }

        @Test
        fun `a non-retryable or control-flow exception from an interceptor is passed through as is`() {
            val permanent = ActionException.Permanent("bad input")
            val failing = object : ActionInterceptor {
                override fun beforeAction(context: ActionInterceptionContext) = throw permanent
            }

            val e = assertThrows<ActionException.Permanent> { countingAction.execute(processContext(countingAgent, failing)) }

            assertSame(permanent, e)
            assertEquals(0, counting.runs)
        }
    }

    @Test
    fun `inputs are the domain inputs only, not framework parameters like OperationContext`() {
        val withContext = AgentMetadataReader().createAgentMetadata(WithOperationContext()) as Agent
        val rec = RecordingInterceptor("rec", mutableListOf())
        val pc = processContext(withContext, rec)
        val userInput = pc.blackboard.objects.filterIsInstance<UserInput>().single()

        withContext.actions.single().execute(pc)

        val inputs = rec.before!!.inputs
        assertEquals(1, inputs.size)
        assertSame(userInput, inputs.single(), "the same object as on the blackboard, not a copy")
    }

    @Test
    fun `no interceptors by default`() {
        assertTrue(dummyPlatformServices().actionInterceptors().isEmpty())
    }
}

@com.embabel.agent.api.annotation.Agent(description = "counts runs of its action; can fail the first runs")
class CountingAgent {

    var runs = 0
    var failFirst = 0

    @AchievesGoal(description = "person")
    @com.embabel.agent.api.annotation.Action
    fun toPerson(userInput: UserInput): PersonWithReverseTool {
        runs++
        if (runs <= failFirst) throw ActionException.Transient("flaky")
        return PersonWithReverseTool(userInput.content)
    }
}

@com.embabel.agent.api.annotation.Agent(description = "action that also takes an OperationContext")
class WithOperationContext {

    @AchievesGoal(description = "person")
    @com.embabel.agent.api.annotation.Action
    fun toPerson(userInput: UserInput, context: OperationContext): PersonWithReverseTool =
        PersonWithReverseTool(userInput.content)
}
