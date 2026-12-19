package com.embabel.agent.codemode.prototype.sandbox.worker

import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.DenialPhase
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Receipt
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.api.*
import com.embabel.agent.codemode.prototype.sandbox.spi.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import tools.jackson.databind.JsonNode
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** A provider may lose its local completion signal after a business operation has already run. */
@Timeout(10)
class ProviderFailureTest {
    private var writes = 0
    private var onWrite: () -> Unit = {}
    private val contract = ProgramContract<String, Int>(
        "1", "request", "receipt", listOf(Operation("issue", "{} -> int", 1, true)),
        { request -> object : Scope<Int> {
            override val input = request
            override fun write(operation: String, args: JsonNode): Reply {
                writes++
                onWrite()
                return Reply.Released(1)
            }
            override fun judge(result: JsonNode): Assessment<Int> = fail("Cannot assess a lost attempt")
        } },
    )
    private val program = Program.supplied(contract, "script")

    private open class Provider : SandboxProvider, AttemptHandle {
        override val profile = Profile("scripted", setOf(
            Control.HOST_CALLS_ONLY, Control.SEPARATE_PROCESS, Control.WORKER_TIMEOUT,
        ))
        lateinit var port: HostPort
        var closes = 0
        override fun start(attempt: Attempt, port: HostPort): AttemptHandle {
            this.port = port
            return this
        }
        override fun await(): AttemptEnd = AttemptEnd.Returned("1")
        override fun requestStop() = Unit
        override fun close() { closes++ }
    }

    private fun run(provider: Provider, mode: CallbackThread, policy: SandboxPolicy = SandboxPolicy()) =
        Sandbox(provider, callbacks = mode, policy = policy).run(contract, program, "request")

    @ParameterizedTest
    @EnumSource(CallbackThread::class)
    fun `a denied second call preserves earlier effects and transport uncertainty`(mode: CallbackThread) {
        val twoWrites = ProgramContract<String, Int>(
            "1", "request", "receipt", listOf(Operation("issue", "{} -> int", 2, true)),
            { request -> object : Scope<Int> {
                override val input = request
                var issued = false
                override fun write(operation: String, args: JsonNode): Reply {
                    if (issued) return Reply.AuthorizationDenied(DenialPhase.BEFORE_INVOCATION)
                    issued = true
                    return Reply.Released(1)
                }
                override fun judge(result: JsonNode): Assessment<Int> = fail("Never accept a fallback")
            } },
        )
        val saved = Program.supplied(twoWrites, "script")
        for ((end, status) in listOf(
            AttemptEnd.Returned("1") to Status.AUTHORIZATION_DENIED,
            AttemptEnd.Failed("uncaught") to Status.AUTHORIZATION_DENIED,
            AttemptEnd.Lost to Status.INDETERMINATE,
            AttemptEnd.Cancelled to Status.CANCELLED,
            AttemptEnd.TimedOut to Status.TIMED_OUT,
        )) {
            val provider = object : Provider() {
                override fun await(): AttemptEnd {
                    port.call("issue", "{}")
                    assertEquals("""{"kind":"denied"}""", port.call("issue", "{}"))
                    return end
                }
            }
            val result = Sandbox(provider, callbacks = mode).run(twoWrites, saved, "request")
            assertEquals(status, result.status)
            assertNull(result.value)
            assertTrue(result.writeMayHaveRun)
            assertEquals(listOf(
                Receipt("issue", Disposition.RELEASED, true),
                Receipt("issue", Disposition.DENIED, true, false, DenialPhase.BEFORE_INVOCATION),
            ), result.receipts)
        }
    }

    @Test
    fun `a provider error string is not authorization evidence`() {
        val provider = object : Provider() {
            override fun await() = AttemptEnd.Failed("AUTHORIZATION_DENIED BEFORE_INVOCATION")
        }
        val result = run(provider, CallbackThread.PROVIDER)
        assertEquals(Status.FAILED, result.status)
        assertTrue(result.receipts.isEmpty())
    }

