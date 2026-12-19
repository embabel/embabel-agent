package org.example.codemode.integer

import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.Boundary
import com.embabel.agent.codemode.prototype.sandbox.api.Control
import com.embabel.agent.codemode.prototype.sandbox.api.Program
import com.embabel.agent.codemode.prototype.sandbox.api.ProgramContract
import com.embabel.agent.codemode.prototype.sandbox.api.Sandbox
import com.embabel.agent.codemode.prototype.sandbox.api.SandboxPolicy
import com.embabel.agent.codemode.prototype.sandbox.api.Scope
import com.embabel.agent.codemode.prototype.sandbox.spi.Attempt
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptEnd
import com.embabel.agent.codemode.prototype.sandbox.spi.HostPort
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import tools.jackson.databind.JsonNode
import java.time.Duration

@Timeout(15)
class LocalIntegerProviderTest {
    private val provider = LocalIntegerProvider()
    private val sandbox = Sandbox(provider, policy = SandboxPolicy(maxSourceBytes = 512, maxValueBytes = 20, maxCalls = 0))
    private val score = ProgramContract<Long, Int>(
        "score/1", "Signed integer", "Score from 0 to 100", emptyList(),
        { value ->
            object : Scope<Int> {
                override val input = value
                override fun judge(result: JsonNode) =
                    if (result.isIntegralNumber && result.canConvertToInt() && result.intValue() in 0..100)
                        Assessment.Supported(result.intValue())
                    else Assessment.Rejected<Int>("Invalid score")
            }
        },
        languageId = IntegerExpressions.LANGUAGE_ID,
    )
    private val formula = Program.supplied(score, "input 3 * 10 + 0 max 100 min")
    private val request = Attempt("input", "12", Duration.ofSeconds(5), IntegerExpressions.LANGUAGE_ID)
    private val noCalls = HostPort { _, _ -> throw AssertionError("Unexpected host call") }

    @Test
    fun `standalone sandbox can reuse a formula on fresh input and reject an out of range score`() {
        val first = sandbox.run(score, formula, 12L)
        assertEquals(Status.ACCEPTED, first.status)
        assertEquals(46, first.value)
        assertTrue(first.receipts.isEmpty())
        assertEquals(100, sandbox.run(score, requireNotNull(first.program), 45L).value)
        val unbounded = sandbox.run(score, Program.supplied(score, "input"), 101L)
        assertEquals(Status.REJECTED, unbounded.status)
        assertNull(unbounded.value)
    }

    @Test
    fun `retaining a program does not bypass stricter controls or release checks`() {
        val stricter = sandbox.run(score.requiring(Control.NO_NETWORK), formula, 12L)
        assertEquals(Status.REFUSED, stricter.status)
        assertNull(stricter.program)
        val revoked = Sandbox(provider, policy = SandboxPolicy { it != Boundary.ACCEPT })
        val outcome = revoked.run(score, formula, 12L)
        assertEquals(Status.REJECTED, outcome.status)
        assertNull(outcome.value)
    }

    @Test
    fun `no callbacks or guest diagnostics cross the worker boundary`() {
        val attempt = request.copy(source = "host.call('private')", inputJson = "123456")
        val failure = provider.start(attempt, noCalls).use { it.await() }
        assertEquals(AttemptEnd.Failed("Invalid expression"), failure)
        val overflow = sandbox.run(score, formula, Long.MAX_VALUE)
        assertEquals(Status.FAILED, overflow.status)
        assertTrue(overflow.receipts.isEmpty())
        assertNull(overflow.value)
    }

    @Test
    fun `the provider also validates direct SPI requests`() {
        listOf(
            request.copy(languageId = "service-js/1"), request.copy(source = "1".repeat(513)),
            request.copy(source = "１"), request.copy(deadline = Duration.ZERO),
            request.copy(inputJson = "{}"), request.copy(inputJson = "01"), request.copy(inputJson = "1 2"),
            request.copy(inputJson = "9223372036854775808"),
        ).forEach { attempt ->
            val failure = provider.start(attempt, noCalls).use { it.await() }
            assertInstanceOf(AttemptEnd.Failed::class.java, failure)
        }
    }

    @Test
    fun `provider enforces a deadline independently of the sandbox`() {
        val attempt = request.copy(deadline = Duration.ofNanos(1))
        assertEquals(AttemptEnd.TimedOut, provider.start(attempt, noCalls).use { it.await() })
    }

    @Test
    fun `stop and close are idempotent and discard a pending result`() {
        val handle = provider.start(request, noCalls)
        handle.requestStop()
        handle.requestStop()
        handle.close()
        handle.close()
        assertEquals(AttemptEnd.Cancelled, handle.await())
    }
}
