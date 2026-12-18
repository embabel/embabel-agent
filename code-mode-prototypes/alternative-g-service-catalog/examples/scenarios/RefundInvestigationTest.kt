package com.embabel.agent.codemode.prototype.g.scenarios

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.g.api.CodeModeSupport
import com.embabel.agent.codemode.prototype.g.api.ServiceSandbox
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.domain.io.UserInput
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import java.nio.file.Path

class RefundInvestigationTest {
    @Test
    fun `recorded refund question runs on the local worker`() = exercise(null)

    @Test
    @EnabledIfEnvironmentVariable(named = "G_SANDBOX_SSH", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "G_SCENARIO_AUTHOR", matches = ".+")
    fun `a fresh remote program answers a plain business question`(@TempDir directory: Path) = exercise(directory)

    private fun exercise(directory: Path?) {
        val proof = ScenarioProof("sql-refunds", directory)
        AnnotationConfigApplicationContext().use { spring ->
            spring.beanFactory.registerSingleton("reports", proof.proxy(SalesReports()))
            spring.beanFactory.registerSingleton("sandbox", proof.sandbox)
            spring.register(RefundInvestigator::class.java)
            spring.refresh()
            val question = UserInput("Which customers in the west region have at least 100 cents in total refunds " +
                "on paid orders? Give me each customer's ID and their total refunded cents as score, " +
                "largest refund total first, then customer ID ascending.")
            val report = proof.action(spring.getBean(RefundInvestigator::class.java), question, Report::class.java)
            assertEquals(Report(listOf(Score("C17", 150), Score("C39", 100))), report)
            proof.verifySingleRead("salesReports.sql", "C17")
        }
    }
}

@Agent(description = "Investigate customer refunds")
internal class RefundInvestigator(
    private val reports: SalesReports,
    sandbox: ServiceSandbox,
) : CodeModeSupport by CodeModeSupport.using(sandbox) {
    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Return the requested refund report")
    fun investigate(request: UserInput, context: OperationContext): Report =
        context.codeMode().withServices(reports).createObject<Report>(request.content)
}
