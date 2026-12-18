package com.embabel.agent.codemode.prototype.g.api

import com.embabel.agent.codemode.prototype.f.api.CallbackThread
import com.embabel.agent.codemode.prototype.f.api.Control
import com.embabel.agent.codemode.prototype.f.api.Outcome
import com.embabel.agent.codemode.prototype.f.api.Program
import com.embabel.agent.codemode.prototype.f.api.Sandbox
import com.embabel.agent.codemode.prototype.f.api.SandboxPolicy
import com.embabel.agent.codemode.prototype.f.api.Status
import com.embabel.agent.codemode.prototype.f.spi.SandboxProvider

/** A catalog with any Spring proxy or context binding uses the caller thread for the entire attempt unless explicitly overridden. */
open class ServiceSandbox(
    provider: SandboxProvider,
    callbacks: CallbackThread?,
    policy: SandboxPolicy,
    vararg required: Control,
) {
    constructor(provider: SandboxProvider, callbacks: CallbackThread, vararg required: Control) :
        this(provider, callbacks, SandboxPolicy(), *required)

    constructor(provider: SandboxProvider, policy: SandboxPolicy, vararg required: Control) :
        this(provider, null, policy, *required)

    constructor(provider: SandboxProvider, vararg required: Control) : this(provider, SandboxPolicy(), *required)

    private val runtime = Sandbox(provider, callbacks = callbacks ?: CallbackThread.PROVIDER, policy = policy)
    private val springRuntime = if (callbacks == null) Sandbox(provider, callbacks = CallbackThread.CALLER, policy = policy)
        else runtime
    private fun runtimeFor(environment: ServiceEnvironment<*, *>) =
        if (environment.hasSpringBindings) springRuntime else runtime
    private val requirements = required.toSet()

    internal open fun transactional(): ServiceSandbox =
        error("Configure a transaction manager before requesting transactional code mode")

    internal open fun author(draft: () -> Program): Program = draft()

    private fun <I : Any, O : Any> contract(environment: ServiceEnvironment<I, O>) =
        requirements.fold(environment.contract) { current, control -> current.requiring(control) }

    // A host can be read-only even when this caller holds a write grant. Check the active
    // context before disclosing a writable catalog and again on supplied or retained programs.
    internal open fun writeRefusal(): String? = null

    private fun <O : Any> hostRefusal(environment: ServiceEnvironment<*, O>): Outcome<O>? {
        if (environment.functions.none { it.isWrite }) return null
        val reason = writeRefusal() ?: return null
        return Outcome(Status.REFUSED, null, null, listOf(reason), emptyList())
    }

    internal fun <O : Any> preflight(environment: ServiceEnvironment<*, O>): Outcome<O>? =
        hostRefusal(environment) ?: runtimeFor(environment).preflight(contract(environment))

    open fun <I : Any, O : Any> run(
        environment: ServiceEnvironment<I, O>,
        program: Program,
        input: I,
    ): Outcome<O> {
        hostRefusal(environment)?.let { return it }
        environment.validate()
        return runtimeFor(environment).runLinked(contract(environment), program, input) {
            environment.language.link(it, environment.functions)
        }
    }
}
