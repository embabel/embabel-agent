package com.embabel.agent.codemode.prototype.sandbox.examples

import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.*
import com.embabel.agent.codemode.prototype.sandbox.spi.ValueEvaluator
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ValueSandboxTest {
    private fun sandbox(
        version: String = "fixture/1", policy: SandboxPolicy = SandboxPolicy(maxCalls = 0),
        engine: ValueEvaluator = ValueEvaluator { _, input -> input },
    ) = ValueSandbox(engine, version, "Return a single integer", { input, candidate ->
        if (candidate.isInt && candidate == input) Assessment.Supported(candidate.intValue())
        else Assessment.Rejected("Incorrect value")
    }, policy)

    @Test fun `no service program or differently bound artifact reaches the engine`() {
        val s = sandbox(engine = ValueEvaluator { _, _ -> error("No execution expected") })
        val service = Program.supplied(Contracts.access(), "x")
        for (program in listOf(service, sandbox("fixture/2").program("x"))) {
            assertEquals(Status.REFUSED, s.run(program, "4").status)
        }
        assertThrows(IllegalArgumentException::class.java) { sandbox(policy = SandboxPolicy(maxCalls = 1)) }
    }

    @Test fun `replay rechecks admission and final release without granting calls`() {
        var refused: Boundary? = null
        var evaluations = 0
        val s = sandbox(policy = SandboxPolicy(maxCalls = 0) { it != refused }) { _, input ->
            evaluations++
            input
        }
        val program = s.program("identity")
        assertEquals(9, s.run(program, "9").value)
        refused = Boundary.START
        assertEquals(Status.REFUSED, s.run(program, "9").status)
        refused = Boundary.ACCEPT
        val outcome = s.run(program, "10")
        assertEquals(Status.REJECTED, outcome.status)
        assertNull(outcome.value)
        assertFalse(outcome.writeMayHaveRun)
        assertEquals(2, evaluations)
    }

    @Test fun `bad data and excessive source are refused and candidate validation is mandatory`() {
        val s = sandbox()
        val program = s.program("identity")
        assertThrows(IllegalArgumentException::class.java) { s.program("z".repeat(4097)) }
        for (bad in listOf("", "1 2", "{\"a\":1,\"a\":1}", "1".repeat(8193))) {
            assertEquals(Status.REFUSED, s.run(program, bad).status)
        }
        for (reply in listOf("42", "9 9", "0".repeat(8193))) {
            assertEquals(Status.REJECTED, sandbox { _, _ -> reply }.run(program, "9").status)
        }
        val failed = sandbox { _, _ -> error("private") }.run(program, "9")
        assertEquals(Status.FAILED, failed.status)
        assertFalse(failed.gaps.toString().contains("private"))
    }
}
