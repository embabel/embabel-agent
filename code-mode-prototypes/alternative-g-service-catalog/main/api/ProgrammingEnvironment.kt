package com.embabel.agent.codemode.prototype.g.api

import com.embabel.agent.api.codemode.CodeModeSelection
import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.g.spi.JavaScript
import com.embabel.agent.codemode.prototype.g.spi.ServiceLanguage
import com.embabel.agent.core.Action
import com.embabel.agent.spi.codemode.CodeModeProvider
import java.util.function.Function

/** A platform bean. Only the registered selection is retained, never a process or its grants. */
class ProgrammingEnvironment @JvmOverloads constructor(
    private val sandbox: ServiceSandbox,
    private val language: ServiceLanguage = JavaScript,
    private val bindings: Function<OperationContext, ServiceCatalog>,
) : CodeModeProvider {

    /** Direct setup for callers using the service adapter outside the agent platform. */
    fun codeMode(context: OperationContext) = invocation(context, (context.operation as? Action)?.codeModeScope)

    override fun invocation(context: OperationContext, scope: CodeModeSelection?): CodeModeInvocation {
        require(scope === (context.operation as? Action)?.codeModeScope) { "Expected the registered Action scope" }
        val catalog = bindings.apply(context)
        // Project first so even withAllApproved() cannot recover excluded bindings.
        val selected = if (scope == null) catalog else ServiceCatalog.combine(listOf(
            catalog.operations(scope.operations),
            catalog.metadata("actions", scope.actions),
            catalog.metadata("agents", scope.agents),
        ))
        return CodeModeInvocation(
            CodeMode(context), sandbox, selected, language, registered = true, allApproved = scope != null,
        )
    }
}
