package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.api.Program
import com.embabel.agent.codemode.prototype.services.api.ServicePrograms
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.domain.io.UserInput
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Path

@Agent(description = "Write a parameterized report against one application service")
internal class QueryAuthor(private val environment: ServiceEnvironment<Filter, Report>) {
    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Create a reusable query program")
    fun draft(request: UserInput, context: OperationContext): Program =
        ServicePrograms(context).write(environment, request.content)
}

private enum class Question(val flow: String, val task: String) {
    LEADERS("sql-leaders",
        "Return just the top spenders, including all ties at rank one. Use CTEs and a DENSE_RANK window. "),
    TOTALS("sql-totals", "Return every customer meeting the threshold. "),
    GRAPH("graph-totals", "Return every customer meeting the threshold. Put region on the Customer pattern itself. ");

    fun request() = UserInput(
        "For customers in input.region with paid orders, compute total net paid cents per customer as score. " +
            "Only include scores at least input.minimum. " +
            (if (this == GRAPH) "Use the graph, with the PAID state as a single-quoted string. "
             else "Net is line cents less refunds. Sum lines and refunds independently per order before joining. ") +
            task + "Sort by score descending then customer id ascending. Do all aggregation, filtering, ranking and " +
            "sorting in the query. Call the service exactly once. Bind the two input fields separately and " +
            "return its rows unchanged in the report. Never interpolate input into the query text."
    )
}

class QueryProgramTest {
    private val json = jacksonObjectMapper()
    private val cases = listOf(Filter("west", 600), Filter("west", 601), Filter("east", 900), Filter("west", 1001))

    @Test
    fun `recorded programs ask different questions of one SQL bean`() = sql(null)

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SCENARIO_AUTHOR", matches = ".+")
    fun `two fresh programs use the same SQL bean through remote workers`(@TempDir directory: Path) = sql(directory)

    private fun sql(directory: Path?) {
        val reports = SalesReports()
        val first = exercise(Question.LEADERS, directory, mapOf("sqlite" to reports))
        val second = exercise(Question.TOTALS, directory, mapOf("sqlite" to reports))
        assertNotEquals(first, second)
        assertTrue(Regex("(?i)\\bWITH\\b").containsMatchIn(first))
        assertTrue(Regex("(?i)DENSE_RANK\\s*\\(").containsMatchIn(first))
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_QUERY_NEO4J", matches = "1")
    fun `recorded graph program reads stored orders`() = graph(null)

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_VIRTUAL_QUERY", matches = ".+")
    fun `recorded graph program reads on demand orders`() {
        VirtualQuery().use { virtual ->
            exercise(Question.GRAPH, null, mapOf("virtual" to OrderGraph(virtual::read)))
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_QUERY_NEO4J", matches = "1")
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SCENARIO_AUTHOR", matches = ".+")
    fun `one fresh graph program with remote workers`(@TempDir directory: Path) = graph(directory)

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_QUERY_NEO4J", matches = "1")
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    fun `remote replay checks the identical graph program across configured backends`() = graph(null, true)

    private fun graph(directory: Path?, replayRemote: Boolean = false) {
        Neo4jFixture.start(Storefront.nodes, Storefront.purchases).use { db ->
            val includeVirtual = (directory != null || replayRemote) && !System.getenv("CODE_MODE_VIRTUAL_QUERY").isNullOrBlank()
            (if (includeVirtual) VirtualQuery() else null).use { virtual ->
                val backends = mutableMapOf("neo4j" to OrderGraph(db::read))
                if (virtual != null) backends["virtual"] = OrderGraph(virtual::read)
                exercise(Question.GRAPH, directory, backends, replayRemote)
            }
        }
    }

    private fun exercise(
        question: Question,
        directory: Path?,
        services: Map<String, Any>,
        replayRemote: Boolean = false,
    ): String {
        val proof = ScenarioProof(question.flow, directory, replayRemote)
        val statements = mutableSetOf<String>()
        val environments = services.mapValues { (_, bean) ->
            val catalog = ServiceCatalog.of(proof.proxy(bean))
            ServiceEnvironment(catalog, Filter::class.java, Report::class.java).withAssessment { input, result, calls ->
                val call = calls.singleOrNull() ?: return@withAssessment Assessment.Rejected("Expected one call")
                val args = call.arguments
                statements.add(args.path("statement").stringValue())
                if (args.path("region").stringValue() == input.region && args.path("minimum").intValue() == input.minimum &&
                    !call.isWrite && call.value == json.valueToTree<JsonNode>(result.rows)
                ) Assessment.Supported(result) else Assessment.Rejected("Rows or arguments changed")
            }
        }
        val saved = proof.action(QueryAuthor(environments.values.first()), question.request(), Program::class.java)
        for ((backend, env) in environments) {
            for (input in cases) {
                // Bind the requested argument values on the host before dispatch, including on replay.
                val scoped = env.withAccess { _, args ->
                    args.path("region").stringValue() == input.region && args.path("minimum").intValue() == input.minimum
                }
                val outcome = proof.sandbox.run(scoped, saved, input)
                proof.record("$backend $input", outcome, saved)
                assertEquals(Status.ACCEPTED, outcome.status, "$backend $input ${outcome.gaps}")
                assertEquals(oracle(input, question == Question.LEADERS), outcome.value)
                assertEquals(1, outcome.receipts.size)
            }
        }
        proof.finish(saved, "C17")
        return statements.single()
    }

    // Only test code knows the expected business answer. The bridge checks fidelity, not query intent.
    private fun oracle(input: Filter, leaders: Boolean): Report {
        val eligible = Storefront.customers.filter { it.second == input.region }.mapNotNull { (id, _) ->
            val paid = Storefront.orders.filter { it.customer == id && it.state == "PAID" }
            if (paid.isEmpty()) null else Score(id, paid.sumOf { it.net })
        }.filter { it.score >= input.minimum }.sortedWith(compareByDescending<Score> { it.score }.thenBy { it.customer })
        return Report(if (leaders) eligible.takeWhile { it.score == eligible.first().score } else eligible)
    }
}
