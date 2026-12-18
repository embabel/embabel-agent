package com.embabel.agent.codemode.prototype.g.api

import com.embabel.agent.codemode.prototype.g.spi.ServiceLanguage
import com.embabel.agent.codemode.prototype.f.api.CallbackThread
import com.embabel.agent.codemode.prototype.f.api.Control
import com.embabel.agent.codemode.prototype.f.api.Outcome
import com.embabel.agent.codemode.prototype.f.api.Program
import com.embabel.agent.codemode.prototype.f.api.Sandbox
import com.embabel.agent.codemode.prototype.f.spi.Attempt
import com.embabel.agent.codemode.prototype.f.spi.HostPort
import com.embabel.agent.codemode.prototype.f.spi.SandboxProvider

/** Keep F's admission and program identity. Install the language bindings only when the worker starts. */
open class ServiceSandbox(
    private val provider: SandboxProvider,
    private val callbacks: CallbackThread,
    vararg required: Control,
) {
    constructor(provider: SandboxProvider, vararg required: Control) : this(provider, CallbackThread.PROVIDER, *required)

    private val requirements = required.toSet()

    internal open fun transactional(): ServiceSandbox =
        error("Configure a transaction manager before requesting transactional code mode")

    internal open fun author(draft: () -> Program): Program = draft()

    private fun <I : Any, O : Any> contract(environment: ServiceEnvironment<I, O>) =
        requirements.fold(environment.contract) { current, control -> current.requiring(control) }

    internal fun <O : Any> preflight(environment: ServiceEnvironment<*, O>): Outcome<O>? =
        Sandbox(provider).preflight(contract(environment))

    open fun <I : Any, O : Any> run(
        environment: ServiceEnvironment<I, O>,
        program: Program,
        input: I,
    ): Outcome<O> {
        environment.validate()
        return Sandbox(LanguageBindings(provider, environment.functions, environment.language), callbacks = callbacks)
            .run(contract(environment), program, input)
    }
}

private class LanguageBindings(
    private val delegate: SandboxProvider,
    private val functions: List<ServiceFunction>,
    private val language: ServiceLanguage,
) : SandboxProvider by delegate {
    override fun start(attempt: Attempt, port: HostPort) =
        delegate.start(attempt.copy(source = language.link(attempt.source, functions)), port)
}
