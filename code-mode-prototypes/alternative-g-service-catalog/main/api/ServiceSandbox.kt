package com.embabel.agent.codemode.prototype.g.api

import com.embabel.agent.codemode.prototype.f.api.CallbackThread
import com.embabel.agent.codemode.prototype.f.api.Control
import com.embabel.agent.codemode.prototype.f.api.Outcome
import com.embabel.agent.codemode.prototype.f.api.Program
import com.embabel.agent.codemode.prototype.f.api.Sandbox
import com.embabel.agent.codemode.prototype.f.api.SandboxPolicy
import com.embabel.agent.codemode.prototype.f.spi.SandboxProvider

/** Keep F's admission and program identity. Install the language bindings only when the worker starts. */
open class ServiceSandbox(
    provider: SandboxProvider,
    callbacks: CallbackThread,
    policy: SandboxPolicy,
    vararg required: Control,
) {
    constructor(provider: SandboxProvider, callbacks: CallbackThread, vararg required: Control) :
        this(provider, callbacks, SandboxPolicy(), *required)

    constructor(provider: SandboxProvider, policy: SandboxPolicy, vararg required: Control) :
        this(provider, CallbackThread.PROVIDER, policy, *required)

    constructor(provider: SandboxProvider, vararg required: Control) : this(provider, CallbackThread.PROVIDER, *required)

    private val runtime = Sandbox(provider, callbacks = callbacks, policy = policy)
    private val requirements = required.toSet()

    internal open fun transactional(): ServiceSandbox =
        error("Configure a transaction manager before requesting transactional code mode")

    internal open fun author(draft: () -> Program): Program = draft()

    private fun <I : Any, O : Any> contract(environment: ServiceEnvironment<I, O>) =
        requirements.fold(environment.contract) { current, control -> current.requiring(control) }

    internal fun <O : Any> preflight(environment: ServiceEnvironment<*, O>): Outcome<O>? =
        runtime.preflight(contract(environment))

    open fun <I : Any, O : Any> run(
        environment: ServiceEnvironment<I, O>,
        program: Program,
        input: I,
    ): Outcome<O> {
        environment.validate()
        return runtime.runLinked(contract(environment), program, input) {
            environment.language.link(it, environment.functions)
        }
    }
}
