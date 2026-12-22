package com.embabel.agent.codemode.prototype.services.environment

import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.Boundary
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.api.SandboxPolicy
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.languages.ParsedJavaScript
import com.embabel.agent.codemode.prototype.services.spring.SpringServiceSandbox
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.support.TransactionSynchronizationManager as Transactions
import org.springframework.transaction.support.TransactionTemplate

class PipelineTransactionTest {
    class Ledger(private val jdbc: JdbcTemplate) {
        var writes = 0
        var resource: Any? = null

        @CodeModeWrite
        fun post(cents: Int): Int {
            resource = Transactions.getResource(requireNotNull(jdbc.dataSource))
            jdbc.update("insert into posting (cents) values (?)", cents)
            writes++
            return cents
        }
    }

    private val db = EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build()
    private val jdbc = JdbcTemplate(db).apply { execute("create table posting (cents integer not null)") }
    private val manager = JdbcTransactionManager(db)
    private val ledger = Ledger(jdbc)
    private val observedRows = mutableListOf<Int>()

    @AfterEach fun shutdown() = db.shutdown()

    private fun rows() = jdbc.queryForObject("select count(*) from posting", Int::class.javaObjectType)!!

    private fun post(limit: Int, observerFails: Boolean = false) = TestContexts.registered().let { context ->
        context.expectResponse(Draft("function main(input) { return ledger.post('50'); }"))
        context.expectResponse(Draft("function main(input) { return ledger.post(50); }"))
        val reports = mutableListOf<CodeModeReport>()
        val authoring = mutableListOf<String>()
        val validated = mutableListOf<Int>()
        fun outsideTransaction(stage: String) {
            assertFalse(Transactions.isActualTransactionActive(), stage)
            assertFalse(Transactions.hasResource(db), stage)
            authoring += stage
        }
        val policy = SandboxPolicy { boundary ->
            if (boundary == Boundary.AUTHOR && context.llmInvocations.isNotEmpty()) outsideTransaction("repair")
            true
        }
        val sandbox = SpringServiceSandbox(RhinoProvider(), manager, policy)
        val pipeline = CodeModePipeline()
            .preprocess { task ->
                outsideTransaction("preprocess")
                "$task in cents"
            }
            .requireDraft("Call the ledger") { source ->
                outsideTransaction("corrected draft")
                "ledger.post" in source
            }
            .validate<Int>("Posting exceeds the limit") { amount ->
                assertTrue(Transactions.isActualTransactionActive())
                assertNotNull(ledger.resource)
                assertSame(ledger.resource, Transactions.getResource(db))
                assertEquals(1, rows(), "validator sees the uncommitted write")
                validated += amount
                amount <= limit
            }
            .observe { report ->
                reports += report
                observedRows += rows()
                if (observerFails) error("Metrics unavailable")
            }
        val result = ServicePrograms.using(context, sandbox, checks = DraftChecks(1), pipeline = pipeline)
            .withLanguage(ParsedJavaScript)
            .withServices(ledger)
            .allowWrite(Ledger::post) { it.path("cents").asInt() == 50 }
            .transactional()
            .run<Int>("Post 50") { amount, calls ->
                assertSame(ledger.resource, Transactions.getResource(db))
                assertEquals(amount, calls.single().value.asInt())
                Assessment.Supported(amount)
            }
        assertEquals(listOf("preprocess", "repair", "corrected draft"), authoring)
        assertEquals(2, context.llmInvocations.size)
        assertTrue(context.llmInvocations.all { "Post 50 in cents" in it.prompt })
        assertEquals(1, ledger.writes)
        assertEquals(listOf(50), validated)
        assertEquals(Disposition.RELEASED, result.receipts.single().disposition)
        assertTrue(result.writeMayHaveRun)
        val report = reports.single()
        assertEquals(result.status, report.status)
        assertEquals(2, report.drafts)
        assertEquals(1, report.calls)
        assertEquals(true, report.writeMayHaveRun)
        result
    }

    @Test fun `a typed result rule can roll back a released write`() {
        val result = post(limit = 40)
        assertEquals(Status.REJECTED, result.status)
        assertEquals(listOf("Posting exceeds the limit"), result.gaps)
        assertNull(result.value)
        assertEquals(0, rows())
        assertEquals(listOf(0), observedRows)
    }

    @Test fun `a failing observer cannot retry or undo an accepted write`() {
        val result = post(limit = 50, observerFails = true)
        assertEquals(Status.ACCEPTED, result.status)
        assertEquals(50, result.value)
        assertEquals(1, rows())
        assertEquals(listOf(1), observedRows)
    }

    @Test fun `a sanitizer cannot rewrite an assessed write result`() {
        val context = TestContexts.registered()
        val pipeline = CodeModePipeline().sanitize<Int> { 0 }
        val sandbox = SpringServiceSandbox(RhinoProvider(), manager)
        val result = ServicePrograms.using(context, sandbox, pipeline = pipeline)
            .withLanguage(ParsedJavaScript)
            .withServices(ledger)
            .allowWrite(Ledger::post) { true }
            .transactional()
            .run<Int>("Post 50") { amount, _ -> Assessment.Supported(amount) }
        assertEquals(Status.REFUSED, result.status)
        assertTrue(context.llmInvocations.isEmpty())
        assertFalse(result.writeMayHaveRun)
        assertEquals(0, ledger.writes)
        assertEquals(0, rows())
    }

    @Test fun `preprocessing and correction suspend the caller but validation joins it`() {
        TransactionTemplate(manager).executeWithoutResult { tx ->
            val caller = requireNotNull(Transactions.getResource(db))
            assertEquals(Status.ACCEPTED, post(limit = 50).status)
            assertSame(caller, ledger.resource)
            assertEquals(1, rows())
            tx.setRollbackOnly()
        }
        assertEquals(0, rows())
    }
}
