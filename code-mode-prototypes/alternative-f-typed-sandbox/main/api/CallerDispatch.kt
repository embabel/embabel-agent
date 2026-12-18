package com.embabel.agent.codemode.prototype.f.api

import com.embabel.agent.codemode.prototype.f.spi.Attempt
import com.embabel.agent.codemode.prototype.f.spi.AttemptEnd
import com.embabel.agent.codemode.prototype.f.spi.AttemptHandle
import com.embabel.agent.codemode.prototype.f.spi.HostPort
import com.embabel.agent.codemode.prototype.f.spi.SandboxProvider
import java.io.IOException
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** One mailbox per run. Only the thread draining it may enter the application's port. */
internal class CallerDispatch(private val attempt: Attempt, private val host: HostPort) {
    private enum class Phase { READY, CALLING, CLOSED }

    private val deadline = System.nanoTime() + attempt.deadline.toNanos()
    private val end = CompletableFuture<AttemptEnd>()
    private val events = ArrayBlockingQueue<Runnable>(1)
    private val wake = Runnable {}
    private val phase = AtomicReference(Phase.READY)
    private val active = AtomicReference<AttemptHandle?>()

    private fun expired() = deadline - System.nanoTime() <= 0

    private fun stop(reason: AttemptEnd) {
        if (!end.complete(reason)) return
        val handle = active.getAndSet(null) ?: return
        // A slow provider stop must not pin the caller or inherit its application context.
        Thread.ofVirtual().name("sandbox-stop").inheritInheritableThreadLocals(false).start {
            try {
                handle.requestStop()
            } catch (_: Exception) {
                // The attempt is already terminal. The transport still owns close().
            }
        }
    }

    // Keep the slot reserved while the owner is running a host operation.
    private val relay = HostPort { operation, args ->
        if (end.isDone || phase.get() == Phase.CLOSED) throw IOException("Attempt closed")
        if (!phase.compareAndSet(Phase.READY, Phase.CALLING)) {
            if (phase.get() != Phase.CLOSED) stop(AttemptEnd.Failed("Concurrent callbacks"))
            throw IOException("Callback unavailable")
        }
        val reply = CompletableFuture<String>()
        val dispatch = Runnable {
            if (reply.isDone || end.isDone || phase.get() == Phase.CLOSED) return@Runnable
            val result = host.call(operation, args)
            when {
                Thread.currentThread().isInterrupted -> stop(AttemptEnd.Cancelled)
                expired() -> stop(AttemptEnd.TimedOut)
                !end.isDone && phase.get() == Phase.CALLING -> reply.complete(result)
            }
        }
        try {
            if (!events.offer(dispatch)) throw IOException("Attempt closed")
            CompletableFuture.anyOf(reply, end).get() as? String ?: throw IOException("Attempt closed")
        } catch (interruption: InterruptedException) {
            stop(AttemptEnd.Lost)
            Thread.currentThread().interrupt()
            throw IOException("Interrupted callback", interruption)
        } finally {
            reply.cancel(false)
            phase.compareAndSet(Phase.CALLING, Phase.READY)
        }
    }

    private fun drive(provider: SandboxProvider) {
        try {
            val result = provider.start(attempt, relay).use { handle ->
                active.set(handle)
                try {
                    if (end.isDone) {
                        active.getAndSet(null)?.requestStop()
                        AttemptEnd.Cancelled
                    } else {
                        val answer = handle.await()
                        if (phase.getAndSet(Phase.CLOSED) != Phase.CALLING) return@use answer
                        // Unblock the pending relay before close() can wait on its transport.
                        val terminal = if (answer is AttemptEnd.Returned)
                            AttemptEnd.Failed("Result before callback completion") else answer
                        end.complete(terminal)
                        terminal
                    }
                } finally {
                    phase.set(Phase.CLOSED)
                    active.set(null)
                }
            }
            end.complete(if (result is AttemptEnd.Returned && expired()) AttemptEnd.TimedOut else result)
        } catch (_: IOException) {
            end.complete(AttemptEnd.Lost)
        } catch (failure: Throwable) {
            end.completeExceptionally(failure)
        }
    }

    fun run(provider: SandboxProvider): AttemptEnd {
        if (Thread.currentThread().isInterrupted) return AttemptEnd.Cancelled
        if (expired()) return AttemptEnd.TimedOut
        end.whenComplete { _, _ -> events.offer(wake) }
        // A provider can issue calls in start or await. Neither may block the owner.
        val driver = Thread.ofVirtual().name("sandbox-transport").inheritInheritableThreadLocals(false)
            .start { drive(provider) }
        var interrupted = false
        try {
            while (!end.isDone) {
                val next = events.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                if (next == null || expired()) break
                // Once a call starts, finish it and record the receipt even if the guest dies.
                if (!end.isDone) next.run()
            }
            stop(AttemptEnd.TimedOut)
            return end.join()
        } catch (_: InterruptedException) {
            interrupted = true
            return AttemptEnd.Cancelled
        } finally {
            stop(AttemptEnd.Cancelled)
            try {
                // Cleanup may outlast this grace period. The relay is already closed to new calls.
                driver.join(Duration.ofMillis(250))
            } catch (_: InterruptedException) {
                interrupted = true
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}
