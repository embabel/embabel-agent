package com.embabel.agent.codemode.prototype.services.writes

import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.*
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.test.unit.FakeOperationContext
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper
import kotlin.reflect.KFunction

class WriteGrantTest {
    class Account {
        var count = 0
        @CodeModeRead fun balance() = count
        @CodeModeWrite("Apply one credit") fun credit(id: String): Int {
            require(id == "approved")
            return ++count
        }
        @CodeModeWrite fun debit() = --count
        fun internalAdjustment() = ++count
    }

    class Missing {
        @CodeModeWrite fun credit(id: String) = id.length
    }

    private val account = Account()
    private val reads = ServiceCatalog.of(account)
    private val sandbox = ServiceSandbox(RhinoProvider())
    private val script = "function main(input) { return account.credit('approved'); }"

    @Test
    fun `a write needs a selected annotated method and a host grant for this call`() {
        val args = jacksonObjectMapper().readTree("""{"id":"approved"}""")
        assertEquals(Reply.Denied, reads.invoke("account.credit", args))
        for (method in listOf<KFunction<*>>(Missing::credit, Account::internalAdjustment, Account::balance)) {
            assertThrows(IllegalArgumentException::class.java) { reads.allowWrite(method) { true } }
        }
        // A view grant names one write only when the view has exactly one eligible write.
        assertThrows(IllegalArgumentException::class.java) { reads.allowWrite(Account::class.java) { true } }
        val catalog = reads.allowWrite(Account::credit) { it.path("id").asString() == "approved" }
        assertEquals(listOf("account.balance"), reads.functions.map { it.operation })
        assertEquals(listOf("account.credit"), catalog.functions.filter { it.isWrite }.map { it.operation })
        assertEquals(Reply.Denied, catalog.invoke("account.credit", args))
        val env = checked(catalog)
        assertTrue("WRITE" in env.describe())
        assertFalse("debit" in env.describe())
        val outcome = sandbox.run(env, env.program(script), Unit)
        assertEquals(Status.ACCEPTED, outcome.status)
        assertEquals(1, outcome.value)
        assertTrue(outcome.receipts.single().isWrite)
        assertEquals(1, account.count)
    }

    @Test
    fun `removing the write invalidates saved code and a fresh grant can still deny it`() {
        val program = checked(reads.allowWrite(Account::credit) { true }).program(script)
        assertEquals(Status.REFUSED, sandbox.run(checked(reads), program, Unit).status)
        val revoked = checked(reads.allowWrite(Account::credit) { false })
        val denied = sandbox.run(revoked, program, Unit)
        assertEquals(Disposition.DENIED, denied.receipts.single().disposition)
        assertNull(denied.value)
        assertEquals(0, account.count)
    }

    @Test
    fun `a caught budget denial does not roll back a completed effect`() {
        val env = checked(reads.allowWrite(Account::credit) { true })
        val twice = env.program("""
            function main(input) {
              var first = account.credit('approved');
              try { account.credit('approved'); } catch (ignored) {}
              return first;
            }
        """.trimIndent())
        val outcome = sandbox.run(env, twice, Unit)
        assertEquals(Status.REJECTED, outcome.status)
        assertEquals(listOf(Disposition.RELEASED, Disposition.DENIED), outcome.receipts.map { it.disposition })
        assertEquals(1, account.count)
    }

    @Test
    fun `losing authority after dispatch withholds the result but leaves the effect`() {
        val env = checked(reads.allowWrite(Account::credit) { account.count == 0 })
        val outcome = sandbox.run(env, env.program(script), Unit)
        assertEquals(Disposition.DENIED, outcome.receipts.single().disposition)
        assertNull(outcome.value)
        assertEquals(1, account.count)
    }

    @Test
    fun `createObject hides granted writes while a raw write contract still requires assessment`() {
        val catalog = reads.allowWrite(Account::credit) { true }
        val context = FakeOperationContext.create()
        context.expectResponse(Draft("""
            function main(input) {
                if (typeof account.credit !== 'undefined') throw new Error('Unexpected write access');
                return account.balance();
            }
        """.trimIndent()))
        val balance = com.embabel.agent.codemode.prototype.services.api.ServicePrograms.using(context, sandbox)
            .withServices(catalog).createObject<Int>("Read my account")
        assertEquals(0, balance)
        assertFalse("account.credit" in context.llmInvocations.single().prompt)
        val env = ServiceEnvironment(catalog, Unit::class.java, Int::class.java)
        assertThrows(IllegalArgumentException::class.java) { sandbox.run(env, env.program(script), Unit) }
        assertEquals(0, account.count)
    }

    private fun checked(catalog: ServiceCatalog) =
        ServiceEnvironment(catalog, Unit::class.java, Int::class.java).withAssessment { _, candidate, calls ->
            if (calls.singleOrNull()?.value?.asInt() == candidate) Assessment.Supported(candidate)
            else Assessment.Rejected("Missing matching credit")
        }
}
