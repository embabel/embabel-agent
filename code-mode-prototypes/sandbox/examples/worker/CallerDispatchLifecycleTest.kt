package com.embabel.agent.codemode.prototype.sandbox.worker

import com.embabel.agent.codemode.prototype.sandbox.api.CallerDispatch
import com.embabel.agent.codemode.prototype.sandbox.spi.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@Timeout(10)
class CallerDispatchLifecycleTest {
    private val attempt = Attempt("unused", "{}", Duration.ofSeconds(5))
    private val noCalls = HostPort { _, _ -> error("Unexpected call") }

    @Test fun `interruption cancels the attempt and keeps the caller interrupted despite delayed close`() {
        val waiting = CountDownLatch(1)
        val stop = CompletableFuture<AttemptEnd>()
        val releaseClose = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val provider = object : Provider() {
            override fun await(): AttemptEnd {
                waiting.countDown()
                return stop.get(7, TimeUnit.SECONDS)
            }
            override fun requestStop() { stop.complete(AttemptEnd.Cancelled) }
            override fun close() {
                releaseClose.await(7, TimeUnit.SECONDS)
                closed.countDown()
            }
        }
        val call = FutureTask {
            CallerDispatch(attempt, noCalls).run(provider) to Thread.currentThread().isInterrupted
        }
        val caller = Thread.startVirtualThread(call)
        try {
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            caller.interrupt()
            assertEquals(AttemptEnd.Cancelled to true, call.get(2, TimeUnit.SECONDS))
            assertSame(AttemptEnd.Cancelled, stop.get(2, TimeUnit.SECONDS))
            assertThrows(IOException::class.java) { provider.port.call("late", "{}") }
        } finally {
            releaseClose.countDown()
        }
        assertTrue(closed.await(2, TimeUnit.SECONDS))
    }

    @Test fun `deadline closes the port without waiting indefinitely for provider stop`() {
        val stopping = CountDownLatch(1)
        val release = CompletableFuture<AttemptEnd>()
        val closed = CountDownLatch(1)
        val provider = object : Provider() {
            override fun await() = release.get(7, TimeUnit.SECONDS)
            override fun requestStop() {
                stopping.countDown()
                release.get(7, TimeUnit.SECONDS)
            }
            override fun close() { closed.countDown() }
        }
        val short = attempt.copy(deadline = Duration.ofMillis(300))
        val call = FutureTask { CallerDispatch(short, noCalls).run(provider) }
        Thread.startVirtualThread(call)
        try {
            assertTrue(stopping.await(2, TimeUnit.SECONDS))
            assertSame(AttemptEnd.TimedOut, call.get(2, TimeUnit.SECONDS))
            assertThrows(IOException::class.java) { provider.port.call("late", "{}") }
        } finally {
            release.complete(AttemptEnd.Cancelled)
        }
        assertTrue(closed.await(2, TimeUnit.SECONDS))
    }

    @Test fun `a provider cannot initiate host operations from close`() {
        val provider = object : Provider() {
            override fun close() {
                assertThrows(IOException::class.java) { port.call("late", "{}") }
            }
        }
        assertEquals(AttemptEnd.Returned("1"), CallerDispatch(attempt, noCalls).run(provider))
    }

    @Test fun `an early result cannot publish while a host call is outstanding`() {
        val entered = CountDownLatch(1)
        val callback = CompletableFuture<Throwable?>()
        val provider = object : Provider() {
            override fun await(): AttemptEnd {
                Thread.startVirtualThread {
                    callback.complete(runCatching { port.call("write", "{}") }.exceptionOrNull())
                }
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                return AttemptEnd.Returned("1")
            }
            override fun close() { callback.get(2, TimeUnit.SECONDS) }
        }
        var finished = false
        val result = CallerDispatch(attempt) { _, _ ->
            entered.countDown()
            assertInstanceOf(IOException::class.java, callback.get(2, TimeUnit.SECONDS))
            finished = true
            "ok"
        }.run(provider)
        assertTrue(finished)
        assertInstanceOf(AttemptEnd.Failed::class.java, result)
    }

    @Test fun `overlap during a running host call fails the attempt even if the provider catches it`() {
        val entered = CountDownLatch(1)
        val secondFinished = CountDownLatch(1)
        val calls = mutableListOf<String>()
        val provider = object : Provider() {
            override fun await(): AttemptEnd {
                val second = FutureTask {
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    try {
                        assertThrows(IOException::class.java) { port.call("two", "{}") }
                    } finally {
                        secondFinished.countDown()
                    }
                }
                Thread.startVirtualThread(second)
                assertThrows(IOException::class.java) { port.call("one", "{}") }
                second.get(3, TimeUnit.SECONDS)
                return AttemptEnd.Returned("1")
            }
        }
        val result = CallerDispatch(attempt) { name, _ ->
            calls += name
            entered.countDown()
            assertTrue(secondFinished.await(3, TimeUnit.SECONDS))
            "ok"
        }.run(provider)
        assertInstanceOf(AttemptEnd.Failed::class.java, result)
        assertEquals(listOf("one"), calls)
    }

    private open class Provider : SandboxProvider, AttemptHandle {
        override val profile = Profile("fixture", emptySet())
        lateinit var port: HostPort
        override fun start(attempt: Attempt, port: HostPort): AttemptHandle {
            this.port = port
            return this
        }
        override fun await(): AttemptEnd = AttemptEnd.Returned("1")
        override fun requestStop() = Unit
        override fun close() = Unit
    }
}
