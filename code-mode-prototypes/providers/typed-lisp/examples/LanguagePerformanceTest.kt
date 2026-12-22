package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.lisp.TypedLisp
import com.embabel.agent.codemode.prototype.sandbox.api.SandboxJson
import com.embabel.agent.codemode.prototype.sandbox.worker.GraalProvider
import com.embabel.agent.codemode.prototype.services.api.*
import com.embabel.agent.codemode.prototype.services.spi.ServiceLanguage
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
        val language: ServiceLanguage,
        val sandbox: ServiceSandbox,
        val expected: SourceCheck,
        val valid: String,
        val invalid: String,
    )

    @Test
    @EnabledIfEnvironmentVariable(named = "CODE_MODE_TIMING_OUTPUT", matches = ".+")
    fun timeOneRead() {
        val routes = listOf(
            Route("JAVASCRIPT", ParsedJavaScript, ServiceSandbox(GraalProvider()), SourceCheck.CallsChecked,
                """function main(input) { return checkedStock.available("TEA"); }""",
                """function main(input) { return checkedStock.available(3); }"""),
            Route("LISP", LispLanguage, ServiceSandbox(TypedLisp), SourceCheck.TypeChecked,
                """(let<- [n (checkedStock/available checkedStock "TEA")] n)""",
                "(let<- [n (checkedStock/available checkedStock 3)] n)"),
        )
        val output = Path.of(System.getenv("CODE_MODE_TIMING_OUTPUT"))
        output.parent?.let { Files.createDirectories(it) }
        Files.newBufferedWriter(output, CREATE_NEW, WRITE).use { writer ->
            // Each route runs first three times after the initial pair.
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
        val services = env.languageServices
        val (valid, checkTime) = measureTimedValue { services.check(route.valid) }
        assertEquals(route.expected, valid)
        val (invalid, invalidTime) = measureTimedValue { services.check(route.invalid) }
        assertInstanceOf(SourceCheck.Rejected::class.java, invalid)
        assertEquals(0, stock.reads)

        // Execute exactly the checked source. Include linking and worker startup where applicable.
        val program = env.program(route.valid)
        val (result, executionTime) = measureTimedValue { route.sandbox.run(env, program, Unit) }
        assertEquals(Status.ACCEPTED, result.status)
        assertEquals(42, checkNotNull(result.value))
        assertEquals(1, stock.reads)
        return mapOf(
            "route" to route.name, "sample" to sample,
            "checkNs" to checkTime.inWholeNanoseconds,
            "invalidNs" to invalidTime.inWholeNanoseconds,
            "executionNs" to executionTime.inWholeNanoseconds,
            "reads" to stock.reads,
        )
    }
}
