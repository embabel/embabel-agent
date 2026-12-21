package com.embabel.agent.codemode.prototype.services.scenarios

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.opentest4j.AssertionFailedError
import java.nio.file.Files
import java.nio.file.Path

class LanguageReplayTest {
    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_LANGUAGE_REPLAY", matches = ".+")
    fun replayLanguageDrafts() {
        val originals = ChangeJob.entries.flatMap { job -> Portfolio.entries.map { "${job.name}_${it.name}" } }
        val ledger = Files.readAllLines(Path.of(System.getenv("CODE_MODE_LANGUAGE_REPLAY")))
            .filter { it.isNotBlank() }.map { pilotJson.readTree(it) }
        val guided = ledger.map { it.path("guided").asBoolean(false) }.distinct().single()
        val routes = if (guided) listOf("LISP") else listOf("LISP", "CODE_MODE")
        val drafts = ledger
            .groupBy { Triple(it.path("route").stringValue(), it.path("case").stringValue(), it.path("repeat").intValue()) }
        val expected = routes.flatMap { route -> originals.flatMap { name -> (1..2).map { Triple(route, name, it) } } }
        assertEquals(expected.toSet(), drafts.keys)
        require(drafts.values.all { it.size == 1 }) { "Duplicate language trial" }

        val holdouts = HoldoutTest().cases()
        val records = mutableListOf<Map<String, Any?>>()
        for ((route, original, repeat) in expected) {
            val draft = drafts.getValue(Triple(route, original, repeat)).single()
            val source = draft.required("source")
            require(source.isString || source.isNull)
            val job = ChangeJob.valueOf(original.substringBefore('_'))
            val origin = Portfolio.valueOf(original.substringAfter('_'))
            for (case in holdouts) {
                var report: FollowUpReport? = null
                var outcome = "missing_source"
                var errorType: String? = null
                var attempts = emptyList<String>()
                var completed = emptyList<String>()
                // Keep the original outcome out of selection and the oracle out of the worker.
                if (source.isString) try {
                    ChangeFixture(origin, case.snapshot()).use { fixture ->
                        try {
                            report = languageReplay(route, fixture, source.stringValue())
                            fixture.verifyCalls()
                            outcome = if (report == case.expected.getValue(job.name)) "correct" else "wrong_report"
                        } finally {
                            attempts = fixture.attempts
                            completed = fixture.completed
                        }
                    }
                } catch (failure: AssertionFailedError) {
                    outcome = if (report == null) "assertion_error" else "wrong_calls"
                    errorType = failure.javaClass.simpleName
                } catch (failure: Exception) {
                    outcome = "execution_error"
                    errorType = failure.javaClass.simpleName
                }
                records += mapOf("route" to route, "job" to job.name, "origin" to origin.name, "repeat" to repeat,
                    "originalOutcome" to draft.path("outcome").stringValue(), "holdout" to case.name,
                    "report" to report, "outcome" to outcome, "errorType" to errorType,
                    "attemptedServiceCalls" to attempts, "completedServiceCalls" to completed)
            }
        }
        val counts = records.groupBy { "${it["route"]} ${it["job"]}" }.mapValues { (_, rows) ->
            val replayed = rows.filter { it["outcome"] != "missing_source" }
            mapOf("plannedDrafts" to rows.size / holdouts.size, "draftsWithSource" to replayed.size / holdouts.size,
                "replays" to replayed.size, "outcomes" to rows.groupingBy { it["outcome"].toString() }.eachCount())
        }
        val output = Path.of("target", if (guided) "guided-replay.json" else "language-replay.json")
        Files.createDirectories(output.parent)
        Files.writeString(output, pilotJson.writeValueAsString(mapOf("counts" to counts, "trials" to records)))
        println("Language replay outcomes: $counts")
        assertEquals(expected.size * holdouts.size, records.size)
    }

}
