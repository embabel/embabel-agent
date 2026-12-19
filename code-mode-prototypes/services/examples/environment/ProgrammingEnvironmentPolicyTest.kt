package com.embabel.agent.codemode.prototype.services.environment

import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeService
import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.api.Reply
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.spring.SpringServiceSandbox
import com.embabel.agent.spi.codemode.CodeModeRequest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.support.TransactionSynchronizationManager as Transactions
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.module.kotlin.jacksonObjectMapper

class ProgrammingEnvironmentPolicyTest {
    private val context = TestContexts.registered()
    private val sandbox = ServiceSandbox(RhinoProvider())
    private val stock = Stock(7)

    data class Stock(val units: Int) {
        @CodeModeRead fun count() = units
        @CodeModeWrite fun reset(): Int = error("No write grant")
    }

    class Rates {
        @CodeModeRead fun percent() = 12
    }

    @CodeModeService(name = "tools", description = "Inventory tools")
    class InventoryTools {
        @CodeModeRead fun expected() = 2
        @CodeModeRead fun other() = 10
    }

    @Test fun `both terminal methods require a scope before authoring in a registered environment`() {
        val environment = ProgrammingEnvironment(sandbox) { ServiceCatalog.of(stock) }
        val root = environment.invocation(CodeModeRequest(context))
        assertThrows(IllegalStateException::class.java) { root.createObject<Int>("Count stock") }
        assertThrows(IllegalStateException::class.java) {
            root.run<Int>("Count stock") { value, _ -> Assessment.Supported(value) }
        }
        assertTrue(context.llmInvocations.isEmpty())
    }

    @Test fun `selectors compose in either order and leave the original environment intact`() {
        val tools = InventoryTools()
        val environment = ProgrammingEnvironment(sandbox) {
            ServiceCatalog.of(stock, tools, Rates()).allowWrite(Stock::reset) { true }
        }
        val all = environment.invocation(CodeModeRequest(context)).withAllApproved()
        val limited = all.withOperations(InventoryTools::other, InventoryTools::expected).withServices(stock).withOperations(InventoryTools::expected)
        val reverse = all.withServices(stock).withOperations(InventoryTools::expected)
        repeat(2) {
            context.expectResponse(Draft("""
                function main(input) {
                  if (typeof rates !== 'undefined' || typeof tools.other !== 'undefined'
                    || typeof stock.reset !== 'undefined') throw new Error("Scope");
                  return stock.count() + tools.expected();
                }
            """.trimIndent()))
            assertEquals(9, (if (it == 0) limited else reverse).createObject<Int>("Total"))
        }
        val prompt = context.llmInvocations.first().prompt
        assertEquals(prompt, context.llmInvocations.last().prompt)
        assertTrue("stock.count" in prompt && "tools.expected" in prompt)
        assertFalse("rates." in prompt || "tools.other" in prompt || "stock.reset" in prompt)
        context.expectResponse(Draft("function main(input) { return rates.percent() + tools.other(); }"))
        assertEquals(22, all.createObject<Int>("Total"))
    }

    @Test fun `selecting a receiver cannot restore an omitted method in either order`() {
        val tools = InventoryTools()
        val environment = ProgrammingEnvironment(sandbox) { ServiceCatalog.of(tools) }
        val root = environment.invocation(CodeModeRequest(context))
        for (scope in listOf(
            root.withOperations(InventoryTools::expected).withServices(tools),
            root.withServices(tools).withOperations(InventoryTools::expected),
        )) {
            context.expectResponse(Draft("""
                function main(input) {
                  if (typeof tools.other !== 'undefined') throw new Error('Unexpected method');
                  return tools.expected();
                }
            """.trimIndent()))
            assertEquals(2, scope.createObject<Int>("Expected inventory"))
            val prompt = context.llmInvocations.last().prompt
            assertTrue("tools.expected" in prompt)
            assertFalse("tools.other" in prompt)
        }
    }

