package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.api.tool.Tool
import com.embabel.agent.codemode.prototype.sandbox.api.Reply
import com.embabel.agent.codemode.prototype.sandbox.live.requestText
import com.embabel.agent.codemode.prototype.sandbox.worker.RhinoProvider
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

class FollowUpLoopsTest {
    private val json = jacksonObjectMapper()

    @Test fun recorded() = exercise(null)

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_FOLLOW_UP_LOOPS", matches = "1")
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_SCENARIO_AUTHOR", matches = ".+")
    fun live(@TempDir directory: Path) = exercise(directory)

    private data class Customer(val customer: String)
    private data class Query(val statement: String, val region: String, val minimum: Int)

    private fun exercise(directory: Path?) {
        for (case in SalesCase.entries) {
            FollowUpFixture(case, RhinoProvider()).use { fixture ->
                val catalog = fixture.catalog
                val contract = ServiceEnvironment(catalog, Unit::class.java, FollowUpReport::class.java).describe()
                val task = catalog.functions.fold("$QUESTION\n$contract") { text, fn ->
                    text.replace("${fn.operation}(", "${fn.name}(")
                }
                for (parallel in listOf(false, true)) {
                    val label = if (parallel) "parallel" else "default"
                    val name = "$label-${case.name.lowercase()}"
                    fixture.calls.clear()
                    val tools = catalog.functions.map { fn ->
                        require(!fn.isWrite)
                        val schema = if (fn.name == "sql") Query::class.java else Customer::class.java
                        val count = AtomicInteger()
                        Tool.create(fn.name, fn.description, Tool.InputSchema.of(schema)) { args ->
                            check(count.incrementAndGet() <= fn.maxCalls)
                            val result = catalog.invoke(fn.operation, json.readTree(args))
                            check(result is Reply.Released) { "Refused ${fn.operation}" }
                            Tool.Result.text(json.writeValueAsString(result.value))
                        }
                    }
                    val tape = if (directory == null) Files.readAllLines(recordings.resolve("$name.jsonl")) else null
                    val turns = mutableListOf<String>()
                    val report = runFollowUpLoop(parallel, task, tools) { prompt ->
                        val n = turns.size
                        if (n == 0) assertFalse(listOf("C17", "C24", "C39", "team-violet").any { it in prompt })
                        if (n == 0 && tape != null) assertEquals(Files.readString(recordings.resolve("loop-prompt.txt")), prompt)
                        if (tape != null && name == "default-original" && n == tape.lastIndex)
                            assertEquals(Files.readString(recordings.resolve("loop-final-prompt.txt")), prompt)
                        val reply = if (directory == null) checkNotNull(tape)[n] else {
                            val folder = Files.createDirectories(generated.resolve(name))
                            val input = Files.writeString(folder.resolve("prompt-$n.txt"), prompt)
                            requestText(Path.of(System.getenv("CODE_MODE_SCENARIO_AUTHOR")), directory,
                                input, folder.resolve("reply-$n.json"))
                        }
                        turns += json.writeValueAsString(json.readTree(reply))
                        reply
                    }
                    fixture.verify(label, report)
                    if (tape != null) assertEquals(tape.size, turns.size)
                    else Files.write(generated.resolve("$name.jsonl"), turns)
                    val batches = turns.map { json.readTree(it).path("calls").size() }
                    val threads = fixture.calls.map { it.thread }.distinct().size
                    println("$label $case turns=${turns.size} batches=$batches threads=$threads live=${tape == null}")
                }
            }
        }
    }
}
