package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.annotation.CodeModeWrite
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.lisp.TypedLisp
import com.embabel.agent.codemode.prototype.lisp.wireJson
import com.embabel.agent.codemode.prototype.sandbox.api.Control
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.worker.GraalProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.environment.TestContexts
import com.embabel.agent.codemode.prototype.services.spi.JavaScript
import com.embabel.agent.codemode.prototype.services.spi.ServiceLanguage
import com.embabel.agent.spi.codemode.CodeModeProvider
import com.embabel.agent.spi.codemode.CodeModeRequest
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.mozilla.javascript.EvaluatorException
import org.mozilla.javascript.Parser
import org.opentest4j.AssertionFailedError
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.beans.factory.NoUniqueBeanDefinitionException
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import java.net.http.HttpClient
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.*
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean

// Rhino is test-scoped. A successful parse does not certify GraalVM execution.
private object PilotJavaScript : ServiceLanguage by JavaScript {
    override fun check(source: String, schema: ServiceSchema): SourceCheck = try {
        Parser().parse(source, "draft", 1)
        SourceCheck.SyntaxChecked
    } catch (e: EvaluatorException) {
        SourceCheck.Rejected(e.details().take(480), e.lineNumber().takeIf { it > 0 }, e.columnNumber().takeIf { it > 0 })
    }
}

internal fun languageReplay(route: String, fixture: ChangeFixture, source: String): FollowUpReport {
    val original = ServiceEnvironment(fixture.catalog, Unit::class.java, FollowUpReport::class.java)
    val env = if (route == "LISP") original.withLanguage(TypedLisp) else original
    val sandbox = ServiceSandbox(if (route == "LISP") TypedLisp else GraalProvider())
    val result = sandbox.run(env, env.program(source), Unit)
    check(result.status == Status.ACCEPTED)
    return checkNotNull(result.value)
}

// A separate, post-pilot prompt probe. No benchmark domain, example answers or task-specific helpers.
private val formattingGuide = """
    Use line breaks, indentation and small named steps. Avoid deeply nested expressions.
    Keep service receivers unchanged. Bind only service calls or Query values in let<-.
    Bind one calculation per line in a single ordinary let. Put the final record after the closing ].
    Example of pure code for an unrelated problem, assuming a list called books:
    (let [inprint (filter (fn [b] (:available b)) books)
          titles (map (fn [b] (:title b)) inprint)
          ordered (sort-by (fn [t] t) titles)]
      {:titles ordered})
    When you need one item per key, (distinct-by f xs) retains the first item.
    Write (fn [x] (:field x)) for a field accessor. Check each matching parenthesis before answering.
""".trimIndent()

private val sqlHint = " Aggregate line amounts and refunds separately by order before joining. " +
    "Count each order's net amount once in the customer total."

private class ScriptModel(private val source: String) : ChatModel {
    override fun call(prompt: org.springframework.ai.chat.prompt.Prompt): ChatResponse {
        val instructions = prompt.instructions.joinToString { it.text.orEmpty() }
        check("Lisp" in instructions && "JavaScript" !in instructions) { "Incorrect default language" }
        return ChatResponse(listOf(Generation(AssistantMessage(pilotJson.writeValueAsString(mapOf("source" to source))))))
    }
}

