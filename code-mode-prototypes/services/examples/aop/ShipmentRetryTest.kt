package com.embabel.agent.codemode.prototype.services.aop

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.services.spring.SpringServiceSandbox
import com.embabel.agent.core.ActionException
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.test.integration.IntegrationTestUtils
import com.embabel.agent.test.integration.ScriptedLlmOperations
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.support.TransactionSynchronizationManager
import com.embabel.agent.core.Agent as CoreAgent

data class Shipment(val id: String)
data class Label(val sequence: Int)

/** Sequential retry control. Concurrent conflicts still need application-level reconciliation. */
class LabelPrinter(private val jdbc: JdbcTemplate, private val reuse: Boolean) {
    var dispatches = 0

    @CodeModeWrite(maxCalls = 1)
    fun issue(shipment: String): Int {
        check(TransactionSynchronizationManager.isActualTransactionActive())
        dispatches++
        if (reuse) {
            jdbc.queryForList("select seq from labels where shipment = ?", Int::class.javaObjectType, shipment)
                .singleOrNull()?.let { return it }
        }
        jdbc.update("insert into labels (shipment) values (?)", shipment)
        return jdbc.queryForObject("select max(seq) from labels where shipment = ?", Int::class.javaObjectType, shipment)!!
    }
}

@Agent(description = "Issue a shipping label")
internal class ShippingAgent(private val printer: LabelPrinter, private val sandbox: ServiceSandbox) {
    val accepted = mutableListOf<Int>()

    @Action
    @AchievesGoal(description = "Return the issued label")
    fun ship(request: Shipment, context: OperationContext): Label {
        val result = ServicePrograms.using(context, sandbox).withServices(printer)
            .allowWrite(LabelPrinter::issue) { it.path("shipment").asString() == request.id }
            .transactional().run<Int>("Issue one label for shipment ${request.id}") { value, calls ->
                val receipt = calls.singleOrNull()
                if (receipt?.isWrite == true && receipt.value.asInt() == value) Assessment.Supported(value)
                else Assessment.Rejected("Missing label receipt")
            }
        check(result.status == Status.ACCEPTED && result.writeMayHaveRun)
        check(!TransactionSynchronizationManager.isActualTransactionActive())
        accepted += checkNotNull(result.value)
        // The sandbox transaction already completed. A transient failure in the *Action* retries it.
        if (accepted.size == 1) throw ActionException.Transient("Label preview unavailable")
        return Label(accepted.last())
    }
}

class ShipmentRetryTest {
    @Test fun `a call budget resets when the planner action retries`() = exercise(RhinoProvider(), false)
    @Test fun `the application can recognize an already issued label`() = exercise(RhinoProvider(), true)

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    fun `changing remote workers does not change retry semantics`() {
        exercise(RemoteProvider(), false)
        exercise(RemoteProvider(), true)
    }

    private fun exercise(provider: SandboxProvider, reuse: Boolean) {
        val db = EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build()
        try {
            val jdbc = JdbcTemplate(db)
            jdbc.execute("create table labels (seq int generated always as identity primary key, shipment varchar not null)")
            if (reuse) jdbc.execute("alter table labels add constraint one_label unique (shipment)")
            val printer = LabelPrinter(jdbc, reuse)
            val agent = ShippingAgent(printer, SpringServiceSandbox(provider, JdbcTransactionManager(db)))
            val reader = AgentMetadataReader()
            val draft = Draft("function main(input) { return labelPrinter.issue('S7'); }")
            val author = ScriptedLlmOperations().returnObject(draft).returnObject(draft)
            val process = IntegrationTestUtils.dummyAgentPlatform(author).createAgentProcess(
                reader.createAgentMetadata(agent) as CoreAgent, ProcessOptions.DEFAULT, mapOf("request" to Shipment("S7")),
            )
            val label = process.run().resultOfType(Label::class.java)
            val count = jdbc.queryForObject("select count(*) from labels", Int::class.javaObjectType)
            assertEquals(2, author.promptsReceived.size)
            assertEquals(2, printer.dispatches)
            assertEquals(1, process.history.size)
            assertEquals(if (reuse) listOf(1, 1) else listOf(1, 2), agent.accepted)
            assertEquals(if (reuse) 1 else 2, count)
            assertEquals(Label(count!!), label)
            if (provider is RemoteProvider) assertEquals(2, provider.sessions.map { it.worker }.distinct().size)
        } finally {
            db.shutdown()
        }
    }
}
