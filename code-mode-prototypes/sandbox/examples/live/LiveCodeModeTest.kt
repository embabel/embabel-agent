package com.embabel.agent.codemode.prototype.sandbox.live

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.api.common.PlannerType
import com.embabel.agent.codemode.prototype.sandbox.api.CodeMode
import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.codemode.prototype.sandbox.api.Outcome
import com.embabel.agent.codemode.prototype.sandbox.api.Sandbox
import com.embabel.agent.codemode.prototype.sandbox.examples.Contracts
import com.embabel.agent.codemode.prototype.sandbox.examples.Scripts
import com.embabel.agent.codemode.prototype.sandbox.worker.RecordingProvider
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.usecases.FlowLog
import com.embabel.agent.codemode.prototype.usecases.PlaceShortlist
import com.embabel.agent.codemode.prototype.usecases.TripRequest
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.core.internal.LlmOperations
import com.embabel.agent.test.integration.IntegrationTestUtils
import com.embabel.agent.test.integration.ScriptedLlmOperations
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.LocalDate
import com.embabel.agent.core.Agent as CoreAgent

class LiveCodeModeTest {

    @Test
    fun `an isolated Action executes the scripted draft and the sandbox runs it again`() {
        val author = ScriptedLlmOperations().returnObject(Draft(Scripts.RANKING))
        val source = runTrips(author, FlowLog("sandbox/action-scripted"))
        assertEquals(Scripts.RANKING, source)
        assertEquals(1, author.promptsReceived.size)
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_AUTHOR", matches = ".+")
    fun `an isolated Action executes the exact program authored at runtime`(@TempDir directory: Path) {
        val author = LiveAuthor(Path.of(System.getenv("CODE_MODE_AUTHOR")), directory, withheld = listOf("Ghent", "Antwerp"))
        val source = runTrips(author, FlowLog("sandbox/action-live"))
        assertEquals(1, author.requests)
        assertEquals(author.source, source)
    }

    private fun runTrips(author: LlmOperations, log: FlowLog): String {
        val worker = RhinoProvider()
        val recording = RecordingProvider(worker)
        val sandbox = Sandbox(recording, log)
        val agent = AgentMetadataReader().createAgentMetadata(ResearchAgent(sandbox, log)) as CoreAgent
        val platform = IntegrationTestUtils.dummyAgentPlatform(author)
        val ghent = TripRequest("Ghent", LocalDate.of(2027, 3, 14), listOf("tea", "books", "gardens"), 5)
        val process = platform.createAgentProcess(
            agent,
            ProcessOptions.DEFAULT.withPlannerType(PlannerType.UTILITY),
            mapOf("input" to ghent),
        )
        log.existing("AgentProcess.run", "execute the research Action with the isolated platform")
        val finished = process.run()
        val first = finished.resultOfType(ResearchAssessment::class.java).outcome
        assertTrue(finished.blackboard.objectsOfType(PlaceShortlist::class.java).isEmpty())
        log.existing("AgentProcess.resultOfType", "ResearchAssessment returned, no PlaceShortlist on the blackboard")
        assertEquals(Status.PARTIAL, first.status, first.gaps.toString())
        assertEquals(listOf("ghent-1", "ghent-2", "ghent-4"), first.value?.places?.map { it.placeId })
        assertTrue(first.gaps.isNotEmpty())
        assertEquals(
            mapOf("places.search" to 3, "model.classifyAmbience" to 1),
            first.receipts.groupingBy { it.operation }.eachCount(),
        )
        assertTrue(first.receipts.all { it.disposition == Disposition.RELEASED })

        val saved = requireNotNull(first.program)
        recording.checkReplay(saved.source, first.receipts.size)
        log.proposed("RecordingProvider.checkReplay", "4 exact requests, all replies consumed, identical output, no live reads")
        val antwerp = TripRequest("Antwerp", LocalDate.of(2027, 4, 2), listOf("books", "gardens"), 2)
        val later = Sandbox(worker, log).run(Contracts.ranking(), saved, antwerp)
        assertEquals(Status.ACCEPTED, later.status, later.gaps.toString())
        assertEquals(listOf("antwerp-1", "antwerp-3"), later.value?.places?.map { it.placeId })
        assertEquals(listOf("places.search", "places.search"), later.receipts.map { it.operation })
        assertTrue(later.receipts.all { it.disposition == Disposition.RELEASED })
        assertEquals(saved.digest, later.program?.digest)
        log.publish()
        return saved.source
    }
}

// A partial result is an assessment. Only a later acceptance decision can publish a shortlist.
internal data class ResearchAssessment(val outcome: Outcome<PlaceShortlist>)

@Agent(description = "Research quiet places using a generated ranking program")
internal class ResearchAgent(private val sandbox: Sandbox, private val log: FlowLog) {

    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Assess the available evidence for the requested shortlist")
    fun research(trip: TripRequest, context: OperationContext): ResearchAssessment {
        val codeMode = CodeMode(context, sandbox, log)
        val task = "Search each requested interest once. If any places lack ambience, label them in one call. " +
            "Keep only quiet places, nearest first, up to the requested maximum."
        return ResearchAssessment(codeMode.generateAndRun(Contracts.ranking(), task, trip))
    }
}
