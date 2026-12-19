package com.embabel.agent.codemode.prototype.sandbox.api

import java.util.function.Predicate

/** Each decision belongs to the embedding host. Identity and grants never enter the worker. */
enum class Boundary { AUTHOR, START, CALL, RELEASE, ACCEPT }

/**
 * Limits apply to one attempt, per UTF-8 message and across all operations. A provider can
 * impose stricter limits. Capture trusted identity in the policy or use caller dispatch
 * for thread-bound checks. The predicate must be safe to repeat and must not perform effects.
 */
class SandboxPolicy @JvmOverloads constructor(
    val maxSourceBytes: Int = 256 * 1024,
    val maxValueBytes: Int = 256 * 1024,
    val maxCalls: Int = 64,
    private val check: Predicate<Boundary> = Predicate { true },
) {
    init {
        require(maxSourceBytes > 0 && maxValueBytes > 0 && maxCalls >= 0)
    }

    internal fun allows(boundary: Boundary): Boolean = try {
        !Thread.currentThread().isInterrupted && check.test(boundary)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    } catch (_: Exception) {
        false
    }

    internal fun fits(source: String) = source.fitsUtf8(maxSourceBytes)
    internal fun fitsValue(value: String) = value.fitsUtf8(maxValueBytes)

    private fun String.fitsUtf8(limit: Int) = length <= limit && toByteArray().size <= limit
}
