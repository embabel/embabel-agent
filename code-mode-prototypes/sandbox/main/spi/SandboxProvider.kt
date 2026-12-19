package com.embabel.agent.codemode.prototype.sandbox.spi

import com.embabel.agent.codemode.prototype.sandbox.api.Control
import com.embabel.agent.codemode.prototype.sandbox.api.JAVASCRIPT_ABI
import java.time.Duration

/** The host admits work against declared properties, independent of the provider location. */
class Profile @JvmOverloads constructor(
    val name: String, controls: Set<Control>, val languageId: String = JAVASCRIPT_ABI,
) {
    val controls: Set<Control> = java.util.Set.copyOf(controls)

    init {
        require(name.isNotBlank() && languageId.isNotBlank())
    }
}

/** The provider receives no application objects or credentials. */
data class Attempt @JvmOverloads constructor(
    val source: String, val inputJson: String, val deadline: Duration, val languageId: String = JAVASCRIPT_ABI,
)

/** Exactly one synchronous call at a time, from start through await. Never retain a port for reuse. */
fun interface HostPort {
    fun call(operation: String, argumentsJson: String): String
}

interface SandboxProvider {
    val profile: Profile

    /**
     * Return promptly, before waiting for guest completion. In PROVIDER mode start runs on
     * the invoking thread. CALLER mode runs start on the transport thread. Both await off-thread.
     * If start throws, the provider owns cleanup of any partially started worker.
     */
    fun start(attempt: Attempt, port: HostPort): AttemptHandle
}

/**
 * Report a known worker cancellation as [AttemptEnd.Cancelled]. A transport exception, including
 * cancellation of a local future, leaves worker completion uncertain. It cannot undo host effects.
 */
interface AttemptHandle : AutoCloseable {
    /** Terminal means no further host calls. Report loss when execution cannot be confirmed. */
    fun await(): AttemptEnd
    /** Signal cancellation promptly. Must be thread-safe, including concurrent close and repeated stops. */
    fun requestStop()
    /** Idempotent cleanup. Must not dispatch additional application calls. */
    override fun close()
}

sealed interface AttemptEnd {
    data class Returned(val json: String) : AttemptEnd
    data class Failed(val reason: String) : AttemptEnd
    data object TimedOut : AttemptEnd
    data object Cancelled : AttemptEnd
    data object Lost : AttemptEnd
}