    private fun assertLostAfterWrite(outcome: Outcome<Int>, disposition: Disposition = Disposition.RELEASED) {
        assertSame(program, outcome.program)
        assertEquals(Status.INDETERMINATE, outcome.status)
        assertNull(outcome.value)
        assertEquals(listOf("Worker lost"), outcome.gaps)
        assertEquals(1, writes)
        assertTrue(outcome.writeMayHaveRun)
        assertEquals(listOf(Receipt("issue", disposition, true)), outcome.receipts)
    }

    @ParameterizedTest
    @EnumSource(CallbackThread::class)
    fun `startup can throw a checked exception after a synchronous write`(mode: CallbackThread) {
        val provider = object : Provider() {
            override fun start(attempt: Attempt, port: HostPort): AttemptHandle {
                port.call("issue", "{}")
                throw Exception("private provider detail")
            }
        }
        assertLostAfterWrite(run(provider, mode))
        assertEquals(0, provider.closes)
    }

    @ParameterizedTest
    @EnumSource(CallbackThread::class)
    fun `cancelled transport future cannot confirm that the worker stopped`(mode: CallbackThread) {
        val provider = object : Provider() {
            override fun await(): AttemptEnd {
                port.call("issue", "{}")
                return CompletableFuture<AttemptEnd>().apply { cancel(false) }.join()
            }
        }
        assertLostAfterWrite(run(provider, mode))
        assertEquals(1, provider.closes)
    }

    @ParameterizedTest
    @EnumSource(CallbackThread::class)
    fun `cancelled cleanup withholds a nominal success and preserves receipts`(mode: CallbackThread) {
        val provider = object : Provider() {
            override fun await(): AttemptEnd {
                port.call("issue", "{}")
                return AttemptEnd.Returned("1")
            }
            override fun close() {
                super.close()
                CompletableFuture<Unit>().apply { cancel(false) }.join()
            }
        }
        assertLostAfterWrite(run(provider, mode))
        assertEquals(1, provider.closes)
    }

    @ParameterizedTest
    @EnumSource(CallbackThread::class)
    fun `explicit cancellation is distinct from loss and leaves the write visible`(mode: CallbackThread) {
        val provider = object : Provider() {
            override fun await(): AttemptEnd {
                port.call("issue", "{}")
                return AttemptEnd.Cancelled
            }
        }
        assertCancelledAfterWrite(run(provider, mode))
        assertEquals(1, provider.closes)
    }

    @Test fun `interruption during startup cancels a late handle without awaiting or repeating a write`() {
        val starting = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val provider = object : Provider() {
            var stops = 0
            var waits = 0
            override fun start(attempt: Attempt, port: HostPort): AttemptHandle {
                port.call("issue", "{}")
                starting.countDown()
                assertTrue(resume.await(4, TimeUnit.SECONDS))
                return super.start(attempt, port)
            }
            override fun requestStop() { stops++ }
            override fun await(): AttemptEnd {
                waits++
                return super.await()
            }
            override fun close() {
                super.close()
                closed.countDown()
            }
        }
        val task = FutureTask { run(provider, CallbackThread.CALLER) to Thread.currentThread().isInterrupted }
        val caller = Thread.startVirtualThread(task)
        try {
            assertTrue(starting.await(2, TimeUnit.SECONDS))
            caller.interrupt()
            val (outcome, interrupted) = task.get(2, TimeUnit.SECONDS)
            assertTrue(interrupted)
            assertCancelledAfterWrite(outcome)
        } finally {
            resume.countDown()
        }
        assertTrue(closed.await(2, TimeUnit.SECONDS))
        assertEquals(1, provider.stops)
        assertEquals(0, provider.waits)
        assertEquals(1, provider.closes)
        assertThrows(IOException::class.java) { provider.port.call("issue", "{}") }
    }

    private fun assertCancelledAfterWrite(outcome: Outcome<Int>) {
        assertSame(program, outcome.program)
        assertEquals(Status.CANCELLED, outcome.status)
        assertNull(outcome.value)
        assertEquals(1, writes)
        assertTrue(outcome.writeMayHaveRun)
        assertEquals(listOf(Receipt("issue", Disposition.RELEASED, true)), outcome.receipts)
    }

