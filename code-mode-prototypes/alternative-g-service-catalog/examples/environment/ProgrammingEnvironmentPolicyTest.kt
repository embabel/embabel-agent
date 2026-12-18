package com.embabel.agent.codemode.prototype.g.environment

import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.f.api.Draft
import com.embabel.agent.codemode.prototype.f.api.Reply
import com.embabel.agent.codemode.prototype.f.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.g.api.*
import com.embabel.agent.codemode.prototype.g.spring.SpringServiceSandbox
import com.embabel.agent.test.unit.FakeOperationContext
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType
import org.springframework.jdbc.support.JdbcTransactionManager
import org.springframework.transaction.support.TransactionSynchronizationManager as Transactions
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.module.kotlin.jacksonObjectMapper

class ProgrammingEnvironmentPolicyTest {
    private val context = FakeOperationContext.create()
    private val sandbox = ServiceSandbox(RhinoProvider())
    private val stock = Stock(7)

    data class Stock(val units: Int) {
        @CodeModeRead fun count() = units
        @CodeModeWrite fun reset(): Int = error("No write grant")
    }

    class Rates {
        @CodeModeRead fun percent() = 12
    }

    @ScriptService("tools", "Inventory tools")
    class InventoryTools {
        @CodeModeRead fun expected() = 2
        @CodeModeRead fun other() = 10
    }

