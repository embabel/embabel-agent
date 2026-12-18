package com.embabel.agent.codemode.prototype.g.environment

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.f.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.g.aop.PricingConfig
import com.embabel.agent.codemode.prototype.g.api.*
import com.embabel.agent.codemode.prototype.g.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.g.spring.SpringServiceSandbox
import com.embabel.agent.codemode.prototype.usecases.FlowLog
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.test.integration.IntegrationTestUtils
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.jdbc.support.JdbcTransactionManager
import java.nio.file.Path

data class Triage(val tier: String, val status: String, val actions: List<ActionInfo>, val agents: List<AgentInfo>)

@Agent(description = "Triage one case", actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
class TriageAgent(
    environment: ProgrammingEnvironment,
    private val services: Services,
    private val escalation: String,
) : CodeModeSupport by environment {
    @Action
    @AchievesGoal(description = "Return a triage summary")
    fun triage(request: UserRequest, context: OperationContext): Triage =
        context.codeMode()
            .withServices(services)
            .withOperations("blackboard.caseFile", "tools.incident")
            .withActions(escalation)
            .withAgents("support")
            .createObject<Triage>(request.text)
}

@Agent(name = "billing", description = "Resolve billing requests")
class BillingDesk {
    @Action(description = "Review a disputed invoice")
    @AchievesGoal(description = "Open a billing case")
    fun dispute(caseFile: CaseFile): Ticket = error("Metadata lookup cannot execute an Action")
}

class ScopedInvestigationTest {
    @Test fun local() = triage(null)
    @Test fun declaredLocal() = triage(null, declared = true)

    @Test
    @EnabledIfEnvironmentVariable(named = "G_SANDBOX_SSH", matches = ".+")
    fun remote(@TempDir scratch: Path) = triage(scratch)

    @Test
    @EnabledIfEnvironmentVariable(named = "G_SANDBOX_SSH", matches = ".+")
    fun declaredRemote(@TempDir scratch: Path) = triage(scratch, declared = true)

    private fun triage(scratch: Path?, declared: Boolean = false) {
        val name = if (declared) "declared-triage" else "triage"
        val model = EnvironmentModel("""
            function main(input) {
              if (typeof ai !== 'undefined' || typeof knowledge !== 'undefined') throw new Error("Scope");
              var f = blackboard.caseFile();
              return {tier: services.accountTier(f.customerId), status: tools.incident(f.product),
                actions: actions.list(), agents: agents.list()};
            }
        """.trimIndent(), name, scratch)
        val remote = scratch?.let { RemoteProvider() }
        val support = metadata(SupportDesk())
        val billing = metadata(BillingDesk())
        val platform = IntegrationTestUtils.dummyAgentPlatform(model).deploy(support).deploy(billing)
        val escalation = support.actions.single().name
        val actions = setOf(escalation, billing.actions.single().name)
        val agents = setOf(support.name, billing.name)
        val request = UserRequest("Read the current case, look up its account tier and incident status, " +
            "and return both with the complete unmodified lists of visible actions and agents.")
        AnnotationConfigApplicationContext(PricingConfig::class.java, Services::class.java).use { spring ->
            val services = spring.getBean(Services::class.java)
            val sandbox = SpringServiceSandbox(remote ?: RhinoProvider(), spring.getBean(JdbcTransactionManager::class.java))
            val environment = ProgrammingEnvironment(sandbox) { context ->
                val actionView = ActionCatalog(context, actions)
                val agentView = AgentCatalog(context, agents)
                assertEquals(actions, actionView.list().map { it.name }.toSet())
                assertEquals(agents, agentView.list().map { it.name }.toSet())
                ServiceCatalog.of(services, Blackboard(context), Tools(), actionView, agentView, Knowledge(), Ai(context))
            }
            val agent = if (declared) Investigator(environment).forResult(Triage::class.java)
                else metadata(TriageAgent(environment, services, escalation))
            val process = platform.createAgentProcess(agent, ProcessOptions.DEFAULT, mapOf(
                "request" to request, "caseFile" to CaseFile("C41", "relay"),
            ))
            val result = process.run().resultOfType(Triage::class.java)
            val allowed = setOf("services.accountTier", "blackboard.caseFile", "tools.incident", "actions.list", "agents.list")
            val prompt = model.prompts.single()
            assertTrue(allowed.all { it in prompt })
            assertFalse(listOf("knowledge.", "ai.", "billing", "C41", "relay", "WRITE ").any(prompt::contains))
            assertTrue(model.classifications.isEmpty())
            assertEquals("gold", result.tier)
            assertEquals("degraded", result.status)
            assertEquals(listOf(escalation), result.actions.map { it.name })
            assertEquals(listOf(support.name), result.agents.map { it.name })
            val log = FlowLog("G.$name/${model.label}")
            log.existing("Before selection", "7 namespaces, actions=$actions, agents=$agents")
            log.existing("Author", "5 signatures, one draft SHA-256 ${RemoteProvider.sha256(model.source)}")
            if (remote != null) {
                val session = remote.sessions.single()
                assertEquals(allowed, session.operations.toSet())
                assertEquals(allowed.size, session.operations.size)
                assertTrue(session.source.contains(model.source))
                assertFalse(session.source.contains("bind('knowledge.") || session.source.contains("bind('ai."))
                log.existing("Worker", "${session.worker} ${session.runtime}, linked SHA-256 ${session.sha256}")
                log.existing("Ordered calls", session.operations.joinToString(" -> "))
            }
            log.existing("Result", result.toString())
            log.publish()
        }
    }
}
