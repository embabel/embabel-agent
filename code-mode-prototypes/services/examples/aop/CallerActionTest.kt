package com.embabel.agent.codemode.prototype.services.aop

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.api.CallbackThread
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.CodeModeRead
import com.embabel.agent.codemode.prototype.services.api.ProgrammingEnvironment
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.usecases.FlowLog
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.test.integration.IntegrationTestUtils
import com.embabel.agent.test.integration.ScriptedLlmOperations
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.context.support.GenericApplicationContext
import java.util.concurrent.CopyOnWriteArrayList
import com.embabel.agent.core.Agent as CoreAgent

/** Only a count crosses the wire. The process and thread references stay in the host. */
class ProcessWitness {
    val samples = CopyOnWriteArrayList<Pair<Thread, Any?>>()

    @CodeModeRead
    fun sample(): Int {
        samples.add(Thread.currentThread() to AgentProcess.get())
        return samples.size
    }
}

data class WitnessResult(val samples: Int)

@Agent(description = "Observe the current process inside a code mode Action")
class WitnessAgent(private val witness: ProcessWitness) {
    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Return the number of host observations")
    fun compare(task: UserInput, context: OperationContext): WitnessResult {
        witness.sample()
        return WitnessResult(context.codeMode().withServices(witness).createObject<Int>(task.content))
    }
}

class CallerActionTest {
    @Test fun local() = compare(RhinoProvider())

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    fun remote() = compare(RemoteProvider())

    private fun compare(provider: SandboxProvider) {
        val log = FlowLog("process/${provider.profile.name}")
        for (mode in CallbackThread.entries) {
            val witness = ProcessWitness()
            val sandbox = when (mode) {
                CallbackThread.CALLER -> ServiceSandbox(provider)
                CallbackThread.PROVIDER -> ServiceSandbox(provider, mode)
            }
            val agent = WitnessAgent(witness)
            assertFalse(agent.javaClass.methods.any { it.name == "getSandbox" })
            val metadata = AgentMetadataReader().createAgentMetadata(agent) as CoreAgent
            val draft = Draft("function main(input) { processWitness.sample(); return processWitness.sample(); }")
            val process = GenericApplicationContext().use { spring ->
                val environment = ProgrammingEnvironment(sandbox) { ServiceCatalog.of(witness) }
                spring.beanFactory.registerSingleton("environment", environment)
                spring.refresh()
                val model = ScriptedLlmOperations().returnObject(draft)
                val platform = IntegrationTestUtils.dummyAgentPlatform(model, spring)
                platform.createAgentProcess(metadata, ProcessOptions.DEFAULT,
                    mapOf("task" to UserInput("Record two observations"))).also {
                    assertEquals(3, it.run().resultOfType(WitnessResult::class.java).samples)
                }
            }
            val (owner, direct) = witness.samples.first()
            assertSame(process, direct)
            assertEquals(3, witness.samples.size)
            for ((thread, current) in witness.samples.drop(1)) {
                assertEquals(mode == CallbackThread.CALLER, thread === owner)
                if (mode == CallbackThread.CALLER) assertSame(direct, current) else assertNull(current)
            }
            val session = (provider as? RemoteProvider)?.sessions?.last()
            if (session != null) assertEquals(List(2) { "processWitness.sample" }, session.operations)
            log.existing(mode.name, "worker=${session?.worker ?: "child JVM"} scripted draft, direct then two callbacks, " +
                "sameThread=${witness.samples.map { it.first === owner }} sameProcess=${witness.samples.map { it.second === direct }}")
        }
        log.publish()
    }
}
