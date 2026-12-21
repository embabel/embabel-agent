package com.embabel.agent.codemode.prototype.sandbox.worker

import com.embabel.agent.codemode.prototype.sandbox.spi.Attempt
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptEnd
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptHandle
import com.embabel.agent.codemode.prototype.sandbox.spi.HostPort
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.UTFDataFormatException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Both local JavaScript workers use the same bounded frames, call budget and watchdog. */
internal fun launchWorker(engine: String, attempt: Attempt, port: HostPort, vararg command: String): AttemptHandle {
    val started = System.nanoTime()
    val process = ProcessBuilder(*command).apply {
        environment().clear()
        redirectError(ProcessBuilder.Redirect.DISCARD)
    }.start()
    try {
        return WorkerHandle(process, attempt, port, started, engine)
    } catch (failure: Throwable) {
        process.destroyForcibly()
        throw failure
    }
}

private class WorkerHandle(
    private val process: Process,
    attempt: Attempt,
    port: HostPort,
    started: Long,
    engine: String,
) : AttemptHandle {
    private val end = CompletableFuture<AttemptEnd>()
    private val bridge = thread(start = false, isDaemon = true, name = "$engine-host-port") {
        val answer = try {
            exchange(attempt, port)
        } catch (tooLarge: UTFDataFormatException) {
            AttemptEnd.Failed("Message exceeds frame limit")
        } catch (lost: IOException) {
            AttemptEnd.Lost
        } catch (failure: Exception) {
            AttemptEnd.Failed("Host call failed")
        }
        end.complete(answer)
    }

    init {
        // The timer must also stop a guest that never asks the host for anything.
        end.whenComplete { _, _ ->
            process.destroyForcibly()
            if (Thread.currentThread() !== bridge) bridge.interrupt()
        }
        val remaining = attempt.deadline.toNanos() - (System.nanoTime() - started)
        end.completeOnTimeout(AttemptEnd.TimedOut, remaining.coerceAtLeast(0), TimeUnit.NANOSECONDS)
        bridge.start()
    }

    private fun exchange(attempt: Attempt, port: HostPort): AttemptEnd {
        val send = DataOutputStream(process.outputStream)
        val receive = DataInputStream(process.inputStream)
        send.writeUTF(attempt.source)
        send.writeUTF(attempt.inputJson)
        send.flush()
        var calls = 0
        while (!end.isDone) {
            val frame = receive.readUTF()
            val payload = frame.drop(1)
            when (frame.firstOrNull()) {
                'R' -> return AttemptEnd.Returned(payload)
                'E' -> return AttemptEnd.Failed(payload)
                'C' -> {
                    val operation = receive.readUTF()
                    if (++calls > 64) return AttemptEnd.Failed("Worker call limit exceeded")
                    if (end.isDone) break
                    val answer = port.call(operation, payload)
                    send.writeUTF(answer)
                    send.flush()
                }
                else -> return AttemptEnd.Lost
            }
        }
        return end.join()
    }

    override fun await(): AttemptEnd = end.get()

    override fun requestStop() {
        end.complete(AttemptEnd.Cancelled)
    }

    override fun close() {
        requestStop()
        process.destroyForcibly()
        process.waitFor(1, TimeUnit.SECONDS)
    }
}
