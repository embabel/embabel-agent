package com.embabel.agent.codemode.prototype.sandbox.worker

import com.embabel.agent.codemode.prototype.sandbox.api.Control
import com.embabel.agent.codemode.prototype.sandbox.spi.Attempt
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptEnd
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptHandle
import com.embabel.agent.codemode.prototype.sandbox.spi.HostPort
import com.embabel.agent.codemode.prototype.sandbox.spi.Profile
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.UTFDataFormatException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.mozilla.javascript.Context

/**
 * Test provider for synchronous JavaScript. A fresh JVM has a small heap, no inherited
 * environment and a single JSON bridge. It has no OS network or filesystem policy.
 */
class RhinoProvider : SandboxProvider {

    override val profile = Profile(
        "rhino-worker",
        setOf(Control.HOST_CALLS_ONLY, Control.SEPARATE_PROCESS, Control.WORKER_TIMEOUT),
    )

    override fun start(attempt: Attempt, port: HostPort): AttemptHandle {
        val started = System.nanoTime()
        val classpath = listOf(RhinoWorker::class.java, Context::class.java, Unit::class.java)
            .joinToString(File.pathSeparator) { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        val process = ProcessBuilder(
            java.toString(), "-Xmx32m", "-XX:-UsePerfData", "-cp", classpath, RhinoWorker::class.java.name,
        ).apply {
            environment().clear()
            redirectError(ProcessBuilder.Redirect.DISCARD)
        }.start()
        return WorkerHandle(process, attempt, port, started)
    }
}

private class WorkerHandle(
    private val process: Process,
    attempt: Attempt,
    port: HostPort,
    started: Long,
) : AttemptHandle {
    private val end = CompletableFuture<AttemptEnd>()
    private val bridge = thread(start = false, isDaemon = true, name = "rhino-host-port") {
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