class LanguagePilotTest {
    @Test
    fun diagnosticsFollowTheSelectedSchemaWithoutReadingOrAuthorizing() {
        ChangeFixture(Portfolio.BASE, provider = null).use { fixture ->
            val selected = fixture.catalog.operations(setOf(Accounts::history))
            val env = ServiceEnvironment(selected, Unit::class.java, FollowUpReport::class.java)
                .withAccess { _, _ -> error("Checking a draft must not request authority") }
            val lisp = env.withLanguage(TypedLisp).languageServices
            val form = lisp.complete("(accounts/").single().call
            assertEquals("(accounts/history accounts)", form)
            assertTrue(form in lisp.instructions)
            assertTrue(":rows" in lisp.instructions)
            assertFalse("svc/" in lisp.instructions || "care" in lisp.instructions)
            assertEquals(SourceCheck.TypeChecked, lisp.check("(let<- [h $form] {:rows []})"))
            assertInstanceOf(SourceCheck.Rejected::class.java, lisp.check("(care/blocked care)"))
            assertInstanceOf(SourceCheck.Rejected::class.java, lisp.check("(let<- [h $form] 1)"))
            val diagnostic = assertInstanceOf(SourceCheck.Rejected::class.java, lisp.check("(let [x 1] x]"))
            assertEquals(1, diagnostic.line)
            assertTrue(checkNotNull(diagnostic.column) > 0)
            val js = env.withLanguage(PilotJavaScript).languageServices
            assertEquals("accounts.history()", js.signatures.single().call)
            assertEquals(SourceCheck.SyntaxChecked, js.check("function main(input) { return 42; }"))
            assertInstanceOf(SourceCheck.Rejected::class.java, js.check("function main("))
            assertTrue(fixture.attempts.isEmpty())
        }
    }

    @Test
    fun scannedAgentUsesJvmReadsAndRejectsWorkerDowngrade() {
        ChangeFixture(Portfolio.BASE, provider = null).use { fixture ->
            val source = """(let<- [h (accounts/history accounts) b (care/blocked care) s (stock/options stock)]
               {:rows [{:customer "count" :score (count h) :route (str (count b) "/" (count s))}]})"""
            val report = runPilotAction("Report counts", fixture.spring, ScriptModel(source), true, ChangeAgent::class.java, "Lisp")
            fixture.verifyCalls()
            assertEquals("count", report.rows.single().customer)
            assertTrue(report.rows.single().score > 0)
            val env = ServiceEnvironment(fixture.catalog, Unit::class.java, FollowUpReport::class.java).withLanguage(TypedLisp)
            val workerOnly = ServiceSandbox(TypedLisp, Control.SEPARATE_PROCESS)
            assertEquals(Status.REFUSED, workerOnly.run(env, env.program(source), Unit).status)
            val worker = ServiceEnvironment(fixture.catalog, Unit::class.java, FollowUpReport::class.java)
            assertEquals(Status.REFUSED, ServiceSandbox(TypedLisp).run(worker, worker.program(source), Unit).status)
            val denied = env.withAccess { _, _ -> false }
            assertEquals(Status.AUTHORIZATION_DENIED, ServiceSandbox(TypedLisp).run(denied, denied.program(source), Unit).status)
            fixture.verifyCalls()
        }
    }

    @Test
    fun explicitSandboxUsesItsOwnLanguage() {
        ChangeFixture(Portfolio.BASE, provider = TypedLisp).use { fixture ->
            val source = """(let<- [h (accounts/history accounts)] {:rows []})"""
            val report = runPilotAction("Just read history", fixture.spring, ScriptModel(source), true,
                ChangeAgent::class.java, "Lisp")
            assertTrue(report.rows.isEmpty())
            assertEquals(listOf("accounts.history"), fixture.completed)
        }
    }

    @Test
    fun explicitProviderWinsAndAmbiguityNeverSelectsTheDefault() {
        for (provider in listOf(TypedLisp, RhinoProvider())) {
            AnnotationConfigApplicationContext().use { spring ->
                spring.beanFactory.registerSingleton("runtime", provider)
                spring.beanFactory.registerSingleton("accounts", Accounts(emptyList()))
                spring.register(DefaultReads::class.java)
                spring.refresh()
                val context = TestContexts.registered()
                val source = if (provider === TypedLisp) "(let<- [h (accounts/history accounts)] (count h))"
                    else "function main(input) { return accounts.history().length; }"
                context.expectResponse(Draft(source))
                val invocation = spring.getBean(CodeModeProvider::class.java).invocation(CodeModeRequest(context))
                assertEquals(0, invocation.createObject<Int>("How many?"))
            }
        }
        AnnotationConfigApplicationContext().use { spring ->
            spring.beanFactory.registerSingleton("first", RhinoProvider())
            spring.beanFactory.registerSingleton("second", RhinoProvider())
            spring.register(DefaultReads::class.java)
            assertThrows(NoUniqueBeanDefinitionException::class.java) { spring.refresh() }
        }
    }

