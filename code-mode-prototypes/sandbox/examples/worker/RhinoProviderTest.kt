package com.embabel.agent.codemode.prototype.sandbox.worker

import com.embabel.agent.codemode.prototype.sandbox.api.Control
import com.embabel.agent.codemode.prototype.sandbox.spi.Attempt
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptEnd
import com.embabel.agent.codemode.prototype.sandbox.spi.HostPort
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

@Timeout(15)
class RhinoProviderTest {
    private val provider = RhinoProvider()
    private val noCalls = HostPort { _, _ -> error("Unexpected call") }

    private fun attempt(body: String, seconds: Long = 5) =
        Attempt("function main(input, host) { $body }", """{"n":7}""", Duration.ofSeconds(seconds))

    @Test
    fun `the host receives JSON and the guest computes with the answer`() {
        val calls = mutableListOf<Pair<String, String>>()
        val guest = attempt("""return host.call("lookup", {id: input.n}).value * 2""")
        val result = provider.start(guest) { op, json ->
            calls.add(op to json)
            """{"value":13}"""
        }.use { it.await() }
        assertEquals(AttemptEnd.Returned("26"), result)
        assertEquals(listOf("lookup" to """{"id":7}"""), calls)
    }

    @Test
    fun `each attempt starts with a clean global and no Java or shell bindings`() {
        assertFalse(Control.NO_NETWORK in provider.profile.controls)
        val guest = attempt("this.flag = true")
        assertEquals(AttemptEnd.Returned("null"), provider.start(guest, noCalls).use { it.await() })
        val check = attempt("return [typeof flag, typeof Packages, typeof java, typeof load]")
        val absent = """["undefined","undefined","undefined","undefined"]"""
        assertEquals(AttemptEnd.Returned(absent), provider.start(check, noCalls).use { it.await() })
    }

    @Test
    fun `a pure computation has a deadline even without a callback`() {
        val guest = attempt("while (true) {}", seconds = 1)
        assertEquals(AttemptEnd.TimedOut, provider.start(guest, noCalls).use { it.await() })
    }

    @Test
    fun `the caller can cancel while an operation is pending`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val guest = attempt("""host.call("slow", {})""")
        provider.start(guest) { _, _ ->
            entered.countDown()
            release.await()
            "null"
        }.use { handle ->
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                handle.requestStop()
                assertEquals(AttemptEnd.Cancelled, handle.await())
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun `a guest failure cannot echo its input as host diagnostics`() {
        val result = provider.start(attempt("throw new Error('private')"), noCalls).use { it.await() }
        assertFalse(assertInstanceOf(AttemptEnd.Failed::class.java, result).reason.contains("private"))
    }

    @Test
    fun `an oversized response fails instead of being truncated`() {
        val guest = attempt("return Array(70000).join('a')")
        assertInstanceOf(AttemptEnd.Failed::class.java, provider.start(guest, noCalls).use { it.await() })
    }
}
