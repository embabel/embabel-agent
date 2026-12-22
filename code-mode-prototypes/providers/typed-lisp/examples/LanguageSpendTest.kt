package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.codemode.prototype.lisp.TypedLisp
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.worker.GraalProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.environment.TestContexts
import com.embabel.agent.codemode.prototype.services.languages.LispLanguage
import com.embabel.agent.codemode.prototype.services.languages.ParsedJavaScript
import com.embabel.agent.codemode.prototype.services.spi.ServiceLanguage
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import java.net.http.HttpClient
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.time.Duration

private const val MODEL = "gpt-6-luna"
private const val TASK = QUESTION + " Aggregate lines and refunds separately by order before joining. " +
    "Use literal arguments for region and minimum in the SQL call."

// Change only a recognizable pair of adjacent literal arguments. Never claim a fault for a missed match.
private fun corruptMinimum(source: String, lisp: Boolean): String {
    val pair = if (lisp) Regex("""("west"\s+)600(?=\s*\))""")
        else Regex("""((?:"west"|'west')\s*,\s*)600(?=\s*\))""")
    val hit = pair.findAll(source).singleOrNull() ?: return source
    val operation = if (lisp) "(salesReports/sql" else "salesReports.sql"
    if (operation !in source.substring(0, hit.range.first)) return source
    return source.replaceRange(hit.range, hit.groupValues[1] + "\"invalid\"")
}

// A diagnostic can include application metadata or a fragment of source. Keep only a category in the evidence.
private fun diagnosticKind(error: SourceCheck.Rejected): String = when {
    "expects integer, got string" in error.message || "a string stands where Int is expected" in error.message ->
        "string_for_integer"
    "unclosed form" in error.message -> "unclosed_form"
    else -> "other"
}

private class Trace(val route: String, val inject: Boolean, private val language: ServiceLanguage) :
    ServiceLanguage by language {
    val tools = LanguageToolTrace()
    var injected = false
    var feedback = false
    var elapsed = 0L
    var firstDiagnostic: String? = null
    val checks = mutableListOf<String>()
    private var original: String? = null
    private var selected: ServiceSchema? = null

    // Outside the timer, establish whether the model's original draft already failed the same checker.
    fun originalCheck(): String? = original?.let {
        language.check(it, checkNotNull(selected)).javaClass.simpleName
    }

    override fun check(source: String, schema: ServiceSchema): SourceCheck {
        selected = schema
        val start = System.nanoTime()
        val result = language.check(source, schema)
        elapsed += System.nanoTime() - start
        checks += if (result is SourceCheck.Rejected) {
            if (firstDiagnostic == null) firstDiagnostic = diagnosticKind(result)
            "rejected"
        } else result.javaClass.simpleName
        return result
    }

    fun observing(model: PilotModel) = ChatModel { prompt ->
        if (prompt.instructions.any { "Correct the previous draft." in it.text.orEmpty() }) feedback = true
        val response = model.call(prompt)
        if (!inject || model.turns.size != 1) return@ChatModel response
        val source = pilotJson.readTree(response.result.output.text!!).required("source").stringValue()
        val changed = corruptMinimum(source, route == "Lisp")
        if (source == changed) return@ChatModel response
        injected = true
        original = source
        val body = pilotJson.writeValueAsString(mapOf("source" to changed))
        ChatResponse(listOf(Generation(AssistantMessage(body))))
    }
}

private const val SALES_QUERY = """function main(input) {
    salesReports.sql("SELECT :region AS customer, :minimum AS score", "west", 600);
    return {rows: []};
}"""

