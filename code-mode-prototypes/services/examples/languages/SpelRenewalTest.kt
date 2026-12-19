package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.codemode.prototype.services.api.ServiceFunction
import com.embabel.agent.codemode.prototype.services.remote.RemoteWorker
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

internal object SpelRenewals : RenewalLanguage() {
    override val id = "renewal-spel/1"

    override fun instructions(functions: List<ServiceFunction>, input: String, result: String) = """
        Write a single Spring Expression Language (SpEL 7) expression returning a list of customer ID strings.
        Three synchronous callbacks: #renewing() returns the customer ID list in report order,
        #completed(id) returns its order count and #eligible(n) tests the count for discount eligibility.
        Local pure functions: #sort(list) returns an ascending numeric copy, #size(list) returns its size,
        #floor(number) returns an integer. Use only these six functions. There are no other variables.
        SimpleEvaluationContext: no assignments, method calls, types, constructors, lambdas or bean references.
        Use SpEL selection .?[...] and projection .![...], #this, inline lists {...}, indexing and ternaries.
        Respect call limits. Compute from the data returned at runtime. Handle ties and empty input.
        Return only source, without Markdown, comments or any explanatory text.
        The worker wraps your returned sequence as customerIds in the declared report.
        The qualified names below describe the host operations. Only use the short names above in the expression.
    """.trimIndent()
}

@EnabledIfEnvironmentVariable(named = "CODE_MODE_RENEWAL_AUTHOR", matches = ".+")
@EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
@EnabledIfEnvironmentVariable(named = "CODE_MODE_SPEL_PLAIN_WORKER", matches = ".+")
internal class SpelRenewalTest : RenewalComparison(
    SpelRenewals, "spel",
    RemoteWorker(SpelRenewals.id, System.getenv("CODE_MODE_SPEL_PLAIN_WORKER"), listOf(
        "java", "-XX:ActiveProcessorCount=1", "-XX:+UseSerialGC", "-Xmx48m", "-cp", "/worker:/worker/*", "SpelWorker",
    ), "SpEL "),
)

internal object SpelLocalsRenewals : RenewalLanguage() {
    override val id = "renewal-spel-locals/1"

    override fun instructions(functions: List<ServiceFunction>, input: String, result: String) = """
        Write a single Spring Expression Language (SpEL 7) expression returning a list of customer ID strings.
        Three synchronous callbacks: #renewing() returns the customer ID list in report order,
        #completed(id) returns its order count and #eligible(n) tests the count for discount eligibility.
        Local pure functions: #sort(list) returns an ascending numeric copy, #size(list) returns its size,
        #floor(number) returns an integer. A seventh function #bind('name', value) binds a non-null value
        once to #name for the remainder of this evaluation and returns it. At most 16 local names, letters only.
        To sequence local bindings use an inline list and return the last item, e.g. {#bind('x', 1), #x + 1}[1].
        Use local bindings to reuse intermediate data. A nested projection or selection changes #this.
        SimpleEvaluationContext: no assignments, method calls, types, constructors, lambdas or bean references.
        Use SpEL selection .?[...] and projection .![...], #this, inline lists {...}, indexing and ternaries.
        Respect call limits. Compute from the data returned at runtime. Handle ties and empty input.
        Return only source, without Markdown, comments or any explanatory text.
        The worker wraps your returned sequence as customerIds in the declared report.
        The qualified names below describe the host operations. Only use the short names above in the expression.
    """.trimIndent()
}

@EnabledIfEnvironmentVariable(named = "CODE_MODE_RENEWAL_AUTHOR", matches = ".+")
@EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
@EnabledIfEnvironmentVariable(named = "CODE_MODE_SPEL_WORKER", matches = ".+")
internal class SpelLocalsRenewalTest : RenewalComparison(
    SpelLocalsRenewals, "spel",
    RemoteWorker(SpelLocalsRenewals.id, System.getenv("CODE_MODE_SPEL_WORKER"), listOf(
        "java", "-XX:ActiveProcessorCount=1", "-XX:+UseSerialGC", "-Xmx48m", "-cp", "/worker:/worker/*", "SpelWorker", "--locals",
    ), "SpEL 7.0.9 +locals"), series = "spel-locals",
)

@EnabledIfEnvironmentVariable(named = "CODE_MODE_RENEWAL_REPLAY", matches = "true")
@EnabledIfEnvironmentVariable(named = "CODE_MODE_SANDBOX_SSH", matches = ".+")
@EnabledIfEnvironmentVariable(named = "CODE_MODE_SPEL_WORKER", matches = ".+")
internal class SpelLocalsMedianReplayTest : MedianReplay(
    SpelLocalsRenewals, "spel-locals", "spel",
    RemoteWorker(SpelLocalsRenewals.id, System.getenv("CODE_MODE_SPEL_WORKER"), listOf(
        "java", "-XX:ActiveProcessorCount=1", "-XX:+UseSerialGC", "-Xmx48m", "-cp", "/worker:/worker/*", "SpelWorker", "--locals",
    ), "SpEL 7.0.9 +locals"),
)
