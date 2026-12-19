package com.embabel.agent.codemode.prototype.sandbox.worker

import com.embabel.agent.codemode.prototype.sandbox.spi.Attempt
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptEnd
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptHandle
import com.embabel.agent.codemode.prototype.sandbox.spi.HostPort
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/** A diagnostic for a deterministic fixture. The transcript lives only for this test. */
class ReplayTest {
    private val provider = RhinoProvider()
    private val attempt = Attempt(
        """
        function main(input, host) {
            var row = host.call("lookup", {id: input.id})
            if (row.next) host.call("lookup", {id: row.next})
            return row.value
        }
        """.trimIndent(),
        """{"id":1}""",
        Duration.ofSeconds(5),
    )

    @Test
    @Timeout(30)
    fun `strict replay checks every request and consumes the entire tape even when the answer is unchanged`() {
        val live = mutableListOf<Turn>()
        val recorded = provider.start(attempt) { name, arguments ->
            val reply = if (live.isEmpty()) """{"value":7,"next":2}""" else """{"value":9}"""
            live.add(Turn(name, arguments, reply))
            reply
        }.use { it.await() }
        assertEquals(AttemptEnd.Returned("7"), recorded)
        assertEquals(listOf("""{"id":1}""", """{"id":2}"""), live.map { it.arguments })
        val tape = live.toList()
        fun replay(turns: List<Turn>) = replay(provider, attempt, turns, recorded)
        assertEquals(Check.MATCH, replay(tape))

        // Changing only the first answer steers the same program down different paths.
        fun changed(reply: String) = replay(listOf(tape.first().copy(reply = reply), tape.last()))
        assertEquals(Check.REQUEST_CHANGED, changed("""{"value":7,"next":3}"""))
        assertEquals(Check.UNUSED_CALL, changed("""{"value":7}"""))
        assertEquals(Check.OUTPUT_CHANGED, changed("""{"value":8,"next":2}"""))
        assertEquals(2, live.size, "Only the original execution can call the live operation")
    }
}

internal data class Turn(val operation: String, val arguments: String, val reply: String)
internal enum class Check { MATCH, REQUEST_CHANGED, UNUSED_CALL, OUTPUT_CHANGED }

internal fun replay(
    provider: SandboxProvider,
    attempt: Attempt,
    tape: List<Turn>,
    recorded: AttemptEnd,
): Check {
    var cursor = 0
    var mismatch = false
    val end = provider.start(attempt) { name, arguments ->
        val expected = tape.getOrNull(cursor)
        if (expected == null || expected.operation != name || expected.arguments != arguments) {
            mismatch = true
            error("Replay diverged at call ${cursor + 1}")
        }
        cursor++
        expected.reply
    }.use { it.await() }
    if (mismatch) {
        assertInstanceOf(AttemptEnd.Failed::class.java, end)
        return Check.REQUEST_CHANGED
    }
    assertInstanceOf(AttemptEnd.Returned::class.java, end)
    return when {
        end != recorded -> Check.OUTPUT_CHANGED
        cursor != tape.size -> Check.UNUSED_CALL
        else -> Check.MATCH
    }
}

/** Records only a single successful test execution. No live port is available during replay. */
internal class RecordingProvider(private val provider: SandboxProvider) : SandboxProvider by provider {
    private lateinit var original: Attempt
    private lateinit var outcome: AttemptEnd
    private val turns = mutableListOf<Turn>()

    override fun start(attempt: Attempt, port: HostPort): AttemptHandle {
        check(!::original.isInitialized)
        original = attempt
        val handle = provider.start(attempt) { name, arguments ->
            port.call(name, arguments).also { turns.add(Turn(name, arguments, it)) }
        }
        return object : AttemptHandle by handle {
            override fun await() = handle.await().also { outcome = it }
        }
    }

    fun checkReplay(source: String, expectedCalls: Int) {
        assertEquals(source, original.source)
        assertEquals(expectedCalls, turns.size)
        assertEquals(Check.MATCH, replay(provider, original, turns.toList(), outcome))
    }
}