    @Test fun `selectors compose in either order and leave the original environment intact`() {
        val tools = InventoryTools()
        val environment = ProgrammingEnvironment(sandbox) {
            ServiceCatalog.of(stock, tools, Rates()).allowWrite("stock.reset") { true }
        }
        val all = with(environment) { context.codeMode() }
        val limited = all.withTools("other", "expected").withServices(stock).withTools("expected")
        val reverse = all.withServices(stock).withTools("expected")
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

    @Test fun `all selectors reject unknown or previously excluded entries before authoring`() {
        val tools = InventoryTools()
        val environment = ProgrammingEnvironment(sandbox) {
            ServiceCatalog.of(stock, tools, Blackboard(context), Knowledge(), Ai(context),
                ActionCatalog(context, setOf("open")), AgentCatalog(context, setOf("desk")))
        }
        val root = with(environment) { context.codeMode() }
        assertThrows(IllegalArgumentException::class.java) { root.withBlackboard("unshared") }
        assertThrows(IllegalArgumentException::class.java) { root.withTools("expected", "missing") }
        assertThrows(IllegalArgumentException::class.java) { root.withTools("expected").withTools("other") }
        assertThrows(IllegalArgumentException::class.java) { root.withTools("expected").withServices(tools) }
        assertThrows(IllegalArgumentException::class.java) { root.withKnowledge("missing") }
        assertThrows(IllegalArgumentException::class.java) { root.withAi("missing") }
        assertThrows(IllegalArgumentException::class.java) { root.withActions("missing") }
        assertThrows(IllegalArgumentException::class.java) { root.withAgents("missing") }
        assertThrows(IllegalArgumentException::class.java) { CodeMode.using(context, sandbox).withTools("expected") }
        assertTrue(context.llmInvocations.isEmpty())
    }

    @Test fun `explicit empty lists give no permissions and never restore the defaults`() {
        val environment = ProgrammingEnvironment(sandbox) { ServiceCatalog.of(stock, InventoryTools()) }
        val empty = with(environment) { context.codeMode().withServices(emptyList<Any>()).withTools() }
        assertThrows(IllegalArgumentException::class.java) { empty.withTools("expected") }
        context.expectResponse(Draft("""
            function main(input) { return typeof stock === 'undefined' && typeof tools === 'undefined'; }
        """.trimIndent()))
        assertTrue(empty.createObject<Boolean>("Check"))
        val prompt = context.llmInvocations.single().prompt
        assertFalse("stock." in prompt || "tools." in prompt)
    }

    @Test fun `selected operations alone survive on the host even after read projection`() {
        val catalog = ServiceCatalog.of(stock, InventoryTools()).allowWrite("stock.reset") { true }
        val scope = ServiceCatalog.combine(listOf(catalog.select(arrayOf(stock)), catalog.select("tools", setOf("expected"))))
        assertTrue(scope.functions.any { it.operation == "stock.reset" && it.isWrite })
        val reads = scope.readOnly()
        val args = jacksonObjectMapper().readTree("{}")
        assertEquals(Reply.Denied, reads.invoke("tools.other", args))
        assertEquals(Reply.Denied, reads.invoke("stock.reset", args, true))
        assertTrue(reads.invoke("tools.expected", args) is Reply.Released)
    }

    @Test fun `knowledge and AI selectors publish just the requested operations`() {
        val environment = ProgrammingEnvironment(sandbox) { ServiceCatalog.of(stock, Knowledge(), Ai(context)) }
        context.expectResponse(Draft("""
            function main(input) {
              if (typeof stock !== 'undefined' || typeof ai.classify !== 'function') throw new Error("Scope");
              return knowledge.search('relay');
            }
        """.trimIndent()))
        val value = with(environment) {
            context.codeMode().withAi("classify").withKnowledge("search").createObject<String>("Route")
        }
        assertEquals("Route to support", value)
        val prompt = context.llmInvocations.single().prompt
        assertTrue("ai.classify" in prompt && "knowledge.search" in prompt && "stock." !in prompt)
    }

    @Test fun `default bindings are resolved for each call and its own Action context`() {
        val other = FakeOperationContext.create()
        var bindings = 0
        val environment = ProgrammingEnvironment(sandbox) { current ->
            val offset = if (current === context) 0 else 100
            bindings++
            ServiceCatalog.of(Stock(offset + bindings))
        }
        with(environment) {
            for ((caller, expected) in listOf(context to 1, context to 2, other to 103)) {
                caller.expectResponse(Draft("function main(input) { return stock.count(); }"))
                assertEquals(expected, caller.codeMode().createObject<Int>("Count available units"))
            }
        }
        assertEquals(3, bindings)
    }

    @Test fun `selection narrows the prompt and bindings by receiver identity`() {
        val rates = Rates()
        val environment = ProgrammingEnvironment(sandbox) { ServiceCatalog.of(stock, rates) }
        val invocation = with(environment) { context.codeMode() }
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
        val invocation = with(environment) { context.codeMode().withServices(stock) }
        val expanded = ServiceCatalog.of(stock).allowWrite("stock.reset") { true }
        assertThrows(IllegalArgumentException::class.java) { invocation.withServices(expanded) }
        assertThrows(IllegalArgumentException::class.java) { invocation.allowWrite("stock.reset") { true } }
        assertTrue(context.llmInvocations.isEmpty())
    }

    @Test fun `a missing transaction manager fails before authoring`() {
        val environment = ProgrammingEnvironment(sandbox) { ServiceCatalog.of(stock) }
        assertThrows(IllegalStateException::class.java) {
            with(environment) { context.codeMode().transactional().createObject<Int>("Count available units") }
        }
        assertTrue(context.llmInvocations.isEmpty())
    }

    @Test fun `createObject exposes only reads even when run has a write grant`() {
        val environment = ProgrammingEnvironment(sandbox) { ServiceCatalog.of(stock).allowWrite("stock.reset") { true } }
        context.expectResponse(Draft("""
            function main(input) {
              if (typeof stock.reset !== 'undefined') throw new Error('Unexpected write');
              return stock.count();
            }
        """.trimIndent()))
        assertEquals(7, with(environment) { context.codeMode().createObject<Int>("Count available units") })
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
                    with(environment) { failing.codeMode().transactional().createObject<Int>("Count available units") }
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
            val result = with(environment) {
                context.codeMode().withServices(stock).transactional().createObject<Int>("Count available units")
            }
            assertEquals(7, result)
            val prompt = context.llmInvocations.single().prompt
            assertTrue("stock.count()" in prompt && "stock.reset" !in prompt)
        } finally {
            db.shutdown()
        }
    }
}
