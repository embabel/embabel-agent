package com.embabel.agent.codemode.prototype.f.spi

import com.embabel.agent.codemode.prototype.f.api.Control
import com.embabel.agent.codemode.prototype.f.api.JAVASCRIPT_ABI
import java.time.Duration

/** The host admits work against declared properties, independent of the provider location. */
data class Profile @JvmOverloads constructor(
    val name: String, val controls: Set<Control>, val languageId: String = JAVASCRIPT_ABI,
)

/** The provider receives no application objects or credentials. */
data class Attempt @JvmOverloads constructor(
    val source: String, val inputJson: String, val deadline: Duration, val languageId: String = JAVASCRIPT_ABI,
)

/** Calls are synchronous and ordered. The port belongs to this attempt only. */
fun interface HostPort {
    fun call(operation: String, argumentsJson: String): String
}

interface SandboxProvider {
    val profile: Profile

    /** Return a handle before waiting for guest completion, including for pure calculations. */
    fun start(attempt: Attempt, port: HostPort): AttemptHandle
}

interface AttemptHandle : AutoCloseable {
    fun await(): AttemptEnd
    fun requestStop()
    override fun close()
}

sealed interface AttemptEnd {
    data class Returned(val json: String) : AttemptEnd
    data class Failed(val reason: String) : AttemptEnd
    data object TimedOut : AttemptEnd
    data object Cancelled : AttemptEnd
    data object Lost : AttemptEnd
}