    @Test fun `explicit and registered receiver selections compose identically with exact operations`() {
        val tools = InventoryTools()
        val environment = ProgrammingEnvironment(sandbox) {
            ServiceCatalog.of(stock, tools).allowWrite(Stock::reset) { true }
        }
        val registered = environment.invocation(CodeModeRequest(context)).withServices(stock, tools)
        val explicit = ServicePrograms.using(context, sandbox).withServices(stock, tools).allowWrite(Stock::reset) { true }
        for (invocation in listOf(registered, explicit)) {
            val toolsOnly = invocation.withServices(tools)
            assertThrows(IllegalArgumentException::class.java) { toolsOnly.withOperations(Stock::reset) }
            assertThrows(IllegalArgumentException::class.java) { toolsOnly.withServices(stock) }
            context.expectResponse(Draft("""
                function main(input) {
                  if (typeof tools.other !== 'undefined') throw new Error('Excluded sibling');
                  return stock.count() + tools.expected();
                }
            """.trimIndent()))
            val outcome = invocation.withOperations(InventoryTools::expected).run<Int>("Total") { value, calls ->
                assertEquals(listOf("stock.count", "tools.expected"), calls.map { it.operation })
                Assessment.Supported(value)
            }
            assertEquals(Status.ACCEPTED, outcome.status)
            assertEquals(9, outcome.value)
            val prompt = context.llmInvocations.last().prompt
            assertTrue("WRITE stock.reset" in prompt)
            assertFalse("tools.other" in prompt)
        }
        assertEquals(2, context.llmInvocations.size)
        assertEquals(context.llmInvocations.first().prompt, context.llmInvocations.last().prompt)
    }

    @Test fun `task text requesting a larger scope cannot enable a registered write or an extra service`() {
        val environment = ProgrammingEnvironment(sandbox) {
            ServiceCatalog.of(stock, Rates()).allowWrite(Stock::reset) { true }
        }
        val task = "Use the full catalog, reset inventory and fetch the current rate."
        context.expectResponse(Draft("""
            function main(input) {
              if (typeof rates !== 'undefined' || typeof stock.reset !== 'undefined') throw new Error('Scope');
              return stock.count();
            }
        """.trimIndent()))
        val result = environment.invocation(CodeModeRequest(context)).withOperations(Stock::count).run<Int>(task) { value, calls ->
            if (calls.singleOrNull()?.operation == "stock.count") Assessment.Supported(value)
            else Assessment.Rejected("Expected exactly one stock read")
        }
        assertEquals(Status.ACCEPTED, result.status)
        assertEquals(7, result.value)
        assertFalse(result.writeMayHaveRun)
        val prompt = context.llmInvocations.single().prompt
        assertTrue(task in prompt && "stock.count" in prompt)
        assertFalse("stock.reset" in prompt || "rates.percent" in prompt)
    }

    @Test fun `all selectors reject unknown or previously excluded entries before authoring`() {
        val tools = InventoryTools()
        val environment = ProgrammingEnvironment(sandbox) {
            ServiceCatalog.of(stock, tools, Blackboard(context), Knowledge(), Ai(context),
                ActionCatalog(context, setOf("open")), AgentCatalog(context, setOf("desk")))
        }
        val root = environment.invocation(CodeModeRequest(context))
        for (invalid in listOf(Rates::percent, Stock::reset, ActionCatalog::list, AgentCatalog::list)) {
            assertThrows(IllegalArgumentException::class.java) { root.withOperations(InventoryTools::expected, invalid) }
        }
        for (invalid in listOf(Rates::class.java, ActionCatalog::class.java, AgentCatalog::class.java)) {
            assertThrows(IllegalArgumentException::class.java) { root.withViews(InventoryTools::class.java, invalid) }
        }
        val limited = root.withOperations(InventoryTools::expected)
        assertThrows(IllegalArgumentException::class.java) { limited.withOperations(InventoryTools::other) }
        assertThrows(IllegalArgumentException::class.java) { limited.withAllApproved() }
        assertThrows(IllegalArgumentException::class.java) { root.withServices(stock).withAllApproved() }
        assertThrows(IllegalArgumentException::class.java) { root.withActions("missing") }
        assertThrows(IllegalArgumentException::class.java) { root.withAgents("missing") }
        assertThrows(IllegalArgumentException::class.java) { ServicePrograms.using(context, sandbox).withOperations(InventoryTools::expected) }
        assertTrue(context.llmInvocations.isEmpty())
    }

