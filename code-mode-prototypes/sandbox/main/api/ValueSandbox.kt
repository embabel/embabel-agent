package com.embabel.agent.codemode.prototype.sandbox.api

import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.spi.ValueEvaluator
import tools.jackson.databind.JsonNode
import java.util.function.BiFunction
import java.util.function.Predicate

private const val MAX_SOURCE_BYTES = 4096
private const val MAX_VALUE_BYTES = 8192
private val defaultPolicy = SandboxPolicy(MAX_SOURCE_BYTES, MAX_VALUE_BYTES, 0)

/**
 * Optional, versioned admission check for already projected JSON. Check the exact allowed shape
 * and ranges. The predicate gets a private copy on each run and must be safe to repeat. It cannot
 * redact data. Only the original JSON is sent to the engine. Change version when the shape changes.
 */
class ValueProjection(val version: String, private val accepts: Predicate<JsonNode>) {
    init {
        require(version.isNotBlank() && Charsets.UTF_8.newEncoder().canEncode(version))
    }

    internal fun admits(input: JsonNode) = accepts.test(input.deepCopy())
}

/**
 * Opt in to a particular data-only language and input/output contract. The evaluator is trusted
 * infrastructure. This surface cannot satisfy a worker contract, receive services or send replies.
 * The application supplies pre-projected JSON and assesses each candidate against that input.
 * The host preserves decimal precision and scale, up to an absolute scale of 8192. An engine
 * with narrower numeric semantics needs a corresponding input check and independent assessment.
 */
class ValueSandbox<O : Any> @JvmOverloads constructor(
    private val evaluator: ValueEvaluator,
    languageVersion: String,
    internal val instructions: String,
    private val projection: ValueProjection?,
    private val assess: BiFunction<JsonNode, JsonNode, Assessment<O>>,
    private val policy: SandboxPolicy = defaultPolicy,
) {
    @JvmOverloads constructor(
        evaluator: ValueEvaluator,
        languageVersion: String,
        instructions: String,
        assess: BiFunction<JsonNode, JsonNode, Assessment<O>>,
        policy: SandboxPolicy = defaultPolicy,
    ) : this(evaluator, languageVersion, instructions, null, assess, policy)

    init {
        require(languageVersion.isNotBlank() && instructions.isNotBlank() && policy.maxCalls == 0)
        val encoder = Charsets.UTF_8.newEncoder()
        require(encoder.canEncode(languageVersion) && encoder.canEncode(instructions))
    }

    // A custom admission predicate must not accidentally raise the data-only ceilings.
    private val limits = SandboxPolicy(
        maxSourceBytes = minOf(policy.maxSourceBytes, MAX_SOURCE_BYTES),
        maxValueBytes = minOf(policy.maxValueBytes, MAX_VALUE_BYTES),
        maxCalls = 0,
    )
    private val binding = digest(
        if (projection == null) listOf("values/1", languageVersion, instructions)
        else listOf("values/2", languageVersion, instructions, projection.version)
    )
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
        try {
            if (projection != null && !projection.admits(input)) {
                return stop(Status.REFUSED, "Projection refused")
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return stop(Status.CANCELLED, "Projection interrupted")
        } catch (_: Exception) {
            return stop(Status.REFUSED, "Projection refused")
        }
        if (!policy.allows(Boundary.START)) return stop(Status.REFUSED, "Execution refused")
        val raw = try {
            checkNotNull(evaluator.evaluate(program.source, inputJson))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return stop(Status.CANCELLED, "Evaluation interrupted")
        } catch (_: Exception) {
            return stop(Status.FAILED, "Evaluation failed")
        }
        val candidate = parse(raw) ?: return stop(Status.REJECTED, "Invalid result")
        val outcome = try {
            when (val result = checkNotNull(assess.apply(input, candidate))) {
                is Assessment.Rejected -> stop(Status.REJECTED, result.reason)
                is Assessment.Supported -> {
                    // A Java assessment can return null or a mutable collection despite Kotlin types.
                    val gaps = java.util.List.copyOf(result.gaps)
                    Outcome(
                        if (gaps.isEmpty()) Status.ACCEPTED else Status.PARTIAL,
                        program, checkNotNull(result.value), gaps, emptyList(),
                    )
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return stop(Status.CANCELLED, "Assessment interrupted")
        } catch (_: Exception) {
            return stop(Status.FAILED, "Assessment failed")
        }
        if (!policy.allows(Boundary.ACCEPT)) return stop(Status.REJECTED, "Result release refused")
        return outcome
    }

    private fun parse(text: String): JsonNode? =
        if (limits.fitsValue(text)) SandboxJson.parse(text) else null
}