    @ParameterizedTest
    @EnumSource(CallbackThread::class)
    fun `a slow close cannot change an acknowledged cancellation into a timeout`(mode: CallbackThread) {
        val release = CountDownLatch(1)
        val cleaned = CountDownLatch(1)
        val provider = object : Provider() {
            override fun await() = AttemptEnd.Cancelled
            override fun close() {
                release.await(3, TimeUnit.SECONDS)
                cleaned.countDown()
            }
        }
        val dispatch = CallerDispatch(Attempt("fixture", "{}", Duration.ofSeconds(1)), HostPort { _, _ ->
            fail("No callbacks expected")
        })
        try {
            assertEquals(AttemptEnd.Cancelled, dispatch.run(provider, mode))
        } finally {
            release.countDown()
        }
        assertTrue(cleaned.await(2, TimeUnit.SECONDS))
    }

    @Test fun `a provider write that finishes during cleanup cannot rescue an early success`() {
        val writing = CountDownLatch(1)
        val cleaning = CountDownLatch(1)
        val provider = object : Provider() {
            val callback = FutureTask { port.call("issue", "{}") }
            override fun await(): AttemptEnd {
                Thread.startVirtualThread(callback)
                assertTrue(writing.await(2, TimeUnit.SECONDS))
                return AttemptEnd.Returned("1")
            }
            override fun close() {
                cleaning.countDown()
                assertEquals("""{"kind":"denied"}""", callback.get(2, TimeUnit.SECONDS))
                super.close()
            }
        }
        onWrite = {
            writing.countDown()
            assertTrue(cleaning.await(2, TimeUnit.SECONDS))
        }
        val outcome = run(provider, CallbackThread.PROVIDER)
        assertEquals(Status.INDETERMINATE, outcome.status)
        assertNull(outcome.value)
        assertEquals(1, writes)
        assertEquals(listOf(Receipt("issue", Disposition.IN_FLIGHT, true)), outcome.receipts)
        assertEquals(1, provider.closes)
    }

    @Test fun `a transport exception must release the relay before cleanup joins it`() {
        val writing = CountDownLatch(1)
        val callbackFinished = CountDownLatch(1)
        val provider = object : Provider() {
            override fun await(): AttemptEnd {
                Thread.startVirtualThread {
                    try {
                        port.call("issue", "{}")
                    } catch (_: IOException) {
                        callbackFinished.countDown()
                    }
                }
                assertTrue(writing.await(2, TimeUnit.SECONDS))
                throw IOException("transport disconnected")
            }
            override fun close() {
                assertTrue(callbackFinished.await(2, TimeUnit.SECONDS))
                super.close()
            }
        }
        onWrite = {
            writing.countDown()
            assertTrue(callbackFinished.await(3, TimeUnit.SECONDS))
        }
        assertLostAfterWrite(run(provider, CallbackThread.CALLER), Disposition.WITHHELD)
        assertEquals(1, provider.closes)
    }

    @ParameterizedTest
    @EnumSource(CallbackThread::class)
    fun `termination during the policy check prevents a write and records no possible effect`(mode: CallbackThread) {
        val checking = CountDownLatch(1)
        val cleaning = CountDownLatch(1)
        val policy = SandboxPolicy { boundary ->
            if (boundary == Boundary.CALL) {
                checking.countDown()
                assertTrue(cleaning.await(2, TimeUnit.SECONDS))
            }
            true
        }
        val provider = object : Provider() {
            val callback = FutureTask {
                try {
                    port.call("issue", "{}")
                } catch (_: IOException) {
                    "disconnected"
                }
            }
            override fun await(): AttemptEnd {
                Thread.startVirtualThread(callback)
                assertTrue(checking.await(2, TimeUnit.SECONDS))
                return AttemptEnd.Lost
            }
            override fun close() { cleaning.countDown() }
        }
        val outcome = run(provider, mode, policy)
        val expected = if (mode == CallbackThread.PROVIDER) """{"kind":"denied"}""" else "disconnected"
        assertEquals(expected, provider.callback.get(2, TimeUnit.SECONDS))
        assertEquals(Status.INDETERMINATE, outcome.status)
        assertEquals(0, writes)
        assertFalse(outcome.writeMayHaveRun)
        assertEquals(listOf(Receipt("issue", Disposition.DENIED, true, false)), outcome.receipts)
    }
}
