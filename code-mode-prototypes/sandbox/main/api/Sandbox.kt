package com.embabel.agent.codemode.prototype.sandbox.api

import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.DenialPhase
import com.embabel.agent.api.codemode.Disposition
import com.embabel.agent.api.codemode.Receipt
import com.embabel.agent.api.codemode.Status
import com.embabel.agent.codemode.prototype.sandbox.spi.Attempt
import com.embabel.agent.codemode.prototype.sandbox.spi.AttemptEnd
import com.embabel.agent.codemode.prototype.sandbox.spi.HostPort
import com.embabel.agent.codemode.prototype.sandbox.spi.SandboxProvider
import com.embabel.agent.codemode.prototype.usecases.FlowLog
import tools.jackson.databind.JsonNode

/** Service binding can run additional grant checks. Defer the dispatch decision until they finish. */
internal interface GuardedDispatch {
    fun dispatch(operation: String, args: JsonNode, isWrite: Boolean, enter: () -> Boolean): Reply
}

/** CALLER lets a synchronous host participate in the caller's existing thread-bound scopes. */
enum class CallbackThread { PROVIDER, CALLER }

/** Runs a supplied or previously generated artifact. No model or agent platform is needed. */
class Sandbox @JvmOverloads constructor(
    private val provider: SandboxProvider,
    private val log: FlowLog? = null,
    private val callbacks: CallbackThread = CallbackThread.PROVIDER,
    private val policy: SandboxPolicy = SandboxPolicy(),
) {
    internal fun <O : Any> preflight(contract: ProgramContract<*, O>): Outcome<O>? =
        compatible(contract) ?: if (policy.allows(Boundary.AUTHOR)) null else refused("Authoring refused")

    private fun <O : Any> compatible(contract: ProgramContract<*, O>): Outcome<O>? {
        val profile = provider.profile
        if (contract.languageId != profile.languageId) return refused("Provider language mismatch")
        val missing = contract.requires - profile.controls
        return if (missing.isEmpty()) null else refused("Provider lacks $missing")
    }

    private fun <O : Any> refused(reason: String): Outcome<O> {
        log?.proposed("Sandbox.admit", "REFUSED: $reason")
        return Outcome(Status.REFUSED, null, null, listOf(reason), emptyList())
    }

    fun <I : Any, O : Any> run(contract: ProgramContract<I, O>, program: Program, input: I): Outcome<O> =
        runLinked(contract, program, input) { it }

    internal fun <I : Any, O : Any> runLinked(
        contract: ProgramContract<I, O>, program: Program, input: I, link: (String) -> String,
    ): Outcome<O> {
        compatible(contract)?.let { return it }
        if (program.fingerprint != contract.fingerprint) return refused("Program requires a different contract")
        if (program.source.isBlank() || !policy.fits(program.source)) return refused("Invalid program size")
        if (!policy.allows(Boundary.START)) return refused("Execution refused")
        val scope = try {
            contract.bind.apply(input)
        } catch (_: IllegalArgumentException) {
            return refused("Input does not match the contract")
        }
        val projected = SandboxJson.mapper.writeValueAsString(scope.input)
        if (!policy.fitsValue(projected)) return refused("Input exceeds limit")
        val source = link(program.source)
        if (source.isBlank() || !policy.fits(source)) return refused("Invalid linked program size")
        if (!policy.allows(Boundary.START)) return refused("Execution refused")
        val attempt = Attempt(source, projected, contract.deadline, contract.languageId)
        log?.proposed("Sandbox.start", "${provider.profile.name} ${program.digest} under ${contract.version}")
        val port = CallPort(contract.operations, scope, policy, log, callbacks,
            System.nanoTime() + contract.deadline.toNanos())
        val end = try {
            CallerDispatch(attempt, port).run(provider, callbacks, port::close)
        } catch (failure: java.util.concurrent.CompletionException) {
            (failure.cause as? Error)?.let { throw it }
            // Transport exceptions can occur after a write. Keep the receipts and withhold the result.
            AttemptEnd.Lost
        } finally {
            port.close()
        }
        val receipts = port.receipts
        fun finish(status: Status, gaps: List<String>, value: O? = null): Outcome<O> {
            log?.proposed("Sandbox.finish", "$status, ${receipts.size} calls, $gaps")
            return Outcome(status, program, value, gaps, receipts)
        }
        // Catching a bridge error in the guest cannot change the host's authorization decision.
        // Transport uncertainty and deadlines take priority without erasing the receipt.
        if (end is AttemptEnd.Returned || end is AttemptEnd.Failed) {
            if (port.expired()) return finish(Status.TIMED_OUT, listOf("Deadline reached"))
            if (receipts.any { it.disposition == Disposition.IN_FLIGHT }) {
                return finish(Status.INDETERMINATE, listOf("Host call still pending"))
            }
            if (receipts.any { it.denialPhase != null }) {
                return finish(Status.AUTHORIZATION_DENIED, listOf("Authorization denied"))
            }
        }
        return when (end) {
            AttemptEnd.Lost -> finish(Status.INDETERMINATE, listOf("Worker lost"))
            AttemptEnd.Cancelled -> finish(Status.CANCELLED, listOf("Cancelled"))
            AttemptEnd.TimedOut -> finish(Status.TIMED_OUT, listOf("Deadline reached"))
            is AttemptEnd.Failed -> finish(Status.FAILED, listOf("Worker failed"))
            is AttemptEnd.Returned -> {
                if (port.invalid || receipts.any { it.disposition == Disposition.DENIED }) {
                    return finish(Status.REJECTED, listOf("Unauthorized or invalid request"))
                }
                if (receipts.any { it.disposition == Disposition.FAILED }) {
                    return finish(Status.FAILED, listOf("Host operation failed"))
                }
                if (!policy.fitsValue(end.json)) return finish(Status.REJECTED, listOf("Result exceeds limit"))
                val raw = SandboxJson.parse(end.json) ?: return finish(Status.REJECTED, listOf("Invalid result JSON"))
                val result = try {
                    checkNotNull(scope.judge(raw))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return finish(Status.CANCELLED, listOf("Assessment interrupted"))
                } catch (_: Exception) {
                    return finish(Status.FAILED, listOf("Assessment failed"))
                }
                when (result) {
                    is Assessment.Rejected -> finish(Status.REJECTED, listOf(result.reason))
                    is Assessment.Supported -> when {
                        !policy.allows(Boundary.ACCEPT) -> finish(Status.REJECTED, listOf("Result release refused"))
                        port.expired() -> finish(Status.TIMED_OUT, listOf("Deadline reached"))
                        else -> finish(if (result.gaps.isEmpty()) Status.ACCEPTED else Status.PARTIAL, result.gaps, result.value)
                    }
                }
            }
        }
    }
}