    class Ledger {
        @CodeModeWrite fun post(): Int = error("Unreachable")
    }

    @Test
    fun writeGrantCannotActivateInterpreterAndBadResultCannotTriggerRead() {
        val catalog = ServiceCatalog.of(Ledger()).allowWrite(Ledger::post) { true }
        assertThrows(IllegalArgumentException::class.java) {
            ServiceEnvironment(catalog, Unit::class.java, Int::class.java).withLanguage(TypedLisp)
        }
        ChangeFixture(Portfolio.BASE, provider = null).use { fixture ->
            val env = ServiceEnvironment(fixture.catalog, Unit::class.java, Int::class.java).withLanguage(TypedLisp)
            val invalid = env.program("""(let<- [h (accounts/history accounts)] "wrong")""")
            assertNotEquals(Status.ACCEPTED, ServiceSandbox(TypedLisp).run(env, invalid, Unit).status)
            assertTrue(fixture.attempts.isEmpty())
        }
    }

    @Test
    fun projectionBoundsApplyDuringTraversal() {
        val stop = AtomicBoolean()
        val manyBytes = "é".repeat(140_000)
        assertThrows(IllegalArgumentException::class.java) { wireJson(listOf(manyBytes), stop) }
        val deep = (1..66).fold(0L as Any) { previous, _ -> listOf(previous) }
        assertThrows(IllegalArgumentException::class.java) { wireJson(deep, stop) }
        assertThrows(IllegalArgumentException::class.java) { wireJson(Double.NaN, stop) }
        assertThrows(IllegalStateException::class.java) { wireJson(listOf("a"), AtomicBoolean(true)) }
        assertEquals("""{"n":[2]}""", wireJson(mapOf("n" to listOf(2L)), stop))
    }

    @Test
    fun typedQueryThenConditionalReads() {
        for (name in sqlCases) {
            val queryOnly = name == "QUERY_ONLY"
            val case = if (queryOnly) SalesCase.ORIGINAL else SalesCase.valueOf(name)
            FollowUpFixture(case, null).use { fixture ->
                val full = """(let<- [scores (salesReports/sql salesReports "WITH l AS (SELECT order_id,sum(cents) AS n FROM lines GROUP BY order_id), r AS (SELECT order_id,sum(cents) AS n FROM refunds GROUP BY order_id) SELECT c.id AS customer, sum(l.n-coalesce(r.n,0)) AS score FROM customers c JOIN orders o ON o.customer_id=c.id JOIN l ON o.id=l.order_id LEFT JOIN r ON o.id=r.order_id WHERE c.region=:region AND o.state='PAID' GROUP BY c.id HAVING sum(l.n-coalesce(r.n,0))>=:minimum ORDER BY score DESC, customer" "west" 600)
                    rows (sequence (map (fn [x] (let [id (:customer x) n (:score x)]
                      (if (>= n 900)
                        (let<- [active (incidentDesk/active incidentDesk id)
                                route (if active (supportTeam/owner supportTeam id) (offerDesk/quote offerDesk id))]
                           {:customer id :score n :route route})
                        (let<- [route (offerDesk/quote offerDesk id)] {:customer id :score n :route route})))) scores))]
                    {:rows rows})"""
                val source = if (queryOnly) full.substringBefore("rows (sequence") +
                    """] {:rows (map (fn [r] {:customer (:customer r) :score (:score r) :route "none"}) scores)})"""
                    else full
                val env = ServiceEnvironment(fixture.catalog, Unit::class.java, FollowUpReport::class.java)
                assertEquals(SourceCheck.TypeChecked, env.withLanguage(TypedLisp).languageServices.check(source))
                val question = if (queryOnly) QUERY_CONTROL else QUESTION
                val report = runPilotAction(question, fixture.spring, ScriptModel(source), true, language = "Lisp")
                fixture.verify("Lisp", report, queryOnly = queryOnly)
            }
        }
    }

    private val sqlCases = listOf("ORIGINAL", "ORDER_PENDING", "EMPTY", "QUERY_ONLY")

