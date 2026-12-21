package com.embabel.agent.codemode.prototype.sandbox.api

import com.embabel.agent.api.codemode.Assessment
import com.embabel.agent.api.codemode.AuthoredProgram
import com.embabel.agent.api.codemode.CodeModeOutcome
import com.embabel.agent.api.codemode.DenialPhase
import com.embabel.agent.api.codemode.Receipt
import com.embabel.agent.api.codemode.Status
import tools.jackson.databind.JsonNode
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.function.Function

enum class Control { HOST_CALLS_ONLY, SEPARATE_PROCESS, WORKER_TIMEOUT, NO_NETWORK, CHECKED_READS }

enum class Execution { WORKER, CHECKED_INTERPRETER }

const val JAVASCRIPT_ABI = "service-js/1"

data class Operation @JvmOverloads constructor(
    val name: String, val signature: String, val maxCalls: Int, val isWrite: Boolean = false,
) {
    init {
        require(name.isNotBlank() && maxCalls > 0)
    }
}

/**
 * A host declaration shared by authoring, admission and execution. Bind a fresh scope for each
 * input. Change the version when semantics change without a visible change to the wire shapes.
 */
class ProgramContract<I : Any, O : Any> @JvmOverloads constructor(
    val version: String,
    val entry: String,
    val result: String,
    operations: List<Operation>,
    internal val bind: Function<I, Scope<O>>,
    requires: Set<Control> = emptySet(),
    val deadline: Duration = Duration.ofSeconds(5),
    val languageId: String = JAVASCRIPT_ABI,
    val execution: Execution = Execution.WORKER,
) {
    val operations: List<Operation> = java.util.List.copyOf(operations)
    val requires: Set<Control> = java.util.Set.copyOf(
        requires + when (execution) {
            Execution.WORKER -> setOf(Control.HOST_CALLS_ONLY, Control.SEPARATE_PROCESS, Control.WORKER_TIMEOUT)
            Execution.CHECKED_INTERPRETER -> setOf(Control.HOST_CALLS_ONLY, Control.CHECKED_READS)
        }
    )

    init {
        if (execution == Execution.CHECKED_INTERPRETER) {
            require(languageId != JAVASCRIPT_ABI && operations.none { it.isWrite }) {
                "In-process execution requires a checked, read-only language"
            }
        }
        require(version.isNotBlank() && deadline.isPositive && languageId.isNotBlank())
        require(runCatching { deadline.toNanos() }.isSuccess) { "Deadline exceeds nanosecond range" }
        require(operations.distinctBy { it.name }.size == operations.size)
    }

    // Preserve existing read contracts. A write can never share a fingerprint with a read.
    internal val fingerprint = digest(buildList {
        if (execution != Execution.WORKER) add(execution.name)
        val hasWrites = operations.any { it.isWrite }
        // Keep the existing JS digest. All other calling conventions have a separate domain.
        if (languageId == JAVASCRIPT_ABI) add(if (hasWrites) "js-main/2" else "js-main/1")
        else addAll(listOf("language/1", languageId, if (hasWrites) "write" else "read"))
        addAll(listOf(version, entry, result))
        for (operation in operations.sortedBy { it.name }) {
            if (hasWrites) add(if (operation.isWrite) "write" else "read")
            addAll(listOf(operation.name, operation.signature, operation.maxCalls.toString()))
        }
    })

    fun requiring(control: Control) =
        ProgramContract(version, entry, result, operations, bind, requires + control, deadline, languageId, execution)

    fun without(operation: String) =
        ProgramContract(version, entry, result, operations.filterNot { it.name == operation }, bind, requires, deadline, languageId, execution)
}

/** Only the projected input crosses the boundary. The host retains the evidence for judgment. */
interface Scope<O : Any> {
    val input: Any
    fun read(operation: String, args: JsonNode): Reply = Reply.Denied
    fun write(operation: String, args: JsonNode): Reply = Reply.Denied
    fun judge(result: JsonNode): Assessment<O>
}

sealed interface Reply {
    data class Released(val value: Any) : Reply
    data object Withheld : Reply
    /** Trusted host evidence only. Workers cannot supply the phase or a security exception. */
    data class AuthorizationDenied(val phase: DenialPhase = DenialPhase.UNKNOWN) : Reply
    /** A trusted scope can distinguish a refusal before dispatch from one after a possible effect. */
    data object NotDispatched : Reply
    data object Denied : Reply
}

data class Draft(val source: String)

/** Saving the exact artifact preserves its original binding requirements, never the old grants. */
class Program private constructor(override val source: String, internal val fingerprint: String) : AuthoredProgram {
    override val digest: String = digest(listOf(fingerprint, source))

    companion object {
        internal fun valueOnly(binding: String, source: String) = Program(source, binding)

        @JvmStatic
        fun supplied(contract: ProgramContract<*, *>, source: String) = Program(source, contract.fingerprint)
    }
}

internal fun digest(parts: List<String>): String {
    val sha = MessageDigest.getInstance("SHA-256")
    for (part in parts) {
        val bytes = part.toByteArray()
        sha.update("${bytes.size}:".toByteArray())
        sha.update(bytes)
    }
    return HexFormat.of().formatHex(sha.digest())
}

/** Only ACCEPTED and PARTIAL have a value. A preflight refusal can precede authoring. */
class Outcome<O : Any> internal constructor(
    override val status: Status,
    override val program: Program?,
    override val value: O?,
    gaps: List<String>,
    receipts: List<Receipt>,
) : CodeModeOutcome<O> {
    override val gaps: List<String> = java.util.List.copyOf(gaps)
    override val receipts: List<Receipt> = java.util.List.copyOf(receipts)
    /** Conservative, attempt-local evidence. Even a rolled-back or unacknowledged write may have run. */
    override val writeMayHaveRun: Boolean = this.receipts.any { it.writeMayHaveRun }
}
