package com.embabel.agent.codemode.prototype.services.remote

import com.embabel.agent.codemode.prototype.sandbox.api.Control
import com.embabel.agent.codemode.prototype.sandbox.api.JAVASCRIPT_ABI
import com.embabel.agent.codemode.prototype.sandbox.spi.Attempt
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptEnd
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptHandle
import com.embabel.agent.codemode.prototype.sandbox.spi.HostPort
import com.embabel.agent.codemode.prototype.sandbox.spi.Profile
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import tools.jackson.core.JacksonException
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Test-only launch data. All values come from the trusted application, never the draft. */
internal data class RemoteWorker(
    val languageId: String, val directory: String, val command: List<String>, val runtimePrefix: String,
)

/** Test provider. Each attempt gets a fresh container and its own Docker attach stream over SSH. */
internal class RemoteProvider(
    private val crashAfter: String? = null,
    private val killAfter: String? = null,
    private val worker: RemoteWorker? = null,
    private val onConnect: (Process) -> Unit = {},
) : SandboxProvider {
    override val profile = Profile(
        worker?.let { "remote-${it.languageId}" } ?: "remote-js",
        setOf(Control.HOST_CALLS_ONLY, Control.SEPARATE_PROCESS, Control.WORKER_TIMEOUT),
        worker?.languageId ?: JAVASCRIPT_ABI,
    )

    val sessions = CopyOnWriteArrayList<Session>()

    override fun start(attempt: Attempt, port: HostPort): AttemptHandle {
        val deadline = System.nanoTime() + attempt.deadline.toNanos()
        val run = UUID.randomUUID().toString()
        val directory = Files.createTempDirectory("remote-worker-")
        val cid = directory.resolve("cid")
        try {
            val process = launch(run, cid)
            onConnect(process)
            return RemoteHandle(process, attempt, port, run, cid, deadline, crashAfter, killAfter, worker?.runtimePrefix, sessions::add)
        } catch (e: Exception) {
            Files.deleteIfExists(cid)
            Files.deleteIfExists(directory)
            throw e
        }
    }

    private fun launch(run: String, cid: Path): Process {
        val target = requireNotNull(System.getenv("CODE_MODE_SANDBOX_SSH"))
        require(target.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9.-]*")))
        val image = System.getenv("CODE_MODE_SANDBOX_IMAGE") ?: "node:26-trixie"
        require(image.isNotBlank() && !image.startsWith("-"))
        val command = mutableListOf(
            "docker", "--host", "ssh://$target", "run", "--pull=never", "--rm", "-i",
            "--label=embabel.g.run=$run", "--cidfile=$cid", "--network=none", "--read-only",
            "--user=65534:65534", "--cap-drop=ALL", "--security-opt=no-new-privileges",
            "--memory=128m", "--cpus=1", "--pids-limit=32", "--workdir=/",
        )
        // An existing Linux image can also use a preinstalled runtime on the Docker host.
        fun mount(variable: String, destination: String): Boolean {
            val file = System.getenv(variable) ?: return false
            require(file.startsWith("/") && ',' !in file)
            command.add("--mount=type=bind,source=$file,target=$destination,readonly")
            return true
        }
        val launch = if (worker == null) {
            val node = if (mount("CODE_MODE_SANDBOX_NODE", "/node")) "/node" else "node"
            mount("CODE_MODE_SANDBOX_LIBATOMIC", "/usr/lib/libatomic.so.1")
            val script = Files.readString(Path.of("services/examples/remote/worker.cjs"))
            listOf(node, "--permission", "--max-old-space-size=32", "-e", script)
        } else {
            require(worker.directory.startsWith("/") && ',' !in worker.directory)
            command.add("--mount=type=bind,source=${worker.directory},target=/worker,readonly")
            worker.command
        }
        // The independent watchdog also covers a blocked synchronous read after the SSH client disappears.
        command.addAll(listOf("--entrypoint=/usr/bin/timeout", image, "-s", "KILL", "6") + launch)
        return ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    }

    companion object {
        fun sha256(source: String): String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source.toByteArray()))
    }
}

/** Diagnostic evidence retained by the test host only. */
internal class Session(val source: String, val sha256: String, val worker: String, val runtime: String) {
    val operations = mutableListOf<String>()
    var killed = false
    var diagnostic: String? = null
}

