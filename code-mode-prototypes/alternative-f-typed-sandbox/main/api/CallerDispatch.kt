package com.embabel.agent.codemode.prototype.f.api

import com.embabel.agent.codemode.prototype.f.spi.Attempt
import com.embabel.agent.codemode.prototype.f.spi.AttemptEnd
import com.embabel.agent.codemode.prototype.f.spi.AttemptHandle
import com.embabel.agent.codemode.prototype.f.spi.HostPort
import com.embabel.agent.codemode.prototype.f.spi.SandboxProvider
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** One mailbox per run. Only the thread draining it may enter the application's port. */
internal class CallerDispatch(private val attempt: Attempt, private val host: HostPort) {
    private val deadline = System.nanoTime() + attempt.deadline.toNanos()
    private val end = CompletableFuture<AttemptEnd>()
    private val events = ArrayBlockingQueue<Runnable>(1)
    private val wake = Runnable {}
    @Volatile private var active: AttemptHandle? = null

    private fun expired() = deadline - System.nanoTime() <= 0

    private fun stop(reason: AttemptEnd) {
        if (end.complete(reason)) active?.requestStop()
    }

    // Synchronous transport calls wait for their own answer or the end of this attempt.
    private val relay = HostPort { operation, args ->
        if (end.isDone) throw IOException("Attempt closed")
        val reply = CompletableFuture<String>()
        val dispatch = Runnable {
            if (reply.isDone || end.isDone) return@Runnable
            val result = host.call(operation, args)
            if (expired()) stop(AttemptEnd.TimedOut) else reply.complete(result)
        }
        if (!events.offer(dispatch)) throw IOException("A synchronous request is already pending")
        try {
            CompletableFuture.anyOf(reply, end).get() as? String ?: throw IOException("Attempt closed")
        } finally {
            reply.cancel(false)
        }
    }

    fun run(provider: SandboxProvider): AttemptEnd {
        end.whenComplete { _, _ -> events.offer(wake) }
        // A provider can issue calls in start or await. Neither may block the owner.
        val driver = Thread.ofVirtual().name("sandbox-transport").inheritInheritableThreadLocals(false).start {
            try {
                val result = provider.start(attempt, relay).use { handle ->
                    active = handle
                    if (end.isDone) {
                        handle.requestStop()
                        AttemptEnd.Cancelled
                    } else handle.await()
                }
                end.complete(if (result is AttemptEnd.Returned && expired()) AttemptEnd.TimedOut else result)
            } catch (_: IOException) {
                end.complete(AttemptEnd.Lost)
            } catch (failure: Throwable) {
                end.completeExceptionally(failure)
            }
        }
        try {
            while (!end.isDone) {
                val next = events.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                if (next == null || expired()) break
                // Once a call starts, finish it and record the receipt even if the guest dies.
                if (!end.isDone) next.run()
            }
            stop(AttemptEnd.TimedOut)
            return end.join()
        } finally {
            try {
                stop(AttemptEnd.Cancelled)
            } finally {
                driver.join()
            }
        }
    }
}
