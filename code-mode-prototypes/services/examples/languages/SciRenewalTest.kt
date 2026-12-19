package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.codemode.prototype.services.api.ServiceFunction
import com.embabel.agent.codemode.prototype.services.remote.RemoteWorker
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

internal object SciRenewals : RenewalLanguage() {
    override val id = "renewal-sci/1"

    override fun instructions(functions: List<ServiceFunction>, input: String, result: String) = """
        Write a single Clojure expression in SCI that returns a sequential collection of customer ID strings.
        Three synchronous callbacks: (renewing) returns customer IDs in report order, (completed id) returns
        the completed order count and (eligible n) is a predicate for the count.
        Use only those callbacks and pure clojure.core collection, sequence, arithmetic and local binding operations.
        Use let and fn as needed. No imports, def, IO, Java interop, libraries or external state.
        Respect call limits. Compute from the data returned at runtime. Handle ties and empty input.
        Return only source, without Markdown, comments or any explanatory text.
        The worker wraps your returned sequence as customerIds in the declared report.
        The qualified names below describe the host operations. Only use the short names above in the expression.
    """.trimIndent()
}

@EnabledIfEnvironmentVariable(named = "CODE_MODE_RENEWAL_AUTHOR", matches = ".+")
@EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
@EnabledIfEnvironmentVariable(named = "CODE_MODE_SCI_WORKER", matches = ".+")
internal class SciRenewalTest : RenewalComparison(
    SciRenewals, "clj",
    RemoteWorker(SciRenewals.id, System.getenv("CODE_MODE_SCI_WORKER"), listOf(
        "/worker/bb", "--file", "/worker/worker.clj",
    ), "SCI via Babashka "),
)

@EnabledIfEnvironmentVariable(named = "CODE_MODE_RENEWAL_REPLAY", matches = "true")
@EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
@EnabledIfEnvironmentVariable(named = "CODE_MODE_SCI_WORKER", matches = ".+")
internal class SciMedianReplayTest : MedianReplay(
    SciRenewals, "clj", "clj",
    RemoteWorker(SciRenewals.id, System.getenv("CODE_MODE_SCI_WORKER"), listOf(
        "/worker/bb", "--file", "/worker/worker.clj",
    ), "SCI via Babashka "),
)
