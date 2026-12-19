package com.embabel.agent.codemode.prototype.services.scenarios

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.util.UUID
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit.SECONDS

/** Disposable synthetic graph. Neither the seed nor the reader has a network or published ports. */
internal class Neo4jFixture private constructor() : AutoCloseable {
    private val reader = "query-graph-${UUID.randomUUID()}"
    private val seed = "$reader-seed"
    private val json = JsonMapper.builder().build()

    companion object {
        fun start(customers: List<Map<String, Any>>, orders: List<Map<String, Any>>): Neo4jFixture {
            val fixture = Neo4jFixture()
            try {
                fixture.initialize(customers, orders)
                return fixture
            } catch (failure: Throwable) {
                runCatching { fixture.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }
    }

    private fun initialize(customers: List<Map<String, Any>>, orders: List<Map<String, Any>>) {
        launch(seed)
        val create = """
            UNWIND ${'$'}customers AS item CREATE (c:Customer) SET c = item
            WITH count(*) AS n UNWIND ${'$'}orders AS item MATCH (c:Customer {id:item.customerId})
            CREATE (c)-[:PLACED]->(o:Order) SET o = item RETURN count(o) AS added
        """.trimIndent()
        val result = execute(seed, create, mapOf("customers" to customers, "orders" to orders))
        check(result.at("/results/0/data/0/row/0").intValue() == orders.size)
        docker("stop", "-t", "30", seed, timeout = 35)

        // Reopen the same anonymous data volume with database-enforced write refusal.
        launch(reader, "--volumes-from", seed, "-e", "NEO4J_server_databases_read__only=neo4j")
        val probe = post(reader, "CREATE (:WriteProbe)", emptyMap())
        val code = probe.at("/errors/0/code").stringValue()
        check(code == "Neo.ClientError.General.WriteOnReadOnlyAccessDatabase") { "Unexpected write probe: $code" }
    }

    fun read(statement: String, parameters: Map<String, Any>): List<Pair<String, Int>> {
        val result = execute(reader, statement, parameters).path("results").single()
        require(result.path("columns").toList().map { it.stringValue() } == listOf("customer", "score"))
        val rows = result.path("data")
        require(rows.isArray && rows.size() <= 10)
        return rows.toList().map { entry ->
            val row = entry.path("row")
            require(row.isArray && row.size() == 2 && row[0].isString && row[1].isIntegralNumber && row[1].canConvertToInt())
            row[0].stringValue() to row[1].intValue()
        }
    }

    private fun launch(name: String, vararg options: String) {
        docker(
            "run", "--pull=never", "-d", "--name", name, "--network=none", "--hostname=localhost", "--memory=1g",
            "-e", "NEO4J_AUTH=none", "-e", "NEO4J_db_transaction_timeout=5s",
            "-e", "NEO4J_dbms_security_allow__csv__import__from__file__urls=false",
            "-e", "NEO4J_server_memory_heap_max__size=384m", "-e", "NEO4J_server_memory_pagecache_size=128m",
            *options, "neo4j:5-community",
        )
        docker("exec", name, "bash", "-c",
            "for i in {1..80}; do wget -qT 1 -t 1 -O /dev/null http://127.0.0.1:7474/ && exit 0; sleep .5; done; exit 1",
            timeout = 45)
    }

    private fun execute(name: String, query: String, parameters: Map<String, Any>): JsonNode {
        val response = post(name, query, parameters)
        val errors = response.path("errors")
        check(errors.isArray && errors.isEmpty) { "Cypher failed: ${errors.at("/0/code")}" }
        return response
    }

    private fun post(name: String, query: String, parameters: Map<String, Any>): JsonNode {
        val statement = mapOf("statement" to query, "parameters" to parameters)
        val payload = json.writeValueAsString(mapOf("statements" to listOf(statement)))
        return json.readTree(docker(
            "exec", name, "wget", "-qO-", "-T", "10", "-t", "1", "--header=Content-Type: application/json",
            "--post-data=$payload", "http://127.0.0.1:7474/db/neo4j/tx/commit",
        ))
    }

    private fun docker(vararg args: String, timeout: Long = 15): ByteArray {
        val process = ProcessBuilder("docker", *args).redirectErrorStream(true).start()
        try {
            val output = FutureTask { process.inputStream.use { it.readNBytes(65_537) } }
            Thread.ofVirtual().inheritInheritableThreadLocals(false).start(output)
            check(process.waitFor(timeout, SECONDS)) { "Docker ${args.first()} timed out" }
            val bytes = output.get(1, SECONDS)
            check(bytes.size <= 65_536) { "Graph response too large" }
            check(process.exitValue() == 0) { "Docker ${args.first()} failed: ${bytes.decodeToString().take(240)}" }
            return bytes
        } finally {
            process.destroyForcibly()
        }
    }

    override fun close() {
        docker("rm", "-fv", reader, seed)
    }
}
