package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.GraalProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.opentest4j.AssertionFailedError
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import java.nio.file.Files
import java.nio.file.Path

data class HoldoutCase(
    val name: String,
    val spending: List<Spending>,
    val blocked: List<String>,
    val options: List<Replacement>,
    val expected: Map<String, FollowUpReport>,
) {
    fun snapshot() = ChangeSnapshot(spending, blocked, options)

    // Counterfactual only. Keep the service schema, task and expected report unchanged.
    fun onTimeSnapshot(): ChangeSnapshot {
        val deadlines = spending.associate { it.customer to it.deadline }
        return snapshot().copy(options = options.filter { it.days <= deadlines.getValue(it.customer) })
    }
}

class HoldoutTest {
    internal fun cases(): List<HoldoutCase> {
        val path = Path.of("services", "flows", "recovery", "holdout.json")
        val cases = pilotJson.readValue(Files.readString(path), Array<HoldoutCase>::class.java).toList()
        require(cases.size == 6 && cases.map { it.name }.distinct().size == cases.size)
        require(cases.all { it.expected.keys == ChangeJob.entries.map { job -> job.name }.toSet() })
        return cases
    }

    @Test
    fun fixedActionMatchesHoldoutOracle() {
        for (case in cases()) for (job in ChangeJob.entries) {
            ChangeFixture(Portfolio.BASE, case.snapshot()).use { fixture ->
                val spring = fixture.spring
                val action = FixedRecovery(spring.getBean(Accounts::class.java),
                    spring.getBean(Care::class.java), spring.getBean(Stock::class.java))
                assertEquals(case.expected.getValue(job.name), action.review(job), "${case.name} $job")
                fixture.verifyCalls()
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_RECOVERY_HOLDOUT", matches = "1")
    fun replayDraftsOnHoldout() = replay("holdout-results", HoldoutCase::snapshot)

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_RECOVERY_HOLDOUT", matches = "1")
    fun removeOnlyLateOptions() = replay("on-time-results", HoldoutCase::onTimeSnapshot)

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_GRAAL_REPLAY", matches = ".+")
    fun replayGraalDrafts() = replay("graal-results", HoldoutCase::snapshot, GraalProvider(),
        Path.of(System.getenv("CODE_MODE_GRAAL_REPLAY")))

    private fun replay(
        name: String, input: (HoldoutCase) -> ChangeSnapshot,
        provider: SandboxProvider = RhinoProvider(),
        path: Path = Path.of("services", "flows", "recovery", "live.jsonl"),
    ) {
        val trials = Files.readAllLines(path).filter { it.isNotBlank() }.map { pilotJson.readTree(it) }
            .filter { it.path("route").stringValue() == "CODE_MODE" }
        val drafts = trials.filter { it.path("source").isString }
        if (provider is GraalProvider) {
            require(trials.size == 12 && trials.all { it.path("worker").stringValue() == provider.profile.name })
            require(drafts.isNotEmpty())
        } else require(drafts.size == 10) { "Expected ten captured code-mode drafts, found ${drafts.size}" }
        val cases = cases()
        val records = mutableListOf<Map<String, Any?>>()
        for (draft in drafts) {
            val original = draft.path("case").stringValue()
            val job = ChangeJob.valueOf(original.substringBefore('_'))
            val origin = Portfolio.valueOf(original.substringAfter('_'))
            val repeat = draft.path("repeat").intValue()
            val source = draft.path("source").stringValue()
            for (case in cases) {
                var report: FollowUpReport? = null
                var outcome = "execution_error"
                var errorType: String? = null
                var attempts = emptyList<String>()
                var completed = emptyList<String>()
                try {
                    ChangeFixture(origin, input(case), provider).use { fixture ->
                        try {
                            val model = ChatModel {
                                val body = pilotJson.writeValueAsString(mapOf("source" to source))
                                ChatResponse(listOf(Generation(AssistantMessage(body))))
                            }
                            report = runPilotAction(job.question, fixture.spring, model, structured = true,
                                agentType = ChangeAgent::class.java)
                            outcome = if (report == case.expected.getValue(job.name)) "correct" else "wrong_report"
                            try {
                                fixture.verifyCalls()
                            } catch (failure: AssertionFailedError) {
                                outcome = "wrong_calls"
                                errorType = failure.javaClass.simpleName
                            }
                        } finally {
                            attempts = fixture.attempts
                            completed = fixture.completed
                        }
                    }
                } catch (failure: AssertionFailedError) {
                    outcome = "assertion_error"
                    errorType = failure.javaClass.simpleName
                } catch (failure: Exception) {
                    outcome = "execution_error"
                    errorType = failure.javaClass.simpleName
                }
                records += mapOf("job" to job.name, "origin" to origin.name, "repeat" to repeat,
                    "holdout" to case.name, "report" to report, "outcome" to outcome, "errorType" to errorType,
                    "attemptedServiceCalls" to attempts, "completedServiceCalls" to completed)
            }
        }
        val counts = records.groupBy { "${it["job"]} ${it["origin"]} -> ${it["holdout"]}" }
            .mapValues { (_, rows) -> rows.groupingBy { it["outcome"].toString() }.eachCount() }
        val output = Path.of("target", "$name.json")
        Files.createDirectories(output.parent)
        Files.writeString(output, pilotJson.writeValueAsString(mapOf("counts" to counts, "trials" to records)))
        println("$name outcomes: ${records.groupingBy { it["outcome"] }.eachCount()}")
        assertEquals(drafts.size * cases.size, records.size)
    }
}