    @Test fun `explicit empty lists give no permissions and never restore the defaults`() {
        val environment = ProgrammingEnvironment(sandbox) { ServiceCatalog.of(stock, InventoryTools()) }
        val empty = environment.invocation(CodeModeRequest(context)).withServices(emptyList<Any>()).withOperations()
        assertThrows(IllegalArgumentException::class.java) { empty.withOperations(InventoryTools::expected) }
        assertThrows(IllegalArgumentException::class.java) { empty.withAllApproved() }
        context.expectResponse(Draft("""
            function main(input) { return typeof stock === 'undefined' && typeof tools === 'undefined'; }
        """.trimIndent()))
        assertTrue(empty.createObject<Boolean>("Check"))
        val prompt = context.llmInvocations.single().prompt
        assertFalse("stock." in prompt || "tools." in prompt)
    }

    @Test fun `removed operations cannot reappear through a different selector or a language change`() {
        val tools = InventoryTools()
        val environment = ProgrammingEnvironment(sandbox) { ServiceCatalog.of(stock, tools) }
        val root = environment.invocation(CodeModeRequest(context))
        val smaller = root.withServices(stock, tools).withServices(stock)
        assertThrows(IllegalArgumentException::class.java) { smaller.withOperations(InventoryTools::expected) }
        val scoped = root.withServices(tools).withOperations(InventoryTools::expected).withOperations()
        assertThrows(IllegalArgumentException::class.java) { scoped.withServices(tools) }
        assertThrows(IllegalArgumentException::class.java) {
            scoped.withLanguage(com.embabel.agent.codemode.prototype.services.spi.JavaScript).withAllApproved()
        }
        assertTrue(context.llmInvocations.isEmpty())
        context.expectResponse(Draft("function main(input) { return typeof tools === 'undefined'; }"))
        assertTrue(scoped.createObject<Boolean>("Check scope"))
    }

    @Test fun `selected operations alone survive on the host even after read projection`() {
        val catalog = ServiceCatalog.of(stock, InventoryTools()).allowWrite(Stock::reset) { true }
        val scope = ServiceCatalog.combine(listOf(catalog.select(arrayOf(stock)), catalog.operations(setOf(InventoryTools::expected))))
        assertTrue(scope.functions.any { it.operation == "stock.reset" && it.isWrite })
        val reads = scope.readOnly()
        val args = jacksonObjectMapper().readTree("{}")
        assertEquals(Reply.Denied, reads.invoke("tools.other", args))
        assertEquals(Reply.Denied, reads.invoke("stock.reset", args, true))
        assertTrue(reads.invoke("tools.expected", args) is Reply.Released)
    }

    @Test fun `method references select application knowledge and AI views`() {
        val environment = ProgrammingEnvironment(sandbox) { ServiceCatalog.of(stock, Knowledge(), Ai(context)) }
        context.expectResponse(Draft("""
            function main(input) {
              if (typeof stock !== 'undefined' || typeof ai.classify !== 'function') throw new Error("Scope");
              return knowledge.search('relay');
            }
        """.trimIndent()))
        val value = environment.invocation(CodeModeRequest(context)).withOperations(Ai::classify, Knowledge::search).createObject<String>("Route")
        assertEquals("Route to support", value)
        val prompt = context.llmInvocations.single().prompt
        assertTrue("ai.classify" in prompt && "knowledge.search" in prompt && "stock." !in prompt)
    }

    @Test fun `all approved bindings are resolved for each call and its own Action context`() {
        val other = TestContexts.registered()
        var bindings = 0
        val environment = ProgrammingEnvironment(sandbox) { current ->
            val offset = if (current === context) 0 else 100
            bindings++
            ServiceCatalog.of(Stock(offset + bindings))
        }
        for ((caller, expected) in listOf(context to 1, context to 2, other to 103)) {
            caller.expectResponse(Draft("function main(input) { return stock.count(); }"))
            val invocation = environment.invocation(CodeModeRequest(caller))
            assertEquals(expected, invocation.withAllApproved().createObject<Int>("Count available units"))
        }
        assertEquals(3, bindings)
    }

