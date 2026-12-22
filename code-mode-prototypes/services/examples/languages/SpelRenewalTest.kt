package com.embabel.agent.codemode.prototype.services.languages

import com.embabel.agent.codemode.prototype.services.api.ServiceFunction
import com.embabel.agent.codemode.prototype.services.api.ServiceSchema
import com.embabel.agent.codemode.prototype.services.remote.RemoteWorker
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

internal abstract class SpelLanguage(private val locals: Boolean) : RenewalLanguage() {
    final override fun callForm(function: ServiceFunction) =
        "#" + function.name + function.parameters.joinToString(", ", "(", ")") { it.name }

    final override fun instructions(schema: ServiceSchema) = buildString {
        appendLine("Write a single Spring Expression Language (SpEL 7) expression returning a list of customer ID strings.")
        appendLine("Use only these synchronous callbacks: ${schema.functions.joinToString { callForm(it) }}.")
        appendLine("Local functions: #sort(list) returns an ascending numeric copy, #size(list) its size, #floor(number) an integer.")
        if (locals) {
            appendLine("#bind('name', value) binds a non-null value once to #name for this evaluation and returns it.")
            appendLine("Use at most 16 local names, letters only. Sequence with {#bind('x', 1), #x + 1}[1].")
            appendLine("Use locals to reuse intermediate data. A nested projection or selection changes #this.")
        }
        appendLine("SimpleEvaluationContext: no assignments, method calls, types, constructors, lambdas or bean references.")
        appendLine("Use SpEL selection .?[...] and projection .![...], #this, inline lists {...}, indexing and ternaries.")
        appendLine("Respect call limits. Compute from the data returned at runtime. Handle ties and empty input.")
        appendLine("Return only source, without Markdown, comments or any explanatory text.")
        appendLine("The worker wraps your returned sequence as customerIds in the declared report.")
        append("The qualified names below describe the host operations. Only use the short names above in the expression.")
    }
}

internal object SpelRenewals : SpelLanguage(locals = false) {
    override val id = "renewal-spel/1"
}

internal object SpelLocalsRenewals : SpelLanguage(locals = true) {
    override val id = "renewal-spel-locals/1"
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
