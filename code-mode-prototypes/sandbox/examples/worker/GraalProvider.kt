package com.embabel.agent.codemode.prototype.sandbox.worker

import com.embabel.agent.codemode.prototype.sandbox.api.Control
import com.embabel.agent.codemode.prototype.sandbox.spi.Attempt
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptHandle
import com.embabel.agent.codemode.prototype.sandbox.spi.HostPort
import com.embabel.agent.codemode.prototype.sandbox.spi.Profile
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import java.io.File
import java.nio.file.Files
import java.nio.file.Path

/** Opt-in example. Only the child needs JDK 25, Polyglot and the native isolate image. */
class GraalProvider(
    runtimePath: Path = Path.of("providers/javascript-isolate/target/runtime-path.txt"),
) : SandboxProvider {
    override val profile = Profile(
        "graal-js-worker",
        setOf(Control.HOST_CALLS_ONLY, Control.SEPARATE_PROCESS, Control.WORKER_TIMEOUT),
    )

    private val java = Path.of(checkNotNull(System.getenv("CODE_MODE_GRAAL_HOME")), "bin", "java")
    private val build = Path.of("providers/javascript-isolate/target").toAbsolutePath()
    private val modules = Files.readString(runtimePath).trim()
        .split(File.pathSeparator).filter { it.endsWith(".jar") } + build.resolve("classes").toString()

    override fun start(attempt: Attempt, port: HostPort): AttemptHandle {
        require(attempt.languageId == profile.languageId)
        return launchWorker("graal", attempt, port,
            java.toString(), "-Xmx64m", "-XX:-UsePerfData",
            "--module-path", modules.joinToString(File.pathSeparator),
            "--enable-native-access=org.graalvm.truffle",
            "-Dpolyglot.engine.userResourceCache=${build.resolve("graal")}",
            "-m", "org.example.codemode.javascript/org.example.codemode.javascript.ServiceWorker",
        )
    }
}