private class RemoteHandle(
    private val process: Process,
    private val attempt: Attempt,
    private val port: HostPort,
    private val run: String,
    private val cid: Path,
    private val deadline: Long,
    private val crashAfter: String?,
    private val killAfter: String?,
    private val runtimePrefix: String?,
    private val record: (Session) -> Unit,
) : AttemptHandle {
    private val end = CompletableFuture<AttemptEnd>()
    private val input = DataInputStream(process.inputStream)
    private val output = DataOutputStream(process.outputStream)
    private val bridge = thread(isDaemon = true, start = false, name = "remote-host-port") {
        val answer = try {
            exchange()
        } catch (_: IOException) {
            AttemptEnd.Lost
        } catch (_: JacksonException) {
            AttemptEnd.Lost
        } catch (_: Exception) {
            AttemptEnd.Failed("Host bridge failed")
        }
        end.complete(answer)
    }

    init {
        end.completeOnTimeout(AttemptEnd.TimedOut, remaining(), TimeUnit.NANOSECONDS)
        end.whenComplete { _, _ ->
            if (Thread.currentThread() !== bridge) {
                process.destroyForcibly()
                bridge.interrupt()
            }
        }
        bridge.start()
    }

    private fun remaining() = (deadline - System.nanoTime()).coerceAtLeast(0)

    private fun exchange(): AttemptEnd {
        send(mapOf(
            "type" to "start", "run" to run, "source" to attempt.source,
            "input" to json.readTree(attempt.inputJson), "timeoutMs" to (remaining() / 1_000_000).coerceAtLeast(1),
        ))
        // Docker writes the cidfile during startup. Read it only after the first frame.
        val container by lazy { Files.readString(cid).trim() }
        val frames = RemoteFrames(input, run, attempt.source, { container }, runtimePrefix, record)
        return frames.exchange { session, seq, operation, args ->
            dispatch(session, container, seq, operation, args)
        }
    }

    private fun dispatch(session: Session, container: String, seq: Int, operation: String, args: JsonNode): AttemptEnd? {
        if (end.isDone || remaining() == 0L) return AttemptEnd.TimedOut
        val result = port.call(operation, json.writeValueAsString(args))
        if (end.isDone || remaining() == 0L) return AttemptEnd.TimedOut
        val reply = json.readTree(result)
        if (operation == killAfter && reply.path("kind").stringValue() == "ok") {
            // Use the host's cidfile, never a target supplied by JavaScript.
            check(container.matches(Regex("[0-9a-f]{64}")))
            val target = requireNotNull(System.getenv("CODE_MODE_SANDBOX_SSH"))
            val kill = ProcessBuilder("docker", "--host", "ssh://$target", "kill", "--signal=KILL", container).start()
            try {
                check(kill.waitFor(3, TimeUnit.SECONDS) && kill.exitValue() == 0)
                check(kill.inputStream.bufferedReader().readText().trim() == container)
            } finally {
                if (kill.isAlive) kill.destroyForcibly()
            }
            check(input.read() == -1) { "Expected EOF after Docker killed the worker" }
            session.killed = true
            return AttemptEnd.Lost
        }
        if (operation == crashAfter && reply.path("kind").stringValue() == "ok") {
            // Withhold the successful reply and wait for the remote process to close its stream.
            send(mapOf("type" to "crash", "run" to run, "seq" to seq))
            check(input.read() == -1) { "Expected EOF after worker termination" }
            return AttemptEnd.Lost
        }
        send(mapOf("type" to "reply", "seq" to seq, "reply" to reply))
        return null
    }

    private fun send(frame: Map<String, Any>) {
        val bytes = json.writeValueAsBytes(frame)
        if (bytes.size !in 1..MAX_FRAME) throw IOException("Oversize frame")
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }

    override fun await(): AttemptEnd = end.get()

    override fun requestStop() {
        end.complete(AttemptEnd.Cancelled)
    }

    override fun close() {
        requestStop()
        if (!process.waitFor(1, TimeUnit.SECONDS)) process.destroyForcibly()
        Files.deleteIfExists(cid)
        Files.deleteIfExists(cid.parent)
    }

    companion object {
        private val json = jacksonObjectMapper()
    }
}

