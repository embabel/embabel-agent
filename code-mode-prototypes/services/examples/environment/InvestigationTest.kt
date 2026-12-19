package com.embabel.agent.codemode.prototype.services.environment

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.CodeModeScope
import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.aop.PricingConfig
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.services.spring.SpringServiceSandbox
import com.embabel.agent.codemode.prototype.usecases.FlowLog
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.core.JvmType
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.test.integration.IntegrationTestUtils
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.springframework.aop.support.AopUtils
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.jdbc.support.JdbcTransactionManager
import java.nio.file.Path
import java.util.function.Supplier
import com.embabel.agent.core.Agent as CoreAgent

data class UserRequest(val text: String)
data class Investigation(
    val tier: String, val status: String, val severity: String, val instruction: String,
    val action: ActionInfo, val agent: AgentInfo,
)

private const val ESCALATE = "com.embabel.agent.codemode.prototype.services.environment.SupportDesk.escalate"

@Agent(description = "Investigate a customer incident", actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
@CodeModeScope(
    Blackboard::class, Services::class, Tools::class, Knowledge::class, Ai::class,
    actions = [ESCALATE], agents = ["support"],
)
class Investigator {
    @Action
    @AchievesGoal(description = "Return an investigation with a suggested handoff")
    fun investigate(request: UserRequest, context: OperationContext): Investigation =
        context.codeMode().createObject<Investigation>(request.text)

    @Action
    @CodeModeScope(Blackboard::class, Services::class, Tools::class, actions = [ESCALATE], agents = ["support"])
    @AchievesGoal(description = "Return a triage summary")
    fun triage(request: UserRequest, context: OperationContext): Triage =
        context.codeMode().createObject<Triage>(request.text)
}

data class Ticket(val id: String)

@Agent(name = "support", description = "Route a confirmed incident to the support desk")
class SupportDesk {
    @Action(description = "Escalate a customer case to support")
    @AchievesGoal(description = "Open a ticket")
    fun escalate(caseFile: CaseFile): Ticket = error("Reading a description must never execute an Action")
}

internal fun metadata(bean: Any) = AgentMetadataReader().createAgentMetadata(bean) as CoreAgent

internal fun Investigator.forResult(type: Class<*>): CoreAgent = metadata(this).run {
    withSingleGoal(goals.single { it.outputType == JvmType(type) })
}

internal fun AnnotationConfigApplicationContext.configureInvestigation(
    provider: SandboxProvider,
    actions: Set<String>,
    agents: Set<String>,
) {
    register(PricingConfig::class.java, Services::class.java, Investigator::class.java)
    registerBean(ProgrammingEnvironment::class.java, Supplier {
        val services = getBean(Services::class.java)
        assertTrue(AopUtils.isCglibProxy(services))
        val sandbox = SpringServiceSandbox(provider, getBean(JdbcTransactionManager::class.java))
        ProgrammingEnvironment(sandbox) { context ->
            val actionView = ActionCatalog(context, actions)
            val agentView = AgentCatalog(context, agents)
            assertEquals(actions, actionView.list().map { it.name }.toSet())
            assertEquals(agents, agentView.list().map { it.name }.toSet())
            ServiceCatalog.of(services, Blackboard(context), Tools(), actionView, agentView, Knowledge(), Ai(context))
        }
    })
    refresh()
}

class InvestigationTest {
    @Test fun local() = investigate(null)

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    fun remote(@TempDir scratch: Path) = investigate(scratch)

    private fun investigate(scratch: Path?) {
        assertFalse(Investigator::class.java.methods.any { it.name == "getSandbox" })
        val model = EnvironmentModel("""
            function main(input) {
              var f = blackboard.caseFile();
              var status = tools.incident(f.product);
              return {tier: services.accountTier(f.customerId), status: status, severity: ai.classify(status),
                instruction: knowledge.search(f.product), action: actions.list()[0], agent: agents.list()[0]};
            }
        """.trimIndent(), "investigation", scratch)
        val remote = scratch?.let { RemoteProvider() }
        val support = metadata(SupportDesk())
        val operation = support.actions.single()
        val request = UserRequest("Investigate the current case. Look up the account tier and incident status, " +
            "classify that status, and find the product's routing instruction. Include the first listed Action " +
            "and first agent as complete objects. Do not initiate the handoff.")
        AnnotationConfigApplicationContext().use { spring ->
            spring.configureInvestigation(remote ?: RhinoProvider(), setOf(operation.name), setOf(support.name))
            val platform = IntegrationTestUtils.dummyAgentPlatform(model, spring).deploy(support)
            val agent = spring.getBean(Investigator::class.java).forResult(Investigation::class.java)
            val process = platform.createAgentProcess(agent, ProcessOptions.DEFAULT, mapOf(
                "request" to request, "caseFile" to CaseFile("C41", "relay"), "privateNote" to "unshared-91",
            ))
            val report = process.run().resultOfType(Investigation::class.java)
            val calls = setOf("services.accountTier", "blackboard.caseFile", "actions.list", "agents.list",
                "tools.incident", "knowledge.search", "ai.classify")
            val prompt = model.prompts.single()
            assertTrue(calls.all { it in prompt })
            assertTrue("Do not declare local variables named actions, agents" in prompt)
            assertFalse(listOf("privateNote", "unshared-91", "C41", "relay", "applyDiscount", "WRITE ").any(prompt::contains))
            assertTrue("degraded" in model.classifications.single())
            assertEquals("gold", report.tier)
            assertEquals("degraded", report.status)
            assertEquals("high", report.severity)
            assertEquals("Route to support", report.instruction)
            assertEquals(AgentInfo(support.name, support.description), report.agent)
            assertEquals(operation.name, report.action.name)
            assertEquals(operation.description, report.action.description)
            assertEquals(operation.inputs.map { it.value }.sorted(), report.action.inputs)
            assertTrue(report.action.inputs.any { it.contains("CaseFile") })
            assertEquals(operation.outputs.map { it.value }.sorted(), report.action.outputs)
            val log = FlowLog("investigation/${model.label}")
            log.existing("Author", "one draft, SHA-256 ${RemoteProvider.sha256(model.source)}, no case values in author prompt")
            if (remote != null) {
                val session = remote.sessions.single()
                assertEquals(calls, session.operations.toSet())
                assertEquals(7, session.operations.size)
                assertTrue(session.source.contains(model.source))
                log.existing("Worker", "${session.worker} ${session.runtime} linked SHA-256 ${session.sha256}")
                log.existing("Ordered calls", session.operations.joinToString(" -> "))
            }
            log.existing("Host", "Spring proxy, current Blackboard, public metadata, typed Tool and in-memory LiteralText")
            log.mock("AI classification", "one delegated prompt with scripted diagnosis")
            log.existing("Result", report.toString())
            log.publish()
        }
    }
}
