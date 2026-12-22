package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.lisp.TypedLisp
import com.embabel.agent.codemode.prototype.sandbox.api.SandboxJson
import com.embabel.agent.codemode.prototype.sandbox.worker.GraalProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.spi.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import kotlin.time.measureTimedValue

/** Fixed drafts isolate checking and execution from model latency. Sample zero is first use per route in one JVM. */
class LanguagePerformanceTest {
    private class Route(
        val name: String,
        val server: LanguageServer,
        val sandbox: ServiceSandbox,
        val language: ServiceLanguage,
        val valid: String,
        val invalid: String,
    )

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_TIMING_OUTPUT", matches = ".+")
    fun timeOneRead() {
        val routes = listOf(
            Route("JAVASCRIPT", javaScriptServer, ServiceSandbox(GraalProvider()), JavaScript,
                """function main(input) { return checkedStock.available("TEA"); }""",
                """function main(input) { return checkedStock.available("TEA");"""),
            Route("TYPESCRIPT", TypeScriptServer, ServiceSandbox(GraalProvider()), JavaScript,
                """return checkedStock.available("TEA");""",
                "return checkedStock.available(3);"),
            Route("LISP", LispServer, ServiceSandbox(TypedLisp), TypedLisp,
                """(let<- [n (checkedStock/available checkedStock "TEA")] n)""",
                "(let<- [n (checkedStock/available checkedStock 3)] n)"),
        )
        val output = Path.of(System.getenv("CODE_MODE_TIMING_OUTPUT"))
        output.parent?.let { Files.createDirectories(it) }
        Files.newBufferedWriter(output, CREATE_NEW, WRITE).use { writer ->
            // Rotate order so each route occupies each position twice after the first round.
            for (sample in 0..6) for (index in routes.indices) {
                val route = routes[(index + sample) % routes.size]
                writer.appendLine(SandboxJson.mapper.writeValueAsString(measure(route, sample)))
                writer.flush()
            }
        }
    }

    private fun measure(route: Route, sample: Int): Map<String, Any> {
        val stock = CheckedStock()
        val env = ServiceEnvironment(ServiceCatalog.of(stock), Unit::class.java, Int::class.java)
            .withLanguage(route.language)
        val services = env.languageServices(route.server)
        val (valid, prepareTime) = measureTimedValue { services.prepare(route.valid) }
        val ready = assertInstanceOf(Preparation.Ready::class.java, valid)
        val (invalid, invalidTime) = measureTimedValue { services.prepare(route.invalid) }
        assertInstanceOf(Preparation.Invalid::class.java, invalid)
        assertEquals(0, stock.reads)

        // Run exactly the checked output. Sandbox.run includes linking and worker startup where applicable.
        val program = env.program(ready.source)
        val (result, executionTime) = measureTimedValue { route.sandbox.run(env, program, Unit) }
        assertEquals(Status.ACCEPTED, result.status)
        assertEquals(42, checkNotNull(result.value))
        assertEquals(1, stock.reads)
        return mapOf(
            "route" to route.name, "sample" to sample,
            "prepareNs" to prepareTime.inWholeNanoseconds,
            "invalidNs" to invalidTime.inWholeNanoseconds,
            "executionNs" to executionTime.inWholeNanoseconds,
            "reads" to stock.reads,
        )
    }
}