    // Independent of the new drafts. Use the existing worker recordings as JavaScript controls.
    private fun references(sql: Boolean, includeWorker: Boolean) {
        if (sql) typedQueryThenConditionalReads()
        else ChangeJob.entries.forEach { LispReferenceTest().suppliedProgramMatchesAllPortfolios(it) }
        if (!includeWorker) return
        val file = if (sql) "follow-up/pilot/four-sql.jsonl" else "recovery/four-recovery.jsonl"
        val prior = Files.readAllLines(Path.of("services/flows", file)).map { pilotJson.readTree(it) }
            .filter { it.required("route").asString() == "CODE_MODE" && it.required("repeat").intValue() == 1 }
            .associate { it.required("case").asString() to it.required("source").stringValue() }
        if (sql) for (name in sqlCases) {
            val queryOnly = name == "QUERY_ONLY"
            val case = if (queryOnly) SalesCase.ORIGINAL else SalesCase.valueOf(name)
            FollowUpFixture(case, GraalProvider()).use { fixture ->
                val env = ServiceEnvironment(fixture.catalog, Unit::class.java, FollowUpReport::class.java)
                val result = ServiceSandbox(GraalProvider()).run(env, env.program(prior.getValue(name)), Unit)
                fixture.verify("JavaScript", checkNotNull(result.value), queryOnly = queryOnly)
            }
        } else for (job in ChangeJob.entries) for (portfolio in Portfolio.entries) {
            ChangeFixture(portfolio, provider = GraalProvider()).use { fixture ->
                val source = prior.getValue("${job.name}_${portfolio.name}")
                fixture.verify(job, languageReplay("CODE_MODE", fixture, source))
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_CHECK_REFERENCES", matches = "1")
    fun referencePrograms() {
        references(sql = true, includeWorker = true)
        references(sql = false, includeWorker = true)
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_LANGUAGE_PILOT", matches = "sql|recovery")
    fun paid() {
        val suite = System.getenv("CODE_MODE_LANGUAGE_PILOT")
        val output = Path.of(checkNotNull(System.getenv("CODE_MODE_LANGUAGE_OUTPUT")))
        val key = checkNotNull(System.getenv("OPENAI_API_KEY"))
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
        val guided = System.getenv("CODE_MODE_LANGUAGE_GUIDE") == "1"
        references(suite == "sql", includeWorker = !guided)
        val cases = if (suite == "sql") sqlCases
            else ChangeJob.entries.flatMap { job -> Portfolio.entries.map { "${job.name}_${it.name}" } }
        Files.writeString(output, "", CREATE_NEW)
        for (repeat in 1..2) for ((index, case) in cases.withIndex()) {
            val routes = if (guided) listOf("LISP")
                else if ((repeat + index) % 2 == 1) listOf("LISP", "CODE_MODE") else listOf("CODE_MODE", "LISP")
            for (route in routes) {
                val model = PilotOpenAi(client, key, true, "gpt-6-luna", true)
                val row = trial(case, repeat, route, model, suite == "sql", guided)
                Files.writeString(output, pilotJson.writeValueAsString(row) + "\n", APPEND)
                println("Language trial $case $repeat $route ${row["outcome"]} ${model.turns.size} turns")
                check(model.turns.isNotEmpty() && model.turns.none { it.status in setOf(401,403,404,429) }) {
                    "No provider call or account failure. Retaining the incomplete run."
                }
            }
        }
    }

    private fun trial(case: String, repeat: Int, route: String, model: PilotOpenAi, sql: Boolean, guided: Boolean): Map<String, Any?> {
        val started = Instant.now()
        val timer = System.nanoTime()
        val lisp = route == "LISP"
        val provider = if (lisp) null else GraalProvider()
        val drafts = mutableListOf<Map<String, Any?>>()
        val attempts = mutableListOf<String>()
        val completed = mutableListOf<String>()
        val queryOnly = case == "QUERY_ONLY"
        val job = if (sql) null else ChangeJob.valueOf(case.substringBefore('_'))
        val request = job?.question ?: ((if (queryOnly) QUERY_CONTROL else QUESTION) + sqlHint)
        val question = if (guided) "$formattingGuide\n$request" else request
        val language = if (lisp) "Lisp" else "JavaScript"
        val adapter = if (lisp) TypedLisp else PilotJavaScript
        var report: FollowUpReport? = null
        var outcome = "error"
        var detail: String? = null
        var task = question
        var source: String? = null
        // These fixtures are immutable, synthetic and read-only. Each repair gets fresh quotas.
        // The grading oracle runs only after an answer, outside the repair path.
        for (round in 0..2) {
            val before = model.turns.size
            var draft: String? = null
            var checkFailure: String? = null
            fun record(code: String, catalog: ServiceCatalog) {
                check(draft == null)
                draft = code
                source = code
                val services = ServiceEnvironment(catalog, Unit::class.java, FollowUpReport::class.java)
                    .withLanguage(adapter).languageServices
                when (val result = services.check(code)) {
                    is SourceCheck.Rejected -> {
                        checkFailure = buildString {
                            append(result.message)
                            result.line?.let { append(" at line $it") }
                            result.column?.let { append(", column $it") }
                        }.take(480)
                        throw IllegalArgumentException("Draft check failed")
                    }
                    SourceCheck.Unavailable -> error("This comparison requires a draft checker")
                    SourceCheck.SyntaxChecked, SourceCheck.TypeChecked -> Unit
                }
            }
            try {
                if (job == null) {
                    val sales = if (queryOnly) SalesCase.ORIGINAL else SalesCase.valueOf(case)
                    FollowUpFixture(sales, provider).use { fixture ->
                        try {
                            report = runPilotAction(task, fixture.spring, model, true, language = language) { record(it, fixture.catalog) }
                            fixture.verify(route, checkNotNull(report), queryOnly = queryOnly)
                        } finally {
                            attempts += fixture.attempts
                            completed += fixture.operations
                        }
                    }
                } else {
                    ChangeFixture(Portfolio.valueOf(case.substringAfter('_')), provider = provider).use { fixture ->
                        try {
                            report = runPilotAction(task, fixture.spring, model, true, ChangeAgent::class.java, language) { record(it, fixture.catalog) }
                            fixture.verify(job, checkNotNull(report))
                        } finally {
                            attempts += fixture.attempts
                            completed += fixture.completed
                        }
                    }
                }
                outcome = "correct"
                detail = null
            } catch (e: AssertionFailedError) {
                if (report != null) outcome = "wrong"
                detail = e.javaClass.simpleName
            } catch (e: Exception) {
                detail = e.javaClass.simpleName
                if (model.turns.lastOrNull()?.stopReason in setOf("refusal", "content_filter")) outcome = "refusal"
            }
            if (draft == null) break
            val stage = if (checkFailure != null) "CHECK" else if (report == null) "EXECUTION" else "ANSWER"
            drafts += mapOf("source" to draft, "stage" to stage, "diagnostic" to checkFailure,
                "attemptedReads" to attempts.size, "completedReads" to completed.size)
            check(model.turns.size == before + 1)
            if (report != null || outcome == "refusal" || round == 2) break
            val problem = checkFailure ?: "Execution did not return a valid report. Check your calls, data types and result shape."
            task = "$question\nYour previous program was:\n$draft\n$problem\nReturn a complete corrected program."
        }
        return linkedMapOf(
            "case" to case, "repeat" to repeat, "route" to route, "startedAt" to started.toString(),
            "worker" to (provider?.profile?.name ?: TypedLisp.profile.name),
            "guided" to guided, "variant" to if (sql) "structured_with_sql_hint" else "structured",
            "elapsedMs" to Duration.ofNanos(System.nanoTime() - timer).toMillis(),
            "outcome" to outcome, "detail" to detail, "report" to report, "source" to source, "drafts" to drafts,
            "attemptedServiceCalls" to attempts, "completedServiceCalls" to completed,
            "modelTurns" to model.turns.map { turn ->
                mapOf("startedAt" to turn.startedAt.toString(), "elapsedMs" to turn.elapsedMs,
                    "httpStatus" to turn.status, "model" to turn.model, "stopReason" to turn.stopReason,
                    "usage" to turn.usage, "rawUsage" to turn.rawUsage)
            })
    }
}
