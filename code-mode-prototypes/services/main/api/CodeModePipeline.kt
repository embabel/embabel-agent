package com.embabel.agent.codemode.prototype.services.api

import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.Status
import java.util.function.Consumer
import java.util.function.Predicate
import java.util.function.UnaryOperator

/** One invocation, with no prompt, program, credentials, service arguments or result values. */
data class CodeModeReport(
    val language: String,
    val drafts: Int,
    val calls: Int,
    val elapsedNanos: Long,
    val status: Status?,
    val writeMayHaveRun: Boolean?,
)

/**
 * Immutable host configuration. Transform the request before prompting, validate each draft,
 * and apply typed release rules before acceptance. Use static, disclosure-safe messages.
 */
class CodeModePipeline private constructor(private val steps: Steps) {
    constructor() : this(Steps())

    private data class Rule<T>(val message: String, val accepts: Predicate<T>) {
        init { require(message.isNotBlank() && message.length <= 480) }
    }

    private data class Steps(
        val inputs: List<UnaryOperator<String>> = emptyList(),
        val tasks: List<Rule<String>> = emptyList(),
        val drafts: List<Rule<String>> = emptyList(),
        val diagnostics: List<UnaryOperator<String>> = emptyList(),
        val sanitizers: Map<Class<*>, List<UnaryOperator<Any>>> = emptyMap(),
        val validators: Map<Class<*>, List<Rule<Any>>> = emptyMap(),
        val observers: List<Consumer<CodeModeReport>> = emptyList(),
    )

    fun preprocess(transform: UnaryOperator<String>) =
        CodeModePipeline(steps.copy(inputs = steps.inputs + transform))

    fun requireTask(message: String, accepts: Predicate<String>) =
        CodeModePipeline(steps.copy(tasks = steps.tasks + Rule(message, accepts)))

    /** The message can be disclosed to the model on a correction turn. */
    fun requireDraft(message: String, accepts: Predicate<String>) =
        CodeModePipeline(steps.copy(drafts = steps.drafts + Rule(message, accepts)))

    /** Rewrite feedback for a failed draft without changing its verdict or source location. */
    fun mapDiagnostic(transform: UnaryOperator<String>) =
        CodeModePipeline(steps.copy(diagnostics = steps.diagnostics + transform))

    inline fun <reified T : Any> sanitize(transform: UnaryOperator<T>) = sanitize(T::class.java, transform)

    /** Read results only. A sanitizer must never change what a write assessment attested to. */
    fun <T : Any> sanitize(type: Class<T>, transform: UnaryOperator<T>): CodeModePipeline {
        val key = type.kotlin.javaObjectType
        val operation = UnaryOperator<Any> { transform.apply(key.cast(it)) }
        val all = steps.sanitizers
        return CodeModePipeline(steps.copy(sanitizers = all + (key to (all[key].orEmpty() + operation))))
    }

    inline fun <reified T : Any> validate(message: String, accepts: Predicate<T>) =
        validate(T::class.java, message, accepts)

    fun <T : Any> validate(type: Class<T>, message: String, accepts: Predicate<T>): CodeModePipeline {
        val key = type.kotlin.javaObjectType
        val rule = Rule<Any>(message) { accepts.test(key.cast(it)) }
        val all = steps.validators
        return CodeModePipeline(steps.copy(validators = all + (key to (all[key].orEmpty() + rule))))
    }

    fun observe(listener: Consumer<CodeModeReport>) =
        CodeModePipeline(steps.copy(observers = steps.observers + listener))

    internal fun task(raw: String): String {
        val task = steps.inputs.fold(raw) { value, transform -> transform.apply(value) }
        steps.tasks.forEach { require(it.accepts.test(task)) { it.message } }
        return task
    }

    internal val checksDraft get() = steps.drafts.isNotEmpty()

    internal fun draft(source: String): SourceCheck.Rejected? =
        steps.drafts.firstOrNull { !it.accepts.test(source) }?.let { SourceCheck.Rejected(it.message) }

    internal fun feedback(problem: SourceCheck.Rejected): SourceCheck.Rejected {
        val message = steps.diagnostics.fold(problem.message) { text, transform -> transform.apply(text) }
        return problem.copy(message = message.ifBlank { "Invalid draft" }.take(480))
    }

    internal fun sanitizes(type: Class<*>) = steps.sanitizers.containsKey(type.kotlin.javaObjectType)

    internal fun <O : Any> release(
        type: Class<O>, assessed: Assessment<O>, snapshot: (O) -> (() -> O)?,
    ): Assessment<O> {
        if (assessed !is Assessment.Supported) return assessed
        val key = type.kotlin.javaObjectType
        val transforms = steps.sanitizers[key].orEmpty()
        val validators = steps.validators[key].orEmpty()
        if (transforms.isEmpty() && validators.isEmpty()) return assessed
        val result = transforms.fold(assessed.value) { value, transform -> key.cast(transform.apply(value)) }
        val copy = snapshot(result) ?: return Assessment.Rejected("Invalid response after pipeline")
        for (rule in validators) {
            if (!rule.accepts.test(copy())) return Assessment.Rejected(rule.message)
        }
        return Assessment.Supported(copy(), assessed.gaps)
    }

    internal fun report(event: CodeModeReport) {
        for (observer in steps.observers) {
            try {
                observer.accept(event)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: Exception) {
                // A telemetry outage cannot turn a completed invocation into a retry.
            }
        }
    }
}
