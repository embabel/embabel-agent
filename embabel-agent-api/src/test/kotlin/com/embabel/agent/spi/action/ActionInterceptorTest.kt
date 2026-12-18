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
package com.embabel.agent.spi.action

import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.api.annotation.support.OneTransformerActionOnly
import com.embabel.agent.api.annotation.support.PersonWithReverseTool
import com.embabel.agent.api.channel.DevNullOutputChannel
import com.embabel.agent.core.Action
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
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ActionInterceptorTest {

    private val agent = AgentMetadataReader().createAgentMetadata(OneTransformerActionOnly()) as Agent
    private val action = agent.actions.single()

    private fun processContext(vararg interceptors: ActionInterceptor): ProcessContext {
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

        val e = assertThrows<IllegalStateException> { action.execute(pc) }

        assertEquals("rejected input", e.message)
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

    @Test
    fun `no interceptors by default`() {
        assertTrue(dummyPlatformServices().actionInterceptors().isEmpty())
    }
}