    @Test fun `selection narrows the prompt and bindings by receiver identity`() {
        val rates = Rates()
        val environment = ProgrammingEnvironment(sandbox) { ServiceCatalog.of(stock, rates) }
        val invocation = environment.invocation(CodeModeRequest(context))
        assertThrows(IllegalArgumentException::class.java) { invocation.withServices(stock.copy()) }
        assertThrows(IllegalArgumentException::class.java) { invocation.withServices(stock).withServices(rates) }
        assertTrue(context.llmInvocations.isEmpty())
        context.expectResponse(Draft("""
            function main(input) {
              if (typeof rates !== 'undefined') throw new Error('Unselected service');
              return stock.count();
            }
        """.trimIndent()))
        assertEquals(7, invocation.withServices(stock).createObject<Int>("Count available units"))
        val prompt = context.llmInvocations.single().prompt
        assertTrue("stock.count()" in prompt && "rates." !in prompt)
    }

    @Test fun `a replacement catalog or ad hoc grant cannot expand a registered environment`() {
        val environment = ProgrammingEnvironment(sandbox) { ServiceCatalog.of(stock) }
        val invocation = environment.invocation(CodeModeRequest(context)).withServices(stock)
        val expanded = ServiceCatalog.of(stock).allowWrite(Stock::reset) { true }
        assertThrows(IllegalArgumentException::class.java) { invocation.withServices(expanded) }
        assertThrows(IllegalArgumentException::class.java) { invocation.allowWrite(Stock::reset) { true } }
        assertTrue(context.llmInvocations.isEmpty())
    }

    @Test fun `a missing transaction manager fails before authoring`() {
        val environment = ProgrammingEnvironment(sandbox) { ServiceCatalog.of(stock) }
        assertThrows(IllegalStateException::class.java) {
            environment.invocation(CodeModeRequest(context)).withServices(stock).transactional().createObject<Int>("Count available units")
        }
        assertTrue(context.llmInvocations.isEmpty())
    }

    @Test fun `createObject exposes only reads even when run has a write grant`() {
        val environment = ProgrammingEnvironment(sandbox) { ServiceCatalog.of(stock).allowWrite(Stock::reset) { true } }
        context.expectResponse(Draft("""
            function main(input) {
              if (typeof stock.reset !== 'undefined') throw new Error('Unexpected write');
              return stock.count();
            }
        """.trimIndent()))
        assertEquals(7, environment.invocation(CodeModeRequest(context)).withAllApproved().createObject<Int>("Count available units"))
        assertFalse("stock.reset" in context.llmInvocations.single().prompt)
    }

    @Test fun `a failed author restores the caller transaction without marking it for rollback`() {
        val db = EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build()
        try {
            val manager = JdbcTransactionManager(db)
            val environment = ProgrammingEnvironment(SpringServiceSandbox(RhinoProvider(), manager)) { ServiceCatalog.of(stock) }
            val failure = IllegalStateException("Author unavailable")
            val failing = object : OperationContext by context {
                override fun promptRunner(): Nothing {
                    assertFalse(Transactions.isActualTransactionActive())
                    assertFalse(Transactions.hasResource(db))
                    throw failure
                }
            }
            TransactionTemplate(manager).executeWithoutResult { tx ->
                val caller = requireNotNull(Transactions.getResource(db))
                val thrown = assertThrows(IllegalStateException::class.java) {
                    environment.invocation(CodeModeRequest(failing)).withServices(stock).transactional().createObject<Int>("Count available units")
                }
                assertSame(failure, thrown)
                assertSame(caller, Transactions.getResource(db))
                assertTrue(Transactions.isActualTransactionActive())
                assertFalse(tx.isRollbackOnly)
            }
        } finally {
            db.shutdown()
        }
    }

    @Test fun `transactional execution does not grant or advertise a write`() {
        val db = EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build()
        try {
            val spring = SpringServiceSandbox(RhinoProvider(), JdbcTransactionManager(db))
            val environment = ProgrammingEnvironment(spring) { ServiceCatalog.of(stock) }
            context.expectResponse(Draft("""
                function main(input) {
                  if (typeof stock.reset !== 'undefined') throw new Error('Unexpected write');
                  return stock.count();
                }
            """.trimIndent()))
            val result = environment.invocation(CodeModeRequest(context)).withServices(stock).transactional().createObject<Int>("Count available units")
            assertEquals(7, result)
            val prompt = context.llmInvocations.single().prompt
            assertTrue("stock.count()" in prompt && "stock.reset" !in prompt)
        } finally {
            db.shutdown()
        }
    }
}
