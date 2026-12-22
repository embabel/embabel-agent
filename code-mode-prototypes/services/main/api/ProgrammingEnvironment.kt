package com.embabel.agent.codemode.prototype.services.api

import com.embabel.agent.api.common.OperationContext
import com.embabel.agent.codemode.prototype.services.spi.ServiceLanguage
import com.embabel.agent.spi.codemode.CodeModeProvider
import com.embabel.agent.spi.codemode.CodeModeRequest
import java.util.function.Function

/** A platform bean. Only the registered selection is retained, never a process or its grants. */
class ProgrammingEnvironment @JvmOverloads constructor(
    private val sandbox: ServiceSandbox,
    private val language: ServiceLanguage = sandbox.defaultLanguage,
    private val checks: DraftChecks? = null,
    private val pipeline: CodeModePipeline = CodeModePipeline(),
    private val bindings: Function<OperationContext, ServiceCatalog>,
) : CodeModeProvider {

    override fun invocation(request: CodeModeRequest): CodeModeInvocation {
        val context = request.context
        val scope = request.scope
        val catalog = bindings.apply(context)
        // Project first so even withAllApproved() cannot recover excluded bindings.
        val selected = if (scope == null) catalog else ServiceCatalog.combine(listOf(
            catalog.views(scope.serviceTypes),
            catalog.metadata("actions", scope.actions),
            catalog.metadata("agents", scope.agents),
        ))
        return CodeModeInvocation(
            ServicePrograms(context), sandbox, selected, language, registered = true, allApproved = scope != null,
            checks = checks, pipeline = pipeline,
        )
    }
}