/** Keep the monitor off application code. A provider can finish while a callback is still running. */
private class CallPort(
    operations: List<Operation>,
    private val scope: Scope<*>,
    private val policy: SandboxPolicy,
    private val log: FlowLog?,
    private val callbacks: CallbackThread,
    private val deadline: Long,
) : HostPort {
    private val remaining = operations.associate { it.name to it.maxCalls }.toMutableMap()
    private val writes = operations.filter { it.isWrite }.map { it.name }.toSet()
    private val history = mutableListOf<Receipt>()
    private var closed = false
    private enum class Phase { READY, CHECKING, DISPATCHED }
    private var phase = Phase.READY
    var invalid = false
        private set
    val receipts: List<Receipt> get() = synchronized(this) { history.toList() }

    fun expired() = deadline - System.nanoTime() <= 0

    @Synchronized fun close() {
        closed = true
        // A grant check can outlive the worker. Fence it before it reaches application code.
        if (phase == Phase.CHECKING) {
            history[history.lastIndex] = history.last().copy(disposition = Disposition.DENIED, writeMayHaveRun = false)
            phase = Phase.READY
        }
    }

    override fun call(operation: String, argumentsJson: String): String {
        val isWrite = operation in writes
        val allowed = synchronized(this) {
            if (closed) return DENIED
            if (invalid || phase != Phase.READY || expired() || history.size >= policy.maxCalls) {
                invalid = true
                return DENIED
            }
            phase = Phase.CHECKING
            val available = remaining[operation] ?: 0
            val name = if (operation in remaining) operation else "unregistered"
            history.add(Receipt(name, Disposition.IN_FLIGHT, isWrite))
            if (available > 0) remaining[operation] = available - 1
            available > 0
        }

        fun answer(
            disposition: Disposition, payload: String, dispatched: Boolean = true, denialPhase: DenialPhase? = null,
        ): String = synchronized(this) {
            // Only a caller-thread method must finish before the outcome is observed. Freeze
            // provider-thread evidence at disconnect, even if cleanup waits for that method.
            if (closed && (callbacks == CallbackThread.PROVIDER || phase != Phase.DISPATCHED)) return DENIED
            val withheld = closed || expired() || invalid
            val recorded = if (withheld && disposition == Disposition.RELEASED) Disposition.WITHHELD else disposition
            val receipt = history.last().copy(
                disposition = recorded, writeMayHaveRun = isWrite && dispatched && phase == Phase.DISPATCHED,
                denialPhase = denialPhase,
            )
            history[history.lastIndex] = receipt
            phase = Phase.READY
            if (recorded == Disposition.DENIED || recorded == Disposition.FAILED) closed = true
            log?.proposed("HostPort.call", "#${history.size} ${receipt.operation} $recorded")
            if (withheld) DENIED else payload
        }
        fun denied(dispatched: Boolean = false) = answer(Disposition.DENIED, DENIED, dispatched)
        fun failed() = if (synchronized(this) { phase == Phase.DISPATCHED }) answer(Disposition.FAILED, FAILED) else denied()
        if (!allowed || !policy.fitsValue(argumentsJson)) return denied()
        val args = SandboxJson.parse(argumentsJson) ?: return denied()
        if (!args.isObject || !policy.allows(Boundary.CALL)) return denied()

        fun enter(): Boolean = synchronized(this) {
            if (closed || invalid || expired() || phase != Phase.CHECKING) return false
            phase = Phase.DISPATCHED
            true
        }
        return try {
            val reply = when {
                scope is GuardedDispatch -> scope.dispatch(operation, args, isWrite, ::enter)
                !enter() -> return denied()
                isWrite -> scope.write(operation, args)
                else -> scope.read(operation, args)
            }
            when (reply) {
                Reply.NotDispatched -> denied()
                Reply.Denied -> denied(dispatched = true)
                is Reply.AuthorizationDenied -> answer(Disposition.DENIED, DENIED,
                    dispatched = reply.phase != DenialPhase.BEFORE_INVOCATION, denialPhase = reply.phase)
                Reply.Withheld -> answer(Disposition.WITHHELD, """{"kind":"withheld"}""")
                is Reply.Released -> {
                    val payload = SandboxJson.mapper.writeValueAsString(mapOf("kind" to "ok", "value" to reply.value))
                    if (!policy.fitsValue(payload) || !policy.allows(Boundary.RELEASE)) denied(dispatched = true)
                    else answer(Disposition.RELEASED, payload)
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            failed()
        } catch (_: Exception) {
            failed()
        }
    }

    private companion object {
        const val DENIED = """{"kind":"denied"}"""
        const val FAILED = """{"kind":"failed"}"""
    }
}
