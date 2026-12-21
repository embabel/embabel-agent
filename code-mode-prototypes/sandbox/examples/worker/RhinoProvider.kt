package com.embabel.agent.codemode.prototype.sandbox.worker

import com.embabel.agent.codemode.prototype.sandbox.api.Control
import com.embabel.agent.codemode.prototype.sandbox.spi.Attempt
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptHandle
import com.embabel.agent.codemode.prototype.sandbox.spi.HostPort
import com.embabel.agent.codemode.prototype.sandbox.spi.Profile
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import java.io.File
import java.nio.file.Path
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
        val classpath = listOf(RhinoWorker::class.java, Context::class.java, Unit::class.java)
            .joinToString(File.pathSeparator) { Path.of(it.protectionDomain.codeSource.location.toURI()).toString() }
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        return launchWorker("rhino", attempt, port,
            java.toString(), "-Xmx32m", "-XX:-UsePerfData", "-cp", classpath, RhinoWorker::class.java.name,
        )
    }
}
