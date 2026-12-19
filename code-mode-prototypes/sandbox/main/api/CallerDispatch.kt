package com.embabel.agent.codemode.prototype.sandbox.api

import com.embabel.agent.codemode.prototype.sandbox.spi.Attempt
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptEnd
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptHandle
import com.embabel.agent.codemode.prototype.sandbox.spi.HostPort
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import java.io.IOException
import java.time.Duration
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Both modes bound the transport wait. Only caller dispatch hands callbacks to the waiting thread. */
internal class CallerDispatch(private val attempt: Attempt, private val host: HostPort) {
    private enum class Phase { READY, CALLING, CLOSED }

    private val deadline = System.nanoTime() + attempt.deadline.toNanos()
    private val end = CompletableFuture<AttemptEnd>()
    // Cleanup can join the callback thread, and can itself fail. Release the relay first.
    private val disconnected = CompletableFuture<Unit>()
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
            CompletableFuture.anyOf(reply, disconnected).get() as? String ?: throw IOException("Attempt closed")
        } catch (interruption: InterruptedException) {
            // A watchdog may interrupt the relay before await reports the timeout.
            stop(if (expired()) AttemptEnd.TimedOut else AttemptEnd.Lost)
            Thread.currentThread().interrupt()
            throw IOException("Interrupted callback", interruption)
        } finally {
            reply.cancel(false)
            phase.compareAndSet(Phase.CALLING, Phase.READY)
        }
    }

    private fun drive(open: () -> AttemptHandle, disconnect: () -> Unit) {
        try {
            val result = open().use { handle ->
                active.set(handle)
                try {
                    if (end.isDone) {
                        active.getAndSet(null)?.requestStop()
                        AttemptEnd.Cancelled
                    } else {
                        val answer = try {
                            handle.await()
                        } catch (_: Exception) {
                            AttemptEnd.Lost
                        }
                        val pending = phase.getAndSet(Phase.CLOSED) == Phase.CALLING
                        val terminal = if (pending && answer is AttemptEnd.Returned)
                            AttemptEnd.Failed("Result before callback completion") else answer
                        // Slow cleanup cannot turn known cancellation or loss into a deadline expiry.
                        // A candidate result still needs a clean close before it can be assessed.
                        if (terminal !is AttemptEnd.Returned) end.complete(terminal)
                        terminal
                    }
                } finally {
                    disconnect()
                    active.set(null)
                }
            }
            end.complete(if (result is AttemptEnd.Returned && expired()) AttemptEnd.TimedOut else result)
        } catch (_: IOException) {
            end.complete(AttemptEnd.Lost)
        } catch (_: CancellationException) {
            // Losing a local future does not confirm cancellation of a remote worker.
            end.complete(AttemptEnd.Lost)
        } catch (failure: Throwable) {
            end.completeExceptionally(failure)
        }
    }

    fun run(
        provider: SandboxProvider,
        callbacks: CallbackThread = CallbackThread.CALLER,
        closePort: () -> Unit = {},
    ): AttemptEnd {
        if (Thread.currentThread().isInterrupted) return AttemptEnd.Cancelled
        if (expired()) return AttemptEnd.TimedOut
        val direct = callbacks == CallbackThread.PROVIDER
        fun disconnect() {
            phase.set(Phase.CLOSED)
            closePort()
            disconnected.complete(Unit)
        }
        end.whenComplete { _, _ ->
            disconnect()
            events.offer(wake)
        }
        // PROVIDER decorators can capture a scoped identity synchronously in start. CALLER
        // must start off-thread because a synchronous callback needs the owner's mailbox.
        val started = if (direct) try {
            provider.start(attempt, host)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return AttemptEnd.Cancelled
        } catch (_: Exception) {
            return AttemptEnd.Lost
        } else null
        val driver = Thread.ofVirtual().name("sandbox-transport").inheritInheritableThreadLocals(false)
            .start { drive({ started ?: provider.start(attempt, relay) }, ::disconnect) }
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
