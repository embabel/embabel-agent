package com.embabel.agent.codemode.prototype.services.scenarios

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.opentest4j.AssertionFailedError
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.Prompt
import java.net.http.HttpClient
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.time.Duration
import java.time.Instant

private fun runPrefetch(job: ChangeJob, fixture: ChangeFixture, model: ChatModel): FollowUpReport {
    val history = fixture.spring.getBean(Accounts::class.java).history()
    val blocked = fixture.spring.getBean(Care::class.java).blocked()
    val options = fixture.spring.getBean(Stock::class.java).options()
    val data = pilotJson.writeValueAsString(mapOf("history" to history, "blocked" to blocked, "options" to options))
    val descriptions = fixture.catalog.functions.joinToString("\n") { it.description }
    val prompt = "${job.question}\n" +
        "The three services were already read exactly once for you. Use their results below. Finish with the required JSON report.\n" +
        "$descriptions\n$data"
    return readReport(checkNotNull(model.call(Prompt(prompt)).result.output.text))
}

class RecoveryBatchTest {
    @Test
    fun prefetchedResultsReachTheModel() {
        for (job in ChangeJob.entries) for (portfolio in Portfolio.entries) {
            val expectedData = ChangeFixture(portfolio).use { reference ->
                pilotJson.readTree(pilotJson.writeValueAsString(mapOf(
                    "history" to reference.spring.getBean(Accounts::class.java).history(),
                    "blocked" to reference.spring.getBean(Care::class.java).blocked(),
                    "options" to reference.spring.getBean(Stock::class.java).options(),
                )))
            }
            ChangeFixture(portfolio).use { fixture ->
                var turns = 0
                val model = ChatModel { prompt ->
                    turns++
                    val content = prompt.instructions.single().text.orEmpty()
                    val data = pilotJson.readTree(content.substringAfterLast('\n'))
                    assertEquals(expectedData, data)
                    assertEquals(setOf("history", "blocked", "options"), data.propertyNames().toSet())
                    require(data.path("history").isArray && data.path("history").size() > 0)
                    require(data.path("options").isArray && data.path("options").size() > 0)
                    require(data.path("blocked").isArray)
                    ChatResponse(listOf(Generation(AssistantMessage(pilotJson.writeValueAsString(fixture.expected(job))))))
                }
                val report = runPrefetch(job, fixture, model)
                fixture.verify(job, report)
                assertEquals(1, turns)
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_RECOVERY_PREFETCH", matches = "1")
    fun paid() {
        val key = checkNotNull(System.getenv("OPENAI_API_KEY")) { "OPENAI_API_KEY is required" }
        val output = Path.of(checkNotNull(System.getenv("CODE_MODE_CHANGE_OUTPUT")) { "Output path required" })
        Files.writeString(output, "", CREATE_NEW)
        val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
        for (repeat in 1..2) for (job in ChangeJob.entries) for (portfolio in Portfolio.entries) {
            val model = PilotOpenAi(client, key, structured = true, modelId = "gpt-6-luna", draft = false)
            val started = Instant.now()
            val timer = System.nanoTime()
            var outcome = "error"
            var detail: String? = null
            var report: FollowUpReport? = null
            var attempts = emptyList<String>()
            var completed = emptyList<String>()
            try {
                ChangeFixture(portfolio).use { fixture ->
                    try {
                        report = runPrefetch(job, fixture, model)
                        fixture.verify(job, checkNotNull(report))
                        outcome = "correct"
                    } finally {
                        attempts = fixture.attempts.toList()
                        completed = fixture.completed.toList()
                    }
                }
            } catch (failure: AssertionFailedError) {
                outcome = if (report == null) "error" else "wrong"
                detail = failure.javaClass.simpleName
            } catch (failure: Exception) {
                detail = failure.javaClass.simpleName
                if (model.turns.lastOrNull()?.stopReason in setOf("refusal", "content_filter")) outcome = "refusal"
            }
            val row = linkedMapOf(
                "variant" to "structured", "repeat" to repeat, "case" to "${job.name}_${portfolio.name}",
                "route" to "PREFETCH", "startedAt" to started.toString(),
                "elapsedMs" to Duration.ofNanos(System.nanoTime() - timer).toMillis(),
                "outcome" to outcome, "detail" to detail, "report" to report, "source" to null,
                "attemptedServiceCalls" to attempts, "completedServiceCalls" to completed,
                "modelTurns" to model.turns.map { turn ->
                    mapOf("startedAt" to turn.startedAt.toString(), "elapsedMs" to turn.elapsedMs,
                        "httpStatus" to turn.status, "model" to turn.model, "stopReason" to turn.stopReason,
                        "usage" to turn.usage)
                },
            )
            Files.writeString(output, pilotJson.writeValueAsString(row) + "\n", APPEND)
            check(model.turns.none { it.status in setOf(401, 403, 404, 429) }) {
                "Provider rejected access or rate-limited the run. Attempted trials retained."
            }
        }
    }
}
