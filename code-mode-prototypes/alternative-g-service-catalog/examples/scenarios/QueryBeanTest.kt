package com.embabel.agent.codemode.prototype.g.scenarios

import com.embabel.agent.codemode.prototype.f.api.DenialPhase
import com.embabel.agent.codemode.prototype.f.api.Disposition
import com.embabel.agent.codemode.prototype.f.api.Status
import com.embabel.agent.codemode.prototype.f.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.f.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.g.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.g.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.g.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.g.remote.RemoteProvider
import org.aopalliance.intercept.MethodInterceptor
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.aop.framework.ProxyFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

class QueryBeanTest {
    @Test
    fun `query projection binds region as data and rejects statements outside the reporting surface`() {
        val sql = SalesReports()
        val query = "SELECT id AS customer, 1 AS score FROM customers WHERE region = :region AND 1 >= :minimum ORDER BY id"
        assertEquals(emptyList<Score>(), sql.sql(query, "absent", 1))
        assertEquals(emptyList<Score>(), sql.sql(query, "O'Brien", 1))
        for (other in listOf("DELETE FROM customers", "SELECT * FROM customers", "PRAGMA database_list", "$query; $query")) {
            assertThrows(IllegalArgumentException::class.java) { sql.sql(other, "west", 1) }
        }
        assertTrue(sql.sql(query, "west", 1).isNotEmpty())
    }

    @Test
    fun `graph reports support a bounded trailing limit on the generated statement`() {
        var queries = 0
        val graph = OrderGraph { _, _ -> queries++; emptyList() }
        val read = "MATCH (c:Customer {region: \$region})-[:PLACED]->(o:Order) WITH c, sum(o.cents) AS score " +
            "WHERE score >= \$minimum RETURN c.id AS customer, score ORDER BY score DESC"
        graph.cypher("$read LIMIT 10", "west", 600)
        for (suffix in listOf(" LIMIT 11", " LIMIT 200", " DELETE c", "; RETURN c", " LIMIT 0")) {
            assertThrows(IllegalArgumentException::class.java) { graph.cypher(read + suffix, "west", 600) }
        }
        assertEquals(1, queries)
    }

    @Test
    fun `SQL returns only the declared shape and refuses extra rows rather than truncating`() {
        val reports = SalesReports()
        val source = "FROM customers c CROSS JOIN orders o WHERE c.region = :region AND :minimum > 0"
        for (projection in listOf("c.id AS name, 1 AS score", "c.id AS customer, null AS score",
            "c.id AS customer, 2.5 AS score", "c.id AS customer, 2147483648 AS score",
            "c.id AS customer, 1 AS score, c.region", "c.id AS customer, 1 AS score")) {
            assertThrows(IllegalArgumentException::class.java) {
                reports.sql("SELECT $projection $source", "west", 1)
            }
        }
    }

    @Test
    fun `a program cannot change a region pinned at dispatch`() {
        val env = ServiceEnvironment(ServiceCatalog.of(SalesReports()), Filter::class.java, Report::class.java)
            .withAccess { _, args -> args.path("region").stringValue() == "west" }
        val program = env.program("""
            function main(input) {
              var sql = "SELECT id AS customer, 1 AS score FROM customers WHERE region = :region AND 1 >= :minimum";
              return {rows: salesReports.sql(sql, "east", input.minimum)};
            }
        """.trimIndent())
        val outcome = ServiceSandbox(RhinoProvider()).run(env, program, Filter("west", 1))
        assertNull(outcome.value)
        assertEquals(Disposition.DENIED, outcome.receipts.single().disposition)
    }

    @Test
    fun `host checks the region before local SQL dispatch`() = pinnedRegion(RhinoProvider())

    @Test
    @EnabledIfEnvironmentVariable(named = "G_SANDBOX_SSH", matches = ".+")
    fun `host checks the region before remote SQL dispatch`() = pinnedRegion(RemoteProvider())

    private fun pinnedRegion(provider: SandboxProvider) {
        val entered = CopyOnWriteArrayList<String>()
        val proxy = ProxyFactory(SalesReports()).apply {
            isProxyTargetClass = true
            addAdvice(MethodInterceptor { call ->
                if (call.method.name == "sql") entered.add(call.arguments[1] as String)
                call.proceed()
            })
        }.proxy
        val env = ServiceEnvironment(ServiceCatalog.of(proxy), Filter::class.java, Report::class.java)
        // A host grant checks the argument at dispatch. The query still needs a caller-scoped data source.
        fun scope(region: String) = env.withAccess { _, args -> args.path("region").stringValue() == region }
        val west = scope("west")
        val saved = west.program(Files.readString(Path.of("alternative-g-service-catalog", "flows", "sql-totals.js")))
        val sandbox = ServiceSandbox(provider)
        val allowed = sandbox.run(west, saved, Filter("west", 600))
        assertSame(saved, allowed.program)
        assertEquals(Status.ACCEPTED, allowed.status)
        assertEquals(Disposition.RELEASED, allowed.receipts.single().disposition)
        assertEquals(Report(listOf(Score("C17", 1000), Score("C24", 1000), Score("C39", 600))), allowed.value)
        assertEquals(listOf("west"), entered.toList())

        val east = Filter("east", 900)
        val denied = sandbox.run(west, saved, east)
        assertSame(saved, denied.program)
        assertEquals("salesReports.sql", denied.receipts.single().operation)
        assertEquals(Disposition.DENIED, denied.receipts.single().disposition)
        // Letting the binding error escape must preserve the host authorization decision.
        assertEquals(Status.AUTHORIZATION_DENIED, denied.status)
        assertEquals(DenialPhase.BEFORE_INVOCATION, denied.receipts.single().denialPhase)
        assertNull(denied.value)
        assertEquals(listOf("west"), entered.toList())

        val granted = sandbox.run(scope("east"), saved, east)
        assertSame(saved, granted.program)
        assertEquals(Status.ACCEPTED, granted.status)
        assertEquals(Disposition.RELEASED, granted.receipts.single().disposition)
        assertEquals(Report(listOf(Score("C41", 1500))), granted.value)
        assertEquals(listOf("west", "east"), entered.toList())
        if (provider is RemoteProvider) {
            assertEquals(3, provider.sessions.map { it.worker }.distinct().size)
            assertEquals(1, provider.sessions.map { it.sha256 }.distinct().size)
        }
    }
}
