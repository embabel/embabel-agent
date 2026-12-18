package com.embabel.agent.codemode.prototype.g.api

import com.embabel.agent.codemode.prototype.g.spi.ServiceLanguage
import com.embabel.agent.codemode.prototype.g.spi.JavaScript
import com.embabel.agent.api.common.OperationContext
import java.util.function.Function

/**
 * The application registers a factory once. Every codeMode() call resolves a fresh view for
 * this Action and process. Only the resulting annotated signatures reach the author.
 */
class ProgrammingEnvironment @JvmOverloads constructor(
    private val sandbox: ServiceSandbox,
    private val language: ServiceLanguage = JavaScript,
    private val bindings: Function<OperationContext, ServiceCatalog>,
) : CodeModeSupport {
    override fun OperationContext.codeMode() = invocation(this, null)

    /** Resolve declarations once, then bind fresh per-process services on every call. */
    fun forAgent(type: Class<*>): CodeModeSupport {
        val scopes = AgentScopes(type)
        return CodeModeSupport { invocation(this, scopes.forAction(this)) }
    }

    inline fun <reified A : Any> forAgent(): CodeModeSupport = forAgent(A::class.java)

    private fun invocation(context: OperationContext, scope: CodeModeScope?): CodeModeInvocation {
        val catalog = bindings.apply(context)
        // Project the catalog itself so even withAllApproved() cannot recover excluded bindings.
        return CodeModeInvocation(
            CodeMode(context), sandbox, scope?.project(catalog) ?: catalog, language,
            registered = true, allApproved = scope != null,
        )
    }
}
