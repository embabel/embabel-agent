package com.embabel.agent.codemode.prototype.sandbox.live

import com.embabel.agent.api.annotation.AchievesGoal
import com.embabel.agent.api.annotation.Action
import com.embabel.agent.api.annotation.Agent
import com.embabel.agent.api.annotation.support.AgentMetadataReader
import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.sandbox.api.Program
import com.embabel.agent.codemode.prototype.sandbox.api.ValueCodeMode
import com.embabel.agent.codemode.prototype.sandbox.api.ValueSandbox
import com.embabel.agent.codemode.prototype.sandbox.spi.ValueEvaluator
import com.embabel.agent.core.ActionRetryPolicy
import com.embabel.agent.core.ProcessOptions
import com.embabel.agent.domain.io.UserInput
import com.embabel.agent.test.integration.IntegrationTestUtils
import java.nio.file.Files
import java.nio.file.Path
import com.embabel.agent.core.Agent as CoreAgent

@Agent(description = "Calculate an aggregate over order counts")
internal class MedianAgent(private val sandbox: ValueSandbox<Int>) {
    @Action(actionRetryPolicy = ActionRetryPolicy.FIRE_ONCE)
    @AchievesGoal(description = "Write one calculation")
    fun draft(request: UserInput, context: OperationContext) = ValueCodeMode(context).write(sandbox, request.content)
}

/** The launcher supplies a real engine without the framework importing any engine classes. */
object LocalMedian {
    @JvmStatic
    fun prove(evaluator: ValueEvaluator, out: Path) {
        val sandbox = ValueSandbox<Int>(
            evaluator, "js-expression/order-counts/1",
            "Return a JavaScript arrow function expression. Input is a nonempty array of nonnegative integer order counts. Return an integer.",
            { input, candidate ->
                val counts = List(input.size()) { input[it].intValue() }.sorted()
                val n = counts.size
                val sum = counts[(n - 1) / 2].toLong() + counts[n / 2]
                val expected = counts.count { 2L * it < sum }
                if (candidate.isInt && candidate.intValue() == expected) Assessment.Supported(expected)
                else Assessment.Rejected("Count differs from host computation")
            },
        )
        val task = "Count how many customers have strictly fewer orders than the median. For even sizes average the middle pair."
        val scratch = Files.createTempDirectory("median-author-")
        try {
            val author = LiveAuthor(Path.of(requireNotNull(System.getenv("CODE_MODE_AUTHOR"))), scratch, out)
            val agent = AgentMetadataReader().createAgentMetadata(MedianAgent(sandbox)) as CoreAgent
            val process = IntegrationTestUtils.dummyAgentPlatform(author)
                .createAgentProcess(agent, ProcessOptions.DEFAULT, mapOf("request" to UserInput(task)))
            val program = process.run().resultOfType(Program::class.java)
            check(author.requests == 1 && process.history.size == 1 && author.source == program.source)
            val evidence = listOf("[11,2,6,6,1]", "[10,3,8,1]", "[8,8,8]", "[4]").map { counts ->
                check(counts !in Files.readString(out.resolve("prompt.txt")))
                val outcome = sandbox.run(program, counts)
                check(outcome.status == Status.ACCEPTED && outcome.receipts.isEmpty() && !outcome.writeMayHaveRun)
                "${program.digest} $counts ${outcome.status} ${outcome.value}"
            }
            Files.write(out.resolve("results.txt"), evidence)
            evidence.forEach(::println)
        } finally {
            scratch.toFile().deleteRecursively()
        }
    }
}
