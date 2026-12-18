package com.embabel.agent.codemode.prototype.f.api

import com.embabel.agent.codemode.prototype.f.spi.Attempt
import com.embabel.agent.codemode.prototype.f.spi.AttemptEnd
import com.embabel.agent.codemode.prototype.f.spi.HostPort
import com.embabel.agent.codemode.prototype.f.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.usecases.FlowLog
import tools.jackson.core.JacksonException
import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** CALLER lets a synchronous host participate in the caller's existing thread-bound scopes. */
enum class CallbackThread { PROVIDER, CALLER }

/** Runs a supplied or previously generated artifact. No model or agent platform is needed. */
class Sandbox @JvmOverloads constructor(
    private val provider: SandboxProvider,
    private val log: FlowLog? = null,
    private val callbacks: CallbackThread = CallbackThread.PROVIDER,
) {
    private val json = jacksonObjectMapper()

    internal fun <O : Any> preflight(contract: ProgramContract<*, O>): Outcome<O>? {
        if (contract.languageId != provider.profile.languageId) return refused("Provider language mismatch")
        val missing = contract.requires - provider.profile.controls
        return if (missing.isEmpty()) null else refused("Provider lacks $missing")
    }

    private fun <O : Any> refused(reason: String): Outcome<O> {
        log?.proposed("Sandbox.admit", "REFUSED: $reason")
        return Outcome(Status.REFUSED, null, null, listOf(reason), emptyList())
    }

    fun <I : Any, O : Any> run(contract: ProgramContract<I, O>, program: Program, input: I): Outcome<O> {
        preflight(contract)?.let { return it }
        if (program.fingerprint != contract.fingerprint) return refused("Program requires a different contract")
        if (program.source.isBlank()) return refused("Empty program")
        val scope = contract.bind.apply(input)
        val port = CallPort(contract.operations, scope, json, log)
        val attempt = Attempt(program.source, json.writeValueAsString(scope.input), contract.deadline, contract.languageId)
        log?.proposed("Sandbox.start", "${provider.profile.name} ${program.digest} under ${contract.version}")
        val end = try {
            when (callbacks) {
                CallbackThread.PROVIDER -> provider.start(attempt, port).use { it.await() }
                CallbackThread.CALLER -> CallerDispatch(attempt, port).run(provider)
            }
        } catch (_: IOException) {
            AttemptEnd.Lost
        }
        val receipts = port.receipts.toList()
        fun finish(status: Status, gaps: List<String>, value: O? = null): Outcome<O> {
            log?.proposed("Sandbox.finish", "$status, ${receipts.size} calls, $gaps")
            return Outcome(status, program, value, gaps, receipts)
        }
        return when (end) {
            AttemptEnd.Lost -> finish(Status.INDETERMINATE, listOf("Worker lost"))
            AttemptEnd.Cancelled -> finish(Status.CANCELLED, listOf("Cancelled"))
            AttemptEnd.TimedOut -> finish(Status.TIMED_OUT, listOf("Deadline reached"))
            is AttemptEnd.Failed -> finish(Status.FAILED, listOf(end.reason))
            is AttemptEnd.Returned -> {
                if (receipts.any { it.disposition == Disposition.DENIED }) {
                    return finish(Status.REJECTED, listOf("Unauthorized or invalid request"))
                }
                if (receipts.any { it.disposition == Disposition.FAILED }) {
                    return finish(Status.FAILED, listOf("Host operation failed"))
                }
                val raw = try {
                    json.readTree(end.json)
                } catch (_: JacksonException) {
                    return finish(Status.REJECTED, listOf("Invalid result JSON"))
                }
                when (val result = scope.judge(raw)) {
                    is Assessment.Rejected -> finish(Status.REJECTED, listOf(result.reason))
                    is Assessment.Supported -> finish(
                        if (result.gaps.isEmpty()) Status.ACCEPTED else Status.PARTIAL, result.gaps, result.value
                    )
                }
            }
        }
    }
}

/** Admission is checked again on the actual call. A caught denial still counts against the attempt. */
private class CallPort(
    operations: List<Operation>,
    private val scope: Scope<*>,
    private val json: ObjectMapper,
    private val log: FlowLog?,
) : HostPort {
    private val remaining = operations.associate { it.name to it.maxCalls }.toMutableMap()
    private val writes = operations.filter { it.isWrite }.map { it.name }.toSet()
    val receipts = CopyOnWriteArrayList<Receipt>()

    override fun call(operation: String, argumentsJson: String): String {
        val available = remaining[operation] ?: 0
        val isWrite = operation in writes
        fun answer(disposition: Disposition, payload: String): String {
            val name = if (operation in remaining) operation else "unregistered"
            receipts.add(Receipt(name, disposition, isWrite))
            log?.proposed("HostPort.call", "#${receipts.size} $name $disposition")
            return payload
        }
        fun denied() = answer(Disposition.DENIED, """{"kind":"denied"}""")
        if (available <= 0) return denied()
        remaining[operation] = available - 1
        val args = try {
            json.readTree(argumentsJson)
        } catch (_: JacksonException) {
            return denied()
        }
        if (!args.isObject) return denied()
        return try {
            val reply = if (isWrite) scope.write(operation, args) else scope.read(operation, args)
            when (reply) {
                Reply.Denied -> denied()
                Reply.Withheld -> answer(Disposition.WITHHELD, """{"kind":"withheld"}""")
                is Reply.Released -> answer(
                    Disposition.RELEASED, json.writeValueAsString(mapOf("kind" to "ok", "value" to reply.value))
                )
            }
        } catch (_: Exception) {
            answer(Disposition.FAILED, """{"kind":"failed"}""")
        }
    }
}
