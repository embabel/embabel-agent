package com.embabel.agent.codemode.prototype.sandbox.live

import com.embabel.agent.codemode.prototype.sandbox.api.Draft
import com.embabel.agent.core.Action
import com.embabel.agent.core.AgentProcess
import com.embabel.agent.core.internal.LlmOperations
import com.embabel.agent.core.support.LlmInteraction
import com.embabel.agent.test.integration.ScriptedLlmOperations
import com.embabel.chat.Message
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * A test-only model adapter. The configured executable reads the prompt on stdin and
 * writes only the generated source on stdout. No scripted response is queued.
 */
internal class LiveAuthor @JvmOverloads constructor(
    private val executable: Path,
    private val directory: Path,
    private val outputDirectory: Path = Path.of("target", "live"),
    private val extension: String = "js",
    private val withheld: List<String> = emptyList(),
) : LlmOperations by ScriptedLlmOperations() {

    var requests = 0
        private set

    lateinit var source: String
        private set

    override fun <O> createObject(
        messages: List<Message>,
        interaction: LlmInteraction,
        outputClass: Class<O>,
        agentProcess: AgentProcess,
        action: Action?,
    ): O {
        require(outputClass == Draft::class.java)
        require(interaction.tools.isEmpty() && interaction.toolGroups.isEmpty())
        check(++requests == 1) { "A saved program cannot ask the author for new code" }
        val prompt = messages.joinToString("\n") { it.content }
        check(withheld.none { it in prompt }) { "Author prompt contains a withheld fixture value" }
        val artifacts = Files.createDirectories(outputDirectory)
        val input = Files.writeString(artifacts.resolve("prompt.txt"), prompt)
        require(extension.matches(Regex("[a-z]{1,12}")))
        val output = artifacts.resolve("program.$extension")
        source = requestText(executable, directory, input, output)
        return outputClass.cast(Draft(source))
    }
}

/** The Action and tool-loop comparisons use the same bounded, one-request model adapter. */
internal fun requestText(executable: Path, directory: Path, input: Path, output: Path): String {
    require(executable.isAbsolute && Files.isExecutable(executable)) {
        "Set the test's author command to an absolute executable path"
    }
    Files.deleteIfExists(output)
    val command = ProcessBuilder(executable.toString())
        .directory(directory.toFile())
        .redirectInput(input.toAbsolutePath().toFile())
        .redirectOutput(output.toAbsolutePath().toFile())
        .redirectError(output.resolveSibling("${output.fileName}.stderr").toFile())
        .start()
    try {
        check(command.waitFor(5, TimeUnit.MINUTES)) { "The author exceeded its five-minute deadline" }
        check(command.exitValue() == 0) {
            "The author exited with status ${command.exitValue()}. See ${output.fileName}.stderr in the test output."
        }
    } finally {
        if (command.isAlive) {
            command.descendants().forEach { it.destroyForcibly() }
            command.destroyForcibly()
        }
    }
    check(Files.size(output) in 1L..65536L) { "Expected 1 to 65536 bytes of source" }
    return Files.readString(output).also { check(it.isNotBlank()) { "The author returned no text" } }
}