class LanguageSpendTest {
    @Test
    fun literalMinimumFailsBeforeExecution() {
        FollowUpFixture(SalesCase.ORIGINAL, RhinoProvider()).use { fixture ->
            val env = ServiceEnvironment(fixture.catalog, Unit::class.java, FollowUpReport::class.java)
                .withLanguage(ParsedJavaScript)
            assertEquals(SourceCheck.CallsChecked, env.languageServices.check(SALES_QUERY))
            val context = TestContexts.registered()
            context.expectResponse(Draft(corruptMinimum(SALES_QUERY, false)))
            val failure = assertThrows(DraftRejectedException::class.java) {
                ServicePrograms(context).write(env, TASK, DraftChecks())
            }
            assertEquals("string_for_integer", diagnosticKind(failure.diagnostic))
            assertTrue(fixture.attempts.isEmpty())
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_GRAAL_HOME", matches = ".+")
    fun dynamicMinimumIsDeniedAtTheHost() {
        val provider = GraalProvider()
        FollowUpFixture(SalesCase.ORIGINAL, provider).use { fixture ->
            val env = ServiceEnvironment(fixture.catalog, String::class.java, FollowUpReport::class.java)
                .withLanguage(ParsedJavaScript)
            val source = SALES_QUERY.replace("600", "input")
            assertInstanceOf(SourceCheck.Passed::class.java, env.languageServices.check(source))
            val outcome = ServiceSandbox(provider).run(env, env.program(source), "invalid")
            val receipt = outcome.receipts.single()
            assertEquals("salesReports.sql", receipt.operation)
            assertEquals(Disposition.DENIED, receipt.disposition)
            assertNull(receipt.denialPhase)
            assertTrue(fixture.attempts.isEmpty())
            assertNull(outcome.value)
        }
    }

    @Test fun faultTargetsTheBoundArgumentOnly() {
        val statement = "\"select 600\""
        assertEquals("""salesReports.sql($statement, "west", "invalid")""",
            corruptMinimum("""salesReports.sql($statement, "west", 600)""", false))
        assertEquals("""(salesReports/sql salesReports $statement "west" "invalid")""",
            corruptMinimum("""(salesReports/sql salesReports $statement "west" 600)""", true))
        val indirect = """salesReports.sql(q, region, floor)"""
        assertEquals(indirect, corruptMinimum(indirect, false))
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SPEND_OUTPUT", matches = ".+")
    fun compareFreshDraftsAndNativeCalls() {
        val output = Path.of(System.getenv("CODE_MODE_SPEND_OUTPUT"))
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
        val key = checkNotNull(System.getenv("OPENAI_API_KEY"))
        val routes = listOf("JavaScript", "Lisp", "Tools")
        val rounds = System.getenv("CODE_MODE_SPEND_ROUNDS")?.toInt() ?: 3
        require(rounds in 1..3)
        Files.createFile(output)
        // Give each route one turn in each position. Alternate which condition goes first.
        for (round in 1..rounds) for (inject in listOf(round % 2 == 0, round % 2 != 0)) {
            for (index in routes.indices) {
                val route = routes[(index + round - 1) % routes.size]
                val model = PilotOpenAi(client, key, true, MODEL, draft = route != "Tools")
                val row = trial(model, round, route, inject)
                Files.writeString(output, pilotJson.writeValueAsString(row) + "\n", APPEND)
                println("Trial $round $route injected=${row["injected"]} passed=${row["passed"]} turns=${model.turns.size}")
                check(model.turns.isNotEmpty() && model.turns.none { it.status in setOf(400, 401, 403, 404, 429) }) {
                    "No provider call or request refused. Preserved the partial file."
                }
            }
        }
    }

    private fun trial(model: PilotOpenAi, round: Int, route: String, inject: Boolean): Map<String, Any?> {
        val tools = route == "Tools"
        val trace = Trace(route, inject, if (route == "Lisp") LispLanguage else ParsedJavaScript)
        val provider = if (route == "Lisp") TypedLisp else GraalProvider()
        val checks = if (tools) null else DraftChecks(maxRepairs = 1)
        FollowUpFixture(SalesCase.ORIGINAL, provider, checks = checks, language = trace).use { fixture ->
            var failure: String? = null
            var receipts = emptyList<String>()
            val started = System.nanoTime()
            val report = try {
                if (tools) languageToolRun(fixture, model, TASK, inject, trace.tools)
                else runPilotAction(TASK, fixture.spring, trace.observing(model), true, language = route)
            } catch (e: AssertionError) {
                failure = "invalid_call_or_action"
                null
            } catch (e: Exception) {
                val cause = generateSequence<Throwable>(e) { it.cause }.last()
                if (cause is CodeModeException) {
                    failure = cause.outcome.status.name
                    receipts = cause.outcome.receipts.take(8).map { it.disposition.name }
                } else failure = cause.javaClass.simpleName
                null
            }
            val elapsed = Duration.ofNanos(System.nanoTime() - started).toMillis()
            if (report != null) try {
                fixture.verify(route, report)
            } catch (e: AssertionError) {
                failure = "wrong_report_or_calls"
            }
            val rejected = if (tools) trace.tools.rejections else trace.checks.count { it == "rejected" }
            return mapOf(
                "model" to MODEL, "round" to round, "route" to route,
                "scenario" to if (inject) "invalid-minimum" else "clean",
                "injected" to if (tools) trace.tools.injected else trace.injected,
                "rejected" to rejected,
                "firstDiagnostic" to if (tools && rejected > 0) "minimum_type" else trace.firstDiagnostic,
                "feedback" to if (tools) trace.tools.feedbackSeen else trace.feedback,
                "retry" to if (tools) trace.tools.retryAfterFeedback else (trace.feedback && trace.checks.size > 1),
                "sqlRequests" to if (tools) trace.tools.sqlRequests else null,
                "sqlRetryTurn" to trace.tools.sqlRetryTurn,
                "originalCheck" to trace.originalCheck(), "checks" to trace.checks,
                "passed" to (failure == null && report != null), "failure" to failure,
                "receipts" to receipts, "reads" to fixture.attempts.size,
                "elapsedMs" to elapsed, "checkMs" to Duration.ofNanos(trace.elapsed).toMillis(),
                "turns" to model.turns.map { turn -> mapOf(
                    "status" to turn.status, "elapsedMs" to turn.elapsedMs,
                    "input" to turn.usage["provider_prompt_tokens"], "cached" to turn.usage["cache_read_input_tokens"],
                    "written" to turn.usage["cache_creation_input_tokens"], "output" to turn.usage["output_tokens"],
                    "reasoning" to turn.rawUsage?.path("completion_tokens_details")?.get("reasoning_tokens"),
                ) },
            )
        }
    }
}
