package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.api.Outcome
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.ServicePrograms
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.core.ActionRetryPolicy
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

internal data class VisitCheck(val outcome: Outcome<VisitPlan>)

@Agent(description = "Find venues within the traveler's walking limit")
internal class TripperAgent(
    private val environment: ServiceEnvironment<WalkLimit, VisitPlan>,
    private val sandbox: ServiceSandbox,
) {
    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Record the evidence for a step-free visit")
    fun plan(request: WalkLimit, context: OperationContext): VisitCheck {
        val program = ServicePrograms(context).write(environment,
            "Check the step-free entrance once for each venue within maxMinutes inclusive, and only those venues. " +
                "List confirmed venue IDs in stepFree and unknown IDs in unverified, both nearest first. Omit inaccessible venues.")
        return VisitCheck(sandbox.run(environment, program, request))
    }
}

class TripperTest {
    @Test
    fun `the recorded draft handles missing information and a changed walking limit`() = exercise(null)

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SCENARIO_AUTHOR", matches = ".+")
    fun `one live draft distinguishes an unknown answer from a failed remote lookup`(@TempDir directory: Path) =
        exercise(directory)

    private fun exercise(directory: Path?) {
        val proof = ScenarioProof("tripper", directory)
        val venues = proof.proxy(VenueService())
        fun environment(check: () -> String) = tripEnvironment(venues, proof.proxy(AccessService(check)))
        val incomplete = environment { "UNKNOWN" }
        val limit = WalkLimit(12)
        val first = proof.action(TripperAgent(incomplete, proof.sandbox), limit, VisitCheck::class.java).outcome
        val saved = requireNotNull(first.program)
        proof.record("12 min, unknown entrance", first, saved)
        assertEquals(Status.PARTIAL, first.status)
        assertEquals(VisitPlan(listOf("V23", "V52"), listOf("V31")), first.value)
        assertEquals(listOf("Unverified entrance at V31"), first.gaps)
        assertEquals(5, first.receipts.size)
        assertTrue(first.receipts.all { it.disposition == Disposition.RELEASED })

        val complete = proof.sandbox.run(environment { "YES" }, saved, limit)
        proof.record("12 min, now verified", complete, saved)
        assertEquals(Status.ACCEPTED, complete.status)
        assertEquals(VisitPlan(listOf("V23", "V31", "V52"), emptyList()), complete.value)

        val empty = proof.sandbox.run(incomplete, saved, WalkLimit(2))
        proof.record("2 min, none in range", empty, saved)
        assertEquals(Status.ACCEPTED, empty.status)
        assertEquals(VisitPlan(emptyList(), emptyList()), empty.value)
        assertEquals("venueService.nearby", empty.receipts.single().operation)

        val failed = proof.sandbox.run(environment { error("Directory offline") }, saved, limit)
        proof.record("12 min, lookup threw", failed, saved)
        assertEquals(Status.FAILED, failed.status)
        assertNull(failed.value)
        assertEquals("accessService.stepFree", failed.receipts.single { it.disposition == Disposition.FAILED }.operation)
        proof.finish(saved, "V31")
    }

    @Test
    fun `even the right answer requires one check per venue`() {
        val env = tripEnvironment(VenueService(), AccessService { "UNKNOWN" })
        for (ids in listOf(listOf("V23", "V31", "V52"), listOf("V23", "V31", "V52", "V31"))) {
            val program = env.program("""
                function main(input) {
                  venueService.nearby();
                  ${ids.joinToString("\n") { "accessService.stepFree('$it');" }}
                  return {stepFree:['V23','V52'], unverified:['V31']};
                }
            """.trimIndent())
            val result = ServiceSandbox(RhinoProvider()).run(env, program, WalkLimit(12))
            assertEquals(Status.REJECTED, result.status)
            assertEquals(listOf("Expected one lookup per in-range venue"), result.gaps)
            assertNull(result.value)
        }
    }

    @Test
    fun `silently dropping an unknown entrance does not make the report complete`() {
        val source = """
            function main(input) {
              venueService.nearby().forEach(function(v) {
                if (v.minutes <= input.maxMinutes) accessService.stepFree(v.id);
              });
              return {stepFree:['V23','V52'], unverified:[]};
            }
        """.trimIndent()
        for ((answer, reason) in mapOf(
            "UNKNOWN" to "Plan contradicts entrance checks",
            "NEW_PROVIDER_CODE" to "Unrecognized entrance status",
        )) {
            val env = tripEnvironment(VenueService(), AccessService { answer })
            val result = ServiceSandbox(RhinoProvider()).run(env, env.program(source), WalkLimit(12))
            assertEquals(Status.REJECTED, result.status)
            assertEquals(listOf(reason), result.gaps)
            assertNull(result.value)
        }
    }
}
