package com.embabel.agent.codemode.prototype.services.environment

import com.embabel.agent.api.annotation.CodeModeRead
import com.embabel.agent.api.annotation.CodeModeService
import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.codemode.DenialPhase
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.api.Reply
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.test.unit.FakeOperationContext
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.springframework.aop.framework.ProxyFactory
import tools.jackson.module.kotlin.jacksonObjectMapper

class TypedViewTest {
    interface SalesReports {
        @CodeModeRead fun total(): Int
    }

    @CodeModeService(name = "desk", description = "Incident desk")
    interface IncidentDesk {
        @CodeModeRead fun incident(): String
        @CodeModeWrite fun close(): Int
    }

    interface Audit {
        @CodeModeWrite fun purge(): Int
        @CodeModeWrite fun archive(): Int
    }

    class Office : SalesReports, IncidentDesk, Audit {
        var closed = 0
        override fun total() = 3
        override fun incident() = "open"
        override fun close() = ++closed
        override fun purge() = 0
        override fun archive() = 0
    }

    class Unregistered {
        @CodeModeRead fun other() = 1
    }

    private val json = jacksonObjectMapper()
    private val office = Office()
    private val proxy = ProxyFactory(office).proxy
    private val context = FakeOperationContext.create()

    private fun root(catalog: ServiceCatalog = ServiceCatalog.of(proxy)) =
        ServicePrograms.using(context, ServiceSandbox(RhinoProvider())).withServices(catalog)

    @Test fun `interface views of one proxy are distinct and a view cannot restore its siblings`() {
        val sales = root().withViews(SalesReports::class.java)
        for (request in listOf(sales, sales.withServices(proxy))) {
            context.expectResponse(Draft("""
                function main(input) {
                  if (typeof desk !== 'undefined') throw new Error('Sibling');
                  return salesReports.total();
                }
            """.trimIndent()))
            assertEquals(3, request.createObject<Int>("Total"))
            assertFalse("incident" in context.llmInvocations.last().prompt)
        }
        assertThrows(IllegalArgumentException::class.java) { sales.withViews(IncidentDesk::class.java) }
        assertThrows(IllegalArgumentException::class.java) { sales.withOperations(IncidentDesk::incident) }
    }

    @Test fun `typed methods and views narrow the same group under the renamed wire name`() {
        val incident = root().withViews(IncidentDesk::class.java).withOperations(IncidentDesk::incident)
        context.expectResponse(Draft("""
            function main(input) {
              if (typeof salesReports !== 'undefined') throw new Error('Sibling');
              return desk.incident();
            }
        """.trimIndent()))
        assertEquals("open", incident.createObject<String>("Incident"))
        assertThrows(IllegalArgumentException::class.java) { incident.withViews(SalesReports::class.java) }
        assertThrows(IllegalArgumentException::class.java) { incident.withServices(proxy).withViews(SalesReports::class.java) }
    }

    @Test fun `missing bound implementation and ungranted references fail before authoring`() {
        val root = root()
        for (attempt in listOf<() -> Any>(
            { root.withViews(Unregistered::class.java) },
            { root.withViews(Office::class.java) },
            { root.withViews(Audit::class.java) },
            { root.withOperations(Office::incident) },
            { root.withOperations(office::total) },
            { root.withOperations(Office()::total) },
            { root.withOperations((proxy as SalesReports)::total) },
            { root.withOperations(::Office) },
            { root.withOperations(IncidentDesk::close) },
            { root.withOperations(Unregistered::other) },
        )) assertThrows(IllegalArgumentException::class.java) { attempt() }
        assertTrue(context.llmInvocations.isEmpty())
    }

    @Test fun `a class write grant needs exactly one eligible write and keeps its live predicate`() {
        var allowed = true
        val catalog = ServiceCatalog.of(proxy).allowWrite(IncidentDesk::class.java) { allowed }
        val args = json.readTree("{}")
        assertEquals(Reply.Released(json.readTree("1")), catalog.invoke("desk.close", args, isWrite = true))
        allowed = false
        assertEquals(Reply.AuthorizationDenied(DenialPhase.BEFORE_INVOCATION), catalog.invoke("desk.close", args, isWrite = true))
        assertEquals(1, office.closed)
        assertTrue(catalog.functions.none { it.service == "audit" })
        val base = ServiceCatalog.of(proxy)
        for (attempt in listOf<() -> Any>(
            { base.allowWrite(Audit::class.java) { true } },
            { base.allowWrite(Audit::purge) { true }.allowWrite(Audit::class.java) { true } },
            { base.allowWrite(SalesReports::class.java) { true } },
            { base.allowWrite(Office::class.java) { true } },
            { base.allowWrite(Office::close) { true } },
            { base.allowWrite((proxy as IncidentDesk)::close) { true } },
            { base.allowWrite(IncidentDesk::incident) { true } },
            { base.allowWrite(IncidentDesk::close) { true }.allowWrite(IncidentDesk::class.java) { true } },
            { root(base).withViews(IncidentDesk::class.java).allowWrite(IncidentDesk::close) { true } },
        )) assertThrows(IllegalArgumentException::class.java) { attempt() }
        val granted = base.allowWrite(Audit::purge) { true }
        assertEquals(setOf("audit.purge"), granted.functions.filter { it.isWrite }.map { it.operation }.toSet())
    }
}
