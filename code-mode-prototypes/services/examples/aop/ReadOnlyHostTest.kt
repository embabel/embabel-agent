package com.embabel.agent.codemode.prototype.services.aop

import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.spring.SpringServiceSandbox
import com.embabel.agent.codemode.prototype.services.spring.TransactionalServiceSandbox
import com.embabel.agent.test.unit.FakeOperationContext
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.support.TransactionTemplate

class ReadOnlyHostTest {
    class Reservations(private val jdbc: JdbcTemplate) {
        @CodeModeRead fun available(): Int = jdbc.queryForObject("select units from stock", Int::class.javaObjectType)!!
        @CodeModeWrite fun reserve(): Int = jdbc.update("update stock set units = units - 1")
    }

    private fun stock(test: (JdbcTransactionManager, Reservations) -> Unit) {
        val db = EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build()
        try {
            val jdbc = JdbcTemplate(db)
            jdbc.execute("create table stock(units integer not null)")
            jdbc.update("insert into stock values (10)")
            val service = Reservations(jdbc)
            val manager = JdbcTransactionManager(db)
            TransactionTemplate(manager).apply { isReadOnly = true }.executeWithoutResult { outer ->
                test(manager, service)
                assertFalse(outer.isRollbackOnly)
            }
            assertEquals(10, service.available(), "stock after the caller completed")
        } finally {
            db.shutdown()
        }
    }

    private val draft = "function main(input) { return reservations.reserve(); }"

    @Test fun `a write-capable fluent request is refused before authoring in a read-only caller`() = stock { manager, service ->
        val context = FakeOperationContext.create()
        context.expectResponse(Draft(draft))
        val result = ServicePrograms.using(context, SpringServiceSandbox(RhinoProvider(), manager))
            .withServices(service).allowWrite(Reservations::reserve) { true }
            .transactional().run<Int>("Reserve a unit") { n, _ -> Assessment.Supported(n) }
        assertEquals(Status.REFUSED, result.status, "remaining stock ${service.available()}")
        assertFalse(result.writeMayHaveRun)
        assertTrue(context.llmInvocations.isEmpty())
    }

    @Test fun `a saved reservation cannot run in a read-only transaction with either Spring wrapper`() = stock { manager, service ->
        val writable = ServiceCatalog.of(service).allowWrite(Reservations::reserve) { true }
        val env = ServiceEnvironment(writable, Unit::class.java, Int::class.java)
            .withAssessment { _, n, _ -> Assessment.Supported(n) }
        val saved = env.program(draft)
        val hosts = listOf(SpringServiceSandbox(RhinoProvider(), manager), TransactionalServiceSandbox(RhinoProvider(), manager))
        for (host in hosts) {
            val result = host.run(env, saved, Unit)
            assertEquals(Status.REFUSED, result.status, "remaining stock ${service.available()}")
            assertTrue(result.receipts.isEmpty())
        }
    }

    @Test fun `observations still run when the host transaction is read-only`() = stock { manager, service ->
        val context = FakeOperationContext.create()
        context.expectResponse(Draft("function main(input) { return reservations.available(); }"))
        val count = ServicePrograms.using(context, SpringServiceSandbox(RhinoProvider(), manager))
            .withServices(service).transactional().createObject<Int>("Check stock")
        assertEquals(10, count)
    }
}
