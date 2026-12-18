package com.embabel.agent.codemode.prototype.f.api

import com.embabel.agent.codemode.prototype.f.spi.ValueEvaluator
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonMapperBuilder
import java.util.function.BiFunction

/**
 * Opt in to a particular data-only language and input/output contract. The evaluator is trusted
 * infrastructure. This surface cannot satisfy a worker contract, receive services or send replies.
 * The application supplies pre-projected JSON and assesses each candidate against that input.
 */
class ValueSandbox<O : Any> @JvmOverloads constructor(
    private val evaluator: ValueEvaluator,
    languageVersion: String,
    internal val instructions: String,
    private val assess: BiFunction<JsonNode, JsonNode, Assessment<O>>,
    private val policy: SandboxPolicy = SandboxPolicy(maxSourceBytes = 4096, maxValueBytes = 8192, maxCalls = 0),
) {
    init {
        require(languageVersion.isNotBlank() && instructions.isNotBlank() && policy.maxCalls == 0)
    }

    // A custom admission predicate must not accidentally raise the data-only ceilings.
    private val limits = SandboxPolicy(
        maxSourceBytes = minOf(policy.maxSourceBytes, 4096),
        maxValueBytes = minOf(policy.maxValueBytes, 8192),
        maxCalls = 0,
    )
    private val binding = digest(listOf("values/1", languageVersion, instructions))
    private val json = jacksonMapperBuilder()
        .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY, DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build()

    internal fun canAuthor() = policy.allows(Boundary.AUTHOR)

    fun program(source: String): Program {
        require(source.isNotBlank() && limits.fits(source) && Charsets.UTF_8.newEncoder().canEncode(source))
        return Program.valueOnly(binding, source)
    }

    fun run(program: Program, inputJson: String): Outcome<O> {
        fun stop(status: Status, reason: String) = Outcome<O>(status, program, null, listOf(reason), emptyList())
        if (program.fingerprint != binding || !limits.fits(program.source) || !policy.allows(Boundary.START)) {
            return stop(Status.REFUSED, "Invalid program or execution refused")
        }
        val input = parse(inputJson) ?: return stop(Status.REFUSED, "Invalid input")
        if (!policy.allows(Boundary.START)) return stop(Status.REFUSED, "Execution refused")
        val raw = try {
            evaluator.evaluate(program.source, inputJson)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return stop(Status.CANCELLED, "Evaluation interrupted")
        } catch (_: Exception) {
            return stop(Status.FAILED, "Evaluation failed")
        }
        val candidate = parse(raw) ?: return stop(Status.REJECTED, "Invalid result")
        val result = try {
            assess.apply(input, candidate)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return stop(Status.CANCELLED, "Assessment interrupted")
        } catch (_: Exception) {
            return stop(Status.FAILED, "Assessment failed")
        }
        if (!policy.allows(Boundary.ACCEPT)) return stop(Status.REJECTED, "Result release refused")
        return when (result) {
            is Assessment.Rejected -> stop(Status.REJECTED, result.reason)
            is Assessment.Supported -> Outcome(
                if (result.gaps.isEmpty()) Status.ACCEPTED else Status.PARTIAL,
                program, result.value, result.gaps, emptyList(),
            )
        }
    }

    private fun parse(text: String): JsonNode? {
        if (!limits.fitsValue(text) || !Charsets.UTF_8.newEncoder().canEncode(text)) return null
        return try {
            json.readTree(text)?.takeUnless { it.isMissingNode }
        } catch (_: tools.jackson.core.JacksonException) {
            null
        }
    }
}
