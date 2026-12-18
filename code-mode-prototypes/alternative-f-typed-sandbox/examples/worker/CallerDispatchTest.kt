package com.embabel.agent.codemode.prototype.f.worker

import com.embabel.agent.codemode.prototype.f.api.CallerDispatch
import com.embabel.agent.codemode.prototype.f.spi.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@Timeout(10)
class CallerDispatchTest {
    private val attempt = Attempt("unused", "{}", Duration.ofSeconds(3))

    @Test fun `both synchronous startup and waiting callbacks run in order on the caller`() {
        val owner = Thread.currentThread()
        val calls = mutableListOf<String>()
        lateinit var stale: HostPort
        val result = CallerDispatch(attempt) { name, args ->
            assertSame(owner, Thread.currentThread())
            calls += name
            args
        }.run(provider { port ->
            assertNotSame(owner, Thread.currentThread())
            stale = port
            val a = port.call("one", "1")
            object : Handle() {
                override fun await() = AttemptEnd.Returned(a + port.call("two", "2"))
            }
        })
        assertEquals(AttemptEnd.Returned("12"), result)
        assertThrows(IOException::class.java) { stale.call("late", "3") }
        assertEquals(listOf("one", "two"), calls)
    }

    @Test fun `initialization and close failures wake the owner`() {
        val noCalls = HostPort { _, _ -> error("Unexpected call") }
        val lost = CallerDispatch(attempt, noCalls).run(provider { throw IOException("No transport") })
        assertSame(AttemptEnd.Lost, lost)
        val cleanup = CallerDispatch(attempt, noCalls).run(provider {
            object : Handle() {
                override fun await() = AttemptEnd.Returned("1")
                override fun close() = throw IOException("Lost transport")
            }
        })
        assertSame(AttemptEnd.Lost, cleanup)
    }

    @Test fun `a silent provider receives stop and closes before the timeout is reported`() {
        val stopped = CompletableFuture<AttemptEnd>()
        var closed = false
        val short = attempt.copy(deadline = Duration.ofMillis(200))
        val result = CallerDispatch(short) { _, _ -> error("Unexpected call") }.run(provider {
            object : Handle() {
                override fun await() = stopped.get(3, TimeUnit.SECONDS)
                override fun requestStop() { stopped.complete(AttemptEnd.Cancelled) }
                override fun close() { closed = true }
            }
        })
        assertSame(AttemptEnd.TimedOut, result)
        assertTrue(stopped.isDone)
        assertTrue(closed)
    }

    @Test fun `a completed but late call cannot deliver a reply even without a provider timer`() {
        val short = attempt.copy(deadline = Duration.ofMillis(250))
        var calls = 0
        var delivered = false
        val result = CallerDispatch(short) { _, _ ->
            calls++
            Thread.sleep(300)
            "late"
        }.run(provider { port ->
            object : Handle() {
                override fun await(): AttemptEnd {
                    port.call("write", "{}")
                    delivered = true
                    return AttemptEnd.Returned(port.call("extra", "{}"))
                }
            }
        })
        assertSame(AttemptEnd.TimedOut, result)
        assertEquals(1, calls)
        assertFalse(delivered)
    }

    @Test fun `a host error unwinds on the caller without stranding the transport`() {
        var closed = false
        val failure = AssertionError("Host error")
        val result = assertThrows(AssertionError::class.java) {
            CallerDispatch(attempt) { _, _ -> throw failure }.run(provider { port ->
                object : Handle() {
                    override fun await() = AttemptEnd.Returned(port.call("bad", "{}"))
                    override fun close() { closed = true }
                }
            })
        }
        assertSame(failure, result)
        assertTrue(closed)
    }

    private fun provider(open: (HostPort) -> AttemptHandle) = object : SandboxProvider {
        override val profile = Profile("test", emptySet())
        override fun start(attempt: Attempt, port: HostPort) = open(port)
    }

    private abstract class Handle : AttemptHandle {
        override fun requestStop() = Unit
        override fun close() = Unit
    }
}
