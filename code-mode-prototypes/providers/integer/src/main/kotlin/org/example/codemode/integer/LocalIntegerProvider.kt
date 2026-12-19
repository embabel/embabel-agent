package org.example.codemode.integer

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
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** Runs integer formulas in a separate process. The worker protocol has no callback frames. */
class LocalIntegerProvider : SandboxProvider {
    override val profile = Profile(
        "local-integer",
        setOf(Control.HOST_CALLS_ONLY, Control.SEPARATE_PROCESS, Control.WORKER_TIMEOUT),
        IntegerExpressions.LANGUAGE_ID,
    )

    private val slot = Semaphore(1)

    override fun start(attempt: Attempt, port: HostPort): AttemptHandle = IntegerAttempt(attempt, slot)
}

private class IntegerAttempt(attempt: Attempt, slot: Semaphore) : AttemptHandle {
    private val deadline = System.nanoTime() + minOf(attempt.deadline, Duration.ofSeconds(5))
        .coerceAtLeast(Duration.ZERO).toNanos()
    private val end = CompletableFuture<AttemptEnd>()
    @Volatile private var process: Process? = null

    init {
        val input = IntegerExpressions.integer(attempt.inputJson)
        if (attempt.languageId != IntegerExpressions.LANGUAGE_ID || input == null ||
            !IntegerExpressions.validFrame(attempt.source) || !attempt.deadline.isPositive
        ) {
            end.complete(AttemptEnd.Failed("Invalid attempt"))
        } else if (!slot.tryAcquire()) {
            end.complete(AttemptEnd.Failed("Worker busy"))
        } else {
            end.whenComplete { _, _ -> process?.destroyForcibly() }
            end.completeOnTimeout(AttemptEnd.TimedOut, deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
            Thread.ofVirtual().inheritInheritableThreadLocals(false).start {
                val answer = try {
                    exchange(attempt.source, input)
                } catch (_: Exception) {
                    AttemptEnd.Lost
                } finally {
                    slot.release()
                }
                end.complete(if (expired()) AttemptEnd.TimedOut else answer)
            }
        }
    }

    // The timer can run late. Check the deadline before launch, disclosure and result publication.
    private fun expired() = deadline - System.nanoTime() <= 0

    private fun exchange(source: String, input: Long): AttemptEnd {
        if (end.isDone) return end.join()
        if (expired()) return AttemptEnd.TimedOut
        val home = Path.of(System.getProperty("java.home"))
        val classpath = listOf(IntegerWorker::class.java, Unit::class.java).joinToString(File.pathSeparator) {
            Path.of(it.protectionDomain.codeSource.location.toURI()).toString()
        }
        val child = ProcessBuilder(
            home.resolve("bin/java").toString(), "-Xmx16m", "-XX:-UsePerfData", "-XX:+DisableAttachMechanism",
            "-XX:ActiveProcessorCount=1", "--limit-modules=java.base", "-cp", classpath, IntegerWorker::class.java.name,
        ).apply {
            environment().clear()
            directory(home.toFile())
            redirectError(ProcessBuilder.Redirect.DISCARD)
        }.start()
        process = child
        try {
            // A stop can race process creation. Do not send the input after an observed stop.
            if (end.isDone) return end.join()
            if (expired()) return AttemptEnd.TimedOut
            DataOutputStream(child.outputStream).use {
                it.writeUTF(source)
                it.writeLong(input)
            }
            return when (child.waitFor()) {
                0 -> DataInputStream(child.inputStream).use {
                    val result = it.readLong()
                    if (it.read() == -1) AttemptEnd.Returned(result.toString()) else AttemptEnd.Lost
                }
                2 -> AttemptEnd.Failed("Invalid expression")
                else -> AttemptEnd.Lost
            }
        } finally {
            if (child.isAlive) child.destroyForcibly()
            child.waitFor()
            process = null
        }
    }

    override fun await(): AttemptEnd = end.get()

    override fun requestStop() {
        end.complete(AttemptEnd.Cancelled)
    }

    override fun close() = requestStop()
}

/** One fixed-size numeric response or a nonzero exit. No program text in diagnostics. */
private object IntegerWorker {
    @JvmStatic
    fun main(args: Array<String>) {
        val request = DataInputStream(System.`in`)
        val result = try {
            val source = request.readUTF()
            val input = request.readLong()
            require(request.read() == -1)
            IntegerExpressions.evaluate(source, input)
        } catch (_: IllegalArgumentException) {
            exitProcess(2)
        } catch (_: ArithmeticException) {
            exitProcess(2)
        }
        DataOutputStream(System.out).use { it.writeLong(result) }
    }
}