private const val MAX_FRAME = 262144

/** One ordered worker stream. Only a validated call can reach the host. */
internal class RemoteFrames(
    private val input: DataInputStream,
    private val run: String,
    private val source: String,
    private val containerId: () -> String,
    private val runtimePrefix: String?,
    private val record: (Session) -> Unit,
) {
    fun exchange(
        dispatch: (Session, Int, String, JsonNode) -> AttemptEnd?,
    ): AttemptEnd = try {
        readFrames(dispatch)
    } catch (_: IOException) {
        AttemptEnd.Lost
    } catch (_: JacksonException) {
        AttemptEnd.Lost
    }

    private fun readFrames(
        dispatch: (Session, Int, String, JsonNode) -> AttemptEnd?,
    ): AttemptEnd {
        val ready = receive()
        val container = containerId()
        val hash = RemoteProvider.sha256(source)
        val worker = container.take(12)
        val arch = ready.text("arch") ?: return AttemptEnd.Lost
        if (ready.text("type") != "ready" || ready.text("run") != run || ready.text("sha256") != hash ||
            !container.matches(Regex("[0-9a-f]{64}")) || ready.text("worker") != worker ||
            ready.text("platform") != "linux" || arch.isBlank()) return AttemptEnd.Lost
        val engine = if (runtimePrefix == null) {
            val node = ready.text("node")?.takeIf { it.isNotBlank() } ?: return AttemptEnd.Lost
            "Node $node"
        } else {
            ready.text("runtime")?.takeIf { it.isNotBlank() && it.startsWith(runtimePrefix) }
                ?: return AttemptEnd.Lost
        }
        if (ready.size() != 7) return AttemptEnd.Lost
        val session = Session(source, hash, worker, "linux/$arch $engine")
        record(session)
        var calls = 0
        while (true) {
            val frame = receive()
            when (frame.text("type")) {
                "call" -> {
                    val operation = frame.text("operation") ?: return AttemptEnd.Lost
                    val args = frame.path("args")
                    if (frame.size() != 4 || frame.integer("seq") != calls + 1 || !args.isObject)
                        return AttemptEnd.Lost
                    if (calls >= 64) return AttemptEnd.Failed("Worker call limit exceeded")
                    session.operations.add(operation)
                    calls++
                    dispatch(session, calls, operation, args)?.let { return it }
                }
                "result" -> {
                    if (frame.size() != 3 || !frame.has("value") || frame.integer("calls") != calls)
                        return AttemptEnd.Lost
                    // Each worker exits after its terminal frame. Reject even a partial extra frame.
                    if (input.read() != -1) return AttemptEnd.Lost
                    return AttemptEnd.Returned(decoder.writeValueAsString(frame.path("value")))
                }
                "timeout" -> return if (frame.size() == 1) AttemptEnd.TimedOut else AttemptEnd.Lost
                "failed" -> {
                    if (frame.propertyNames().any { it !in failureFields } ||
                        frame.has("position") && frame.integer("position") == null ||
                        frame.has("code") && frame.text("code") == null ||
                        frame.has("error") && frame.text("error") == null) return AttemptEnd.Lost
                    session.diagnostic = (frame.text("code") ?: frame.text("error"))
                        ?.takeIf { it.matches(Regex("[A-Za-z_]{1,64}")) }
                    return AttemptEnd.Failed(if (runtimePrefix == null) "Remote JavaScript failed" else "Remote evaluation failed")
                }
                else -> return AttemptEnd.Lost
            }
        }
    }

    private fun JsonNode.text(key: String) = path(key).takeIf { it.isString }?.stringValue()

    private fun JsonNode.integer(key: String) =
        path(key).takeIf { it.isIntegralNumber && it.canConvertToInt() }?.intValue()

    private fun receive(): JsonNode {
        val size = input.readInt()
        if (size !in 1..MAX_FRAME) throw IOException("Invalid frame length")
        val bytes = ByteArray(size).also { input.readFully(it) }
        val frame = decoder.readTree(bytes.decodeToString(throwOnInvalidSequence = true))
        if (!frame.isObject) throw IOException("Expected worker object")
        return frame
    }

    companion object {
        private val failureFields = setOf("type", "code", "position", "error")
        private val decoder = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .build()
    }
}
