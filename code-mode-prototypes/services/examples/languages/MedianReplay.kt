package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.services.api.ServiceCatalog
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.services.api.ServiceSandbox
import com.embabel.agent.codemode.prototype.services.live.*
import com.embabel.agent.codemode.prototype.services.remote.RemoteProvider
import com.embabel.agent.codemode.prototype.services.remote.RemoteWorker
import com.embabel.agent.codemode.prototype.services.spi.JavaScript
import com.embabel.agent.codemode.prototype.services.spi.ServiceLanguage
import com.embabel.agent.codemode.prototype.services.writes.DiscountStore
import org.aopalliance.intercept.MethodInterceptor
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.springframework.aop.framework.ProxyFactory
import java.nio.file.Files
import java.nio.file.Path

/** Deliberate replay of the published draft. No author, fresh proxy fixtures and one worker per case. */
internal abstract class MedianReplay(
    private val language: ServiceLanguage, private val series: String, private val extension: String,
    private val worker: RemoteWorker?,
) {
    @Test fun `median handles empty odd even tied and reordered counts`(@TempDir scratch: Path) {
        val path = Path.of("services", "flows", "renewals", series, "median")
        val source = Files.readString(path.resolve("program.$extension"))
        val sha = RemoteProvider.sha256(source)
        assertTrue("Draft SHA-256: $sha" in Files.readString(path.resolve("trace.txt")))
        val provider = RemoteProvider(worker = worker)
        val sandbox = ServiceSandbox(provider)
        fun environment(rows: Map<String, Int>): ServiceEnvironment<Unit, RenewalReport> {
            val orders = OrderService()
            fun fixture(service: Any, method: String, answer: (Array<out Any?>) -> Any) =
                ProxyFactory(service).apply {
                    isProxyTargetClass = true
                    addAdvice(MethodInterceptor { call ->
                        if (call.method.name == method) answer(call.arguments) else call.proceed()
                    })
                }.proxy
            val catalog = ServiceCatalog.of(
                fixture(CustomerService(), "renewing") { rows.keys.toList() },
                fixture(orders, "completed") { rows.getValue(it.single() as String) },
                PricingService(orders, DiscountStore(scratch)),
            )
            return ServiceEnvironment(catalog, Unit::class.java, RenewalReport::class.java).withLanguage(language)
        }

        val draft = environment(emptyMap()).program(source)
        val cases = listOf(
            emptyList(), listOf(7), listOf(4, 1, 6), listOf(7, 2, 5, 9),
            listOf(7, 2, 7, 9), listOf(0, 4, 8, 1, 3, 3), listOf(6, 6, 6, 6),
        )
        val results = mutableListOf("Retained source SHA-256: $sha")
        for (counts in cases) {
            val rows = counts.mapIndexed { index, count -> "R$index" to count }.toMap()
            val sorted = counts.sorted()
            val median = if (counts.isEmpty()) 0.0
                else (sorted[(counts.size - 1) / 2].toDouble() + sorted[counts.size / 2]) / 2
            val expected = rows.filterValues { it < median }.keys.toList()
            val outcome = sandbox.run(environment(rows), draft, Unit)
            val session = provider.sessions.last()
            results.add("$counts -> ${outcome.value?.customerIds}, expected $expected, ${session.worker} ${session.runtime}")
            assertEquals(Status.ACCEPTED, outcome.status, results.last())
            assertEquals(expected, outcome.value?.customerIds)
            assertEquals(counts.size, session.operations.count { it == "orderService.completed" })
            assertFalse("pricingService.eligible" in session.operations)
        }
        assertEquals(cases.size, provider.sessions.map { it.worker }.distinct().size)
        val dir = Files.createDirectories(Path.of("target", "renewals", series))
        Files.write(dir.resolve("median-replay.txt"), results)
    }
}

@EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
@EnabledIfEnvironmentVariable(named = "CODE_MODE_RENEWAL_REPLAY", matches = "true")
internal class JavaScriptMedianReplayTest : MedianReplay(JavaScript, "js", "js", null)
